# OpenSSL CMake 适配层产物与生成过程实录（M6 T-A3，openssl-cmake 模式）

vendored OpenSSL 3.4.4 源码树零改动（T-A1 红线）。本目录是**构建适配层的生成产物+说明**，
物理路径 `third_party/openssl/`（jqssun 同款），参照 jqssun openssl-cmake 模式：
不使用 OpenSSL 官方 make 体系（Windows Git Bash 无 make），由
`../CMakeLists.android.txt` 直接以 CMake 编译 `crypto/`+`providers/`+`engines/e_padlock.c`
+`ssl/` 源集，静态产出 `libcrypto.a`/`libssl.a`（G2 红线：禁动态库），全部链入 `libairplay.so`。

## 本目录内容

- `include-64/` `include-32/`——32/64 位变体的生成头（镜像源树 include 布局）：
  - `openssl/`（28 个由 `*.h.in` 模板生成的公共头，含 `configuration.h`）
  - `crypto/{bn_conf,dso_conf}.h`、`internal/param_names.h`
  - `prov/der_*.h`（7 个，两变体逐字节一致）
  - 除 `configuration.h` 与 `bn_conf.h` 外，其余头两变体逐字节一致（已 diff 验证）
- `gen/`——构建期生成源文件：
  - `buildinf.h`（`util/mkbuildinf.pl` 产物，两变体一致，单份）
  - `params_idx.c`（`crypto/params_idx.c.in` 产物）
  - `der_{digests,dsa,ec,ecx,rsa,sm2,wrap}_gen.c`（`providers/common/der/*_gen.c.in` 产物，
    `ossl_der_oid_*` 符号定义所在）

## 生成命令实录（NDK 27.0.12077973，Git Bash，ANDROID_API=21=minSdk）

```bash
# 1) Configure（out-of-tree，产物=include/openssl/configuration.h + configdata.pm）
mkdir -p <build-dir> && cd <build-dir>
ANDROID_NDK_ROOT=/d/code/android-sdk/ndk/27.0.12077973 \
PATH="/d/code/android-sdk/ndk/27.0.12077973/toolchains/llvm/prebuilt/windows-x86_64/bin:$PATH" \
PERL5LIB=<perl-stub> \
perl <third_party/openssl>/Configure android-<arm|arm64|x86|x86_64> \
     -D__ANDROID_API__=21 no-shared no-tests no-apps no-docs no-asm
# 实际 gradle 构建时 AGP 按 minSdk=21 注入真实旗标（--target=<triple>-linux-android21 +
# -D__ANDROID_API__=21，M1 铁律锚定，见 app/build.gradle.kts minSdk 与 app/.cxx compile_commands 实录）

# 2) 模板头/源生成（须在 Configure build-dir 内执行——der 生成读相对路径 asn1 文件）
for t in include/openssl/*.h.in include/crypto/bn_conf.h.in include/crypto/dso_conf.h.in \
         include/internal/param_names.h.in providers/common/der/*_gen.c.in \
         crypto/params_idx.c.in ; do
  perl -Mconfigdata -Moids_to_c <openssl>/util/dofile.pl -o configdata.pm \
       <openssl>/$t > <生成目标路径去掉 .in>
done
# der 公共头在 providers/common/include/prov/*.h.in（同法，目标映射为 prov/）

# 3) buildinf.h
perl -Mconfigdata <openssl>/util/mkbuildinf.pl "clang NDK 27.0.12077973" "android"
```

Configure 参数锚定（与适配层一字对齐）：`no-shared no-tests no-apps no-docs no-asm`，
32 位两 ABI（android-arm/android-x86）与 64 位两 ABI（android-arm64/android-x86_64）
产物各自逐字节一致，故收敛为两份变体。

注：本机 msys perl 5.38 缺 `Locale::Maketext::Simple`/`IPC::Cmd`/`Pod::Usage`（Configure
所需）三模块，生成时以 PERL5LIB 工具面桩（仅桩，不影响产物内容）；此为一次性生成，
gradle 构建不依赖 perl。若未来换 Configure 参数/版本，须按上述命令重新生成并 diff 两变体。

## 编译宏（CMakeLists.android.txt 内落）

- `OPENSSL_BUILDING_OPENSSL`（官方 Configure 目标 defines 实录，configdata.pm --dump）
- `-DOPENSSLDIR="/" -DENGINESDIR="/" -DMODULESDIR="/"`（路径默认值锚，无宿主机路径硬编码）
- `-D__ANDROID_API__` 由 AGP 工具链注入；`L_ENDIAN` 不需手定（include/internal/endian.h
  按 `__BYTE_ORDER__` 自推导，3.x 行为）

## 裁剪面（构建排除，非物理删；对照官方 build.info 条件门）

- 目录类：`test|tests|fuzz`、`crypto/asm` 类 `/asm/`、`providers/fips/`（no-fips）、
  `crypto/md2/`、`crypto/rc5/`（默认 disabled）、`engines/` 其余（官方为独立 DSO；
  仅 e_padlock.c 属 no-dynamic-engine 静态引擎面，随 libcrypto 编入）
- 平台类：`LPdir_*`（o_dir.c 单翻译单元内含）、`threads_win.c`、`dso_win32/vms/osv`、
  `async_win.c`（unix 下为空体）、`chacha_riscv.c`、`*_s390x*`/`s390xcap.c`、
  `loongarchcap.c`、`poly1305_ieee754.c`、`winstore_store.c`、`rand_vxworks/vms.c`、
  `armcap.c`（非 ARM ABI）
- 条件门类（no-asm/no-ec_nistp_64_gcc_128 等同官方裁剪）：`ecp_nistp*/ecp_nistz256*/
  ecp_sm2p256*`、`curve448/f_impl{32,64}.c`（按位宽二选一）、`poly1305_base2_44/64.c`、
  `blake2_mac_impl.c`（被 blake2b/s_mac.c #include，非独立编译）、`cipher_rc5*.c`、
  `md2_prov.c`、`legacy_md2/rc5.c`、`rsa_acvp_test_params.c`、`ktls_meth.c`（no-ktls）
- 位宽分派：`include-32/include-64` 由 `CMAKE_SIZEOF_VOID_P` 选择（per-ABI 选项零宿主
  路径硬编码，T-A3 红线）
