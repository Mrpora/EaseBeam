/*
 * M6 T-D1 dnssd 数据桩实现（降级 shim 分支，裁决披露见 airplay_config.h /
 * 同源编译链路）。GPLv3 义务沿整 app。
 */
#include "airplay_dnssd_shim.h"

#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <assert.h>

#include "dnssdint.h"
#include "global.h"
#include "utils.h"

#define SHIM_MAX_TXT 1024

struct dnssd_s {
    char *name;
    int name_len;
    unsigned char hw_addr[MAX_HWADDR_LEN];
    int hw_addr_len;

    uint32_t features1;
    uint32_t features2;

    char *pk;

    /* 打包 TXT（DNS TXT 格式：每项 = len 字节 + "key=value"），惰性构造 */
    unsigned char raop_txt[SHIM_MAX_TXT];
    int raop_txt_len;
    unsigned char airplay_txt[SHIM_MAX_TXT];
    int airplay_txt_len;
};

static int
shim_append_txt(unsigned char *buf, int *len, int cap, const char *k, const char *v)
{
    int klen = (int) strlen(k);
    int vlen = (int) strlen(v);
    int total = klen + 1 + vlen; /* "key=value" */
    if (*len + 1 + total > cap) {
        return -1;
    }
    unsigned char *p = buf + *len;
    *p++ = (unsigned char) total;
    memcpy(p, k, klen);
    p[klen] = '=';
    memcpy(p + klen + 1, v, vlen);
    *len += 1 + total;
    return 0;
}

static void
shim_build_features_str(dnssd_t *dnssd, char *out, size_t cap)
{
    snprintf(out, cap, "0x%X,0x%X", dnssd->features1, dnssd->features2);
}

static void
shim_build_txt(dnssd_t *dnssd)
{
    char features[22] = {0};
    shim_build_features_str(dnssd, features, sizeof(features));
    const char *pk = dnssd->pk ? dnssd->pk : "";

    /* _raop._tcp 键集 = vendored dnssd.c dnssd_register_raop 同款（pin_pw=0 路径，
     * D-AP7 零认证 posture） */
    dnssd->raop_txt_len = 0;
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "ch", RAOP_CH);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "cn", RAOP_CN);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "da", RAOP_DA);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "et", RAOP_ET);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "vv", RAOP_VV);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "ft", features);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "am", GLOBAL_MODEL);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "md", RAOP_MD);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "rhd", RAOP_RHD);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "pw", "false");
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "sf", RAOP_SF);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "sr", RAOP_SR);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "ss", RAOP_SS);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "sv", RAOP_SV);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "tp", RAOP_TP);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "txtvers", RAOP_TXTVERS);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "vs", RAOP_VS);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "vn", RAOP_VN);
    shim_append_txt(dnssd->raop_txt, &dnssd->raop_txt_len, SHIM_MAX_TXT, "pk", pk);

    /* _airplay._tcp 键集 = vendored dnssd.c dnssd_register_airplay 同款 */
    char device_id[3 * MAX_HWADDR_LEN];
    utils_hwaddr_airplay(device_id, sizeof(device_id), (const char *) dnssd->hw_addr, dnssd->hw_addr_len);
    dnssd->airplay_txt_len = 0;
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "deviceid", device_id);
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "features", features);
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "pw", "false");
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "flags", "0x4");
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "model", GLOBAL_MODEL);
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "pk", pk);
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "pi", AIRPLAY_PI);
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "srcvers", AIRPLAY_SRCVERS);
    shim_append_txt(dnssd->airplay_txt, &dnssd->airplay_txt_len, SHIM_MAX_TXT, "vv", AIRPLAY_VV);
}

