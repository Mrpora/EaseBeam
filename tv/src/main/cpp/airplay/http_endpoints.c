/*
 * M6 T-D3 AirPlay HTTP 端点面实现。见 http_endpoints.h 职责/语义注记。
 *
 * vendored UxPlay 1.73.6 惯例走查结论（实现前置义务，plan T-D3 步骤 5；全文见
 * 常量来源说明）：
 *   - /play：上游 http_handler_play（http_handlers.h:729）为 HLS 视频 URL 面，
 *     任一无效/不支持条件落 play_error（http_handlers.h:889-894）=「HTTP/1.1 400
 *     Bad Request + http_response_set_disconnect(1) + callbacks.conn_reset(cls,2)」
 *     ——上游自身的协议拒绝惯例即 400+断连（501 在上游语义=未知 RTSP 方法，
 *     raop.c:449；端点无路由则落默认 200 空 body，raop.c:338）。EaseBeam 取
 *     400+正文不支持说明+set_disconnect；conn_reset(cls,2) 在 raop.c 内部经
 *     回调触发，glue 持 opaque conn 不可达——如实披露（M3 镜像/音频流程不依赖
 *     该回调，会话终结由 RTSP 面/断链路径承接）。
 *   - /server-info：上游 http_handler_server_info（http_handlers.h:43-103）=
 *     XML plist + Content-Type "text/x-apple-plist+xml"，键集 features/macAddress/
 *     model/osBuildVersion/protovers/srcvers/vv/deviceid。EaseBeam 沿键集与
 *     Content-Type；features 不取上游硬编码 0x27F（含 video/photo/HLS/slideshow
 *     位，与 D-AP0/D-AP7/D-AP9 冲突），改取 TXT 常量单点（dnssd features1/2，
 *     逐位裁决归 T-D5）。
 *   - /reverse：上游 http_handler_reverse（http_handlers.h:429-458）=101 Switching
 *     Protocols + 连接切 CONNECTION_TYPE_PTTH（真反向通道）。EaseBeam 按 plan
 *     T-D3 步骤 4 / A13 判据=200 占位应答，不升级不切型——M3 不消费反向事件
 *     载荷（spec §2.3 第 5 行/I-5 例 5）；真机 A7 双态若客户端强依赖 101 行为，
 *     在该验收点记录。
 *   - /stream.xml /photo /slideshowFeatures：上游无路由（落默认 200 空 body +
 *     "Unhandled Client Request" 日志）——/photo 族落 200 恰违反 D-AP0 红线，
 *     故端点面必须在分发前置拦截。
 */
#include "http_endpoints.h"

#include <android/log.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <plist/plist.h>

#include "dnssd.h"      /* dnssd_t 不透明类型 + hw_addr/features 取值（TXT 数据面） */
#include "dnssdint.h"   /* TXT 常量单点：AIRPLAY_SRCVERS/AIRPLAY_VV（shim 同源） */
#include "global.h"     /* TXT 常量单点：GLOBAL_MODEL/GLOBAL_VERSION（shim 同源） */
#include "utils.h"      /* utils_hwaddr_airplay（shim TXT deviceid 同一格式化函数） */

#define LOG_TAG "airplay-engine"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

/* 引擎单槽（D-AP4）——rtsp_glue start/stop 经 bind 装配/解绑；httpd 只在引擎期
 * 接受连接，故 face 调用时此指针恒有效（仍判空防守） */
static _Atomic(dnssd_t *) s_dnssd = NULL;

void
airplay_http_endpoints_bind(void *dnssd)
{
    atomic_store(&s_dnssd, (dnssd_t *) dnssd);
}

int
easebeam_http_endpoint_url(const char *url)
{
    if (!url) return 0;
    return strcmp(url, "/server-info") == 0 ||
           strcmp(url, "/stream.xml") == 0 ||
           strcmp(url, "/reverse") == 0 ||
           strcmp(url, "/play") == 0 ||
           strcmp(url, "/photo") == 0 ||
           strcmp(url, "/slideshowFeatures") == 0;
}

/* ---- /server-info：XML plist，键值与 TXT 常量单点同源（ shim/T-C1 同源断言锚） ----
 * 键 ←→ TXT 来源对照（smoke A13 逐键核）：
 *   features     ← dnssd_get_airplay_features()（shim features1/2 ← dnssdint.h
 *                  FEATURES_1/2；= TXT features "0x..,0x.." 组合值，逐位裁决 T-D5）
 *   deviceid/macAddress ← utils_hwaddr_airplay(dnssd_get_hw_addr())（= TXT
 *                  deviceid 同一函数同一次格式化，shim airplay_dnssd_shim.c:92）
 *   model        ← GLOBAL_MODEL（= TXT model/am）
 *   srcvers      ← AIRPLAY_SRCVERS=GLOBAL_VERSION（= TXT srcvers/vs）
 *   vv           ← AIRPLAY_VV（= TXT vv）
 *   protovers/osBuildVersion ← UxPlay 惯例常量（"1.0"/"12B435"，协议面非能力声明） */
static void
ep_server_info(http_response_t *response, char **response_data, int *response_datalen)
{
    dnssd_t *dnssd = atomic_load(&s_dnssd);
    if (!dnssd) {
        LOGW("server-info: dnssd unbound (engine down) — empty 200");
        return;
    }
    int hw_len = 0;
    const char *hw_raw = dnssd_get_hw_addr(dnssd, &hw_len);
    char hw_addr[3 * MAX_HWADDR_LEN];
    utils_hwaddr_airplay(hw_addr, (int) sizeof(hw_addr), hw_raw, hw_len);

    uint64_t features = dnssd_get_airplay_features(dnssd);
    plist_t root = plist_new_dict();
    plist_dict_set_item(root, "features", plist_new_uint(features));
    plist_dict_set_item(root, "macAddress", plist_new_string(hw_addr));
    plist_dict_set_item(root, "model", plist_new_string(GLOBAL_MODEL));
    plist_dict_set_item(root, "osBuildVersion", plist_new_string("12B435"));
    plist_dict_set_item(root, "protovers", plist_new_string("1.0"));
    plist_dict_set_item(root, "srcvers", plist_new_string(AIRPLAY_SRCVERS));
    plist_dict_set_item(root, "vv", plist_new_uint(strtoul(AIRPLAY_VV, NULL, 10)));
    plist_dict_set_item(root, "deviceid", plist_new_string(hw_addr));

    char *xml = NULL;
    uint32_t xml_len = 0;
    plist_to_xml(root, &xml, &xml_len);
    plist_free(root);
    if (!xml) {
        LOGW("server-info: plist_to_xml failed");
        return;
    }
    *response_data = xml;             /* 所有权转移 raop.c（应答后 free） */
    *response_datalen = (int) xml_len;
    /* UxPlay http_handler_server_info 同款 Content-Type（上游惯例走查） */
    http_response_add_header(response, "Content-Type", "text/x-apple-plist+xml");
    LOGI("GET /server-info served (features=0x%08X%08X)",
         (unsigned) (features >> 32), (unsigned) features);
}

/* ---- /stream.xml：能力表只含 30fps 配置项（D-AP9） ----
 * 红线：60fps 值禁出现在任何节点——本端点为全仓唯一 stream.xml 定义点，仅
 * maximumFPS=30 一键；width/height/overscanned 等其余能力键刻意不报（设备面
 * 低配投影仪静态能力不声明 = D-AP9/D-AP3 联动「4K/H.265 不声明」同口径；镜像
 * 真实流参数协商走 RTSP SETUP/RECORD——上游 UxPlay 本身不实现 /stream.xml，
 * 本端点为协议完整性面，最小化声明）。 */
static void
ep_stream_xml(http_response_t *response, char **response_data, int *response_datalen)
{
    plist_t root = plist_new_dict();
    plist_dict_set_item(root, "maximumFPS", plist_new_uint(30)); /* D-AP9：30fps 白名单 */

    char *xml = NULL;
    uint32_t xml_len = 0;
    plist_to_xml(root, &xml, &xml_len);
    plist_free(root);
    if (!xml) {
        LOGW("stream.xml: plist_to_xml failed");
        return;
    }
    *response_data = xml;
    *response_datalen = (int) xml_len;
    http_response_add_header(response, "Content-Type", "text/x-apple-plist+xml");
    LOGI("GET /stream.xml served (maximumFPS=30, D-AP9)");
}