dnssd_t *
dnssd_init(const char *name, int name_len, const char *hw_addr, int hw_addr_len, int *error, unsigned char pin_pw)
{
    (void) pin_pw; /* D-AP7：零认证 posture，pw=false 路径 */
    dnssd_t *dnssd = (dnssd_t *) calloc(1, sizeof(dnssd_t));
    if (!dnssd) {
        if (error) *error = DNSSD_ERROR_OUTOFMEM;
        return NULL;
    }
    if (name && name_len > 0) {
        dnssd->name_len = name_len;
        dnssd->name = (char *) malloc(name_len + 1);
        if (!dnssd->name) {
            free(dnssd);
            if (error) *error = DNSSD_ERROR_OUTOFMEM;
            return NULL;
        }
        memcpy(dnssd->name, name, name_len);
        dnssd->name[name_len] = '\0';
    }
    if (hw_addr && hw_addr_len > 0 && hw_addr_len <= MAX_HWADDR_LEN) {
        memcpy(dnssd->hw_addr, hw_addr, hw_addr_len);
        dnssd->hw_addr_len = hw_addr_len;
    }
    /* features 缺省 = vendored dnssdint.h FEATURES_1/FEATURES_2（逐位裁决归 T-D5） */
    dnssd->features1 = (uint32_t) strtoul(FEATURES_1, NULL, 16);
    dnssd->features2 = (uint32_t) strtoul(FEATURES_2, NULL, 16);
    dnssd->pk = NULL;
    dnssd->raop_txt_len = 0;
    dnssd->airplay_txt_len = 0;
    if (error) *error = DNSSD_ERROR_NOERROR;
    return dnssd;
}

/* 宣告 no-op：mDNS 归 Kotlin NsdManager（§1.1）。仅构造 TXT 数据面供状态机消费。 */
int
dnssd_register_raop(dnssd_t *dnssd, unsigned short port)
{
    (void) port;
    assert(dnssd);
    shim_build_txt(dnssd);
    return DNSSD_ERROR_NOERROR;
}

int
dnssd_register_airplay(dnssd_t *dnssd, unsigned short port)
{
    (void) port;
    assert(dnssd);
    shim_build_txt(dnssd);
    return DNSSD_ERROR_NOERROR;
}

void
dnssd_unregister_raop(dnssd_t *dnssd)
{
    (void) dnssd; /* no-op（宣告面归 Kotlin） */
}

void
dnssd_unregister_airplay(dnssd_t *dnssd)
{
    (void) dnssd; /* no-op（宣告面归 Kotlin） */
}

const char *
dnssd_get_raop_txt(dnssd_t *dnssd, int *length)
{
    assert(dnssd);
    if (length) *length = dnssd->raop_txt_len;
    return (const char *) dnssd->raop_txt;
}

const char *
dnssd_get_airplay_txt(dnssd_t *dnssd, int *length)
{
    assert(dnssd);
    if (length) *length = dnssd->airplay_txt_len;
    return (const char *) dnssd->airplay_txt;
}

const char *
dnssd_get_name(dnssd_t *dnssd, int *length)
{
    assert(dnssd);
    if (length) *length = dnssd->name_len;
    return dnssd->name;
}

const char *
dnssd_get_hw_addr(dnssd_t *dnssd, int *length)
{
    assert(dnssd);
    if (length) *length = dnssd->hw_addr_len;
    return (const char *) dnssd->hw_addr;
}

void
dnssd_set_airplay_features(dnssd_t *dnssd, int bit, int val)
{
    assert(dnssd);
    uint32_t mask = 0;
    uint32_t *features = NULL;
    if (bit < 0 || bit > 63) return;
    if (val < 0 || val > 1) return;
    if (bit >= 32) {
        mask = 0x1u << (bit - 32);
        features = &(dnssd->features2);
    } else {
        mask = 0x1u << bit;
        features = &(dnssd->features1);
    }
    if (val) {
        *features = *features | mask;
    } else {
        *features = *features & ~mask;
    }
}

uint64_t
dnssd_get_airplay_features(dnssd_t *dnssd)
{
    assert(dnssd);
    uint64_t features = ((uint64_t) dnssd->features2) << 32;
    features += (uint64_t) dnssd->features1;
    return features;
}

void
dnssd_set_pk(dnssd_t *dnssd, char *pk_str)
{
    assert(dnssd);
    dnssd->pk = pk_str;
}

void
dnssd_destroy(dnssd_t *dnssd)
{
    if (!dnssd) return;
    free(dnssd->name);
    free(dnssd);
}