/* ---- /reverse：200 协议应答+反向通道占位（不升级不切型） ----
 * M3 不消费反向事件载荷（spec §2.3 第 5 行「通道活着但不解析」）——通道活=本
 * 应答占位，载荷不解析（上游 101+PTTH 真通道惯例差异见文件头走查注记）。
 * 响应协议/200 沿 raop.c 分发前置已按请求协议初始化的默认应答（raop.c:338），
 * 此处零改动即 200——显式 no-op 形态，占位语义落在注释与本行日志。 */
static void
ep_reverse(http_request_t *request)
{
    const char *purpose = http_request_get_header(request, "X-Apple-Purpose");
    LOGI("POST /reverse accepted (upgrade placeholder, payload not consumed; "
         "purpose=%s)", purpose ? purpose : "-");
}

/* ---- /play：明确拒绝（D-AP0；非 501 协议拒绝语义） ----
 * 400 Bad Request + 正文不支持说明 + set_disconnect——对照上游 play_error 惯例
 * （400+disconnect，见文件头走查注记）。正文含不支持说明（红线：禁做 HLS 代理，
 * M3.5 边界；镜像+纯音频才是本机能力面）。 */
static void
ep_play_reject(http_request_t *request, http_response_t *response,
               char **response_data, int *response_datalen)
{
    static const char body[] =
        "EaseBeam: AirPlay video URL streaming (/play, HLS) is not supported by "
        "this receiver (screen mirroring and pure audio are supported).\r\n";
    char *buf = malloc(sizeof(body));
    if (buf) {
        memcpy(buf, body, sizeof(body));
        *response_data = buf;         /* 所有权转移 raop.c */
        *response_datalen = (int) sizeof(body) - 1;
    }
    http_response_init(response, http_request_get_protocol(request), 400, "Bad Request");
    http_response_add_header(response, "Content-Type", "text/plain; charset=utf-8");
    http_response_set_disconnect(response, 1);
    LOGW("POST /play rejected: video URL streaming unsupported (D-AP0, M3.5 boundary)");
}

/* ---- /photo /slideshowFeatures：501（照片/幻灯同族不做，I-8） ----
 * 红线：禁返回 200（上游无路由落默认 200——本端点面在分发前置拦截即为此）。 */
static void
ep_not_implemented(const char *url, http_request_t *request, http_response_t *response)
{
    http_response_init(response, http_request_get_protocol(request), 501, "Not Implemented");
    LOGI("%s rejected 501 (photo family not implemented, D-AP0/I-8)", url);
}

int
easebeam_http_endpoint_face(void *conn, http_request_t *request,
                            http_response_t *response,
                            char **response_data, int *response_datalen)
{
    (void) conn; /* raop_conn_t 对 glue 不透明（见 http_endpoints.h） */
    const char *method = http_request_get_method(request);
    const char *url = http_request_get_url(request);
    if (!method || !url || !easebeam_http_endpoint_url(url)) {
        return 0;
    }

    if (strcmp(url, "/server-info") == 0) {
        if (strcmp(method, "GET") == 0) {
            ep_server_info(response, response_data, response_datalen);
        } else {
            http_response_init(response, http_request_get_protocol(request), 405,
                               "Method Not Allowed");
            http_response_add_header(response, "Allow", "GET");
        }
    } else if (strcmp(url, "/stream.xml") == 0) {
        if (strcmp(method, "GET") == 0) {
            ep_stream_xml(response, response_data, response_datalen);
        } else {
            http_response_init(response, http_request_get_protocol(request), 405,
                               "Method Not Allowed");
            http_response_add_header(response, "Allow", "GET");
        }
    } else if (strcmp(url, "/reverse") == 0) {
        if (strcmp(method, "POST") == 0) {
            ep_reverse(request);
        } else {
            http_response_init(response, http_request_get_protocol(request), 405,
                               "Method Not Allowed");
            http_response_add_header(response, "Allow", "POST");
        }
    } else if (strcmp(url, "/play") == 0) {
        /* 拒绝与方法无关：视频 URL 投屏面任何形态到达即明确拒绝（D-AP0） */
        ep_play_reject(request, response, response_data, response_datalen);
    } else {
        /* /photo /slideshowFeatures：同族 501，与方法无关（禁 200 红线） */
        ep_not_implemented(url, request, response);
    }
    return 1;
}
