# M6 T-D1：UxPlay lib/ raop 状态机裁剪接入 + patches 前置应用
# 沿革：T-A2 骨架（空桥）→ T-A3 OpenSSL/libplist → T-D1 本文件（raop 状态机裁剪集）。
# 红线：静态库禁动态（G2）；vendored 入库树零改动（patches 经 git apply 前置打入，
#   应用失败即 BUILD 失败；build 时工作树临时生效，git checkout -- 可复原）；
#   裁剪靠构建排除：renderers/、dnssd.c（shim 代替）、Bluetooth_LE_beacon/、uxplay.cpp 不编。
cmake_minimum_required(VERSION 3.22.1)
project(airplay C)

set(THIRD_PARTY "${CMAKE_CURRENT_SOURCE_DIR}/../third_party")
set(UXPLAY "${THIRD_PARTY}/uxplay")
set(UXPLAY_LIB "${UXPLAY}/lib")
set(UXPLAY_PATCHES "${THIRD_PARTY}/patches/UxPlay")

# ---- patches 前置步骤（jqssun applyUxplayPatches 同款语义，CMake 侧实现）----
# 必须以 --directory=<rel> 在仓库根执行：在子目录直接跑 git apply 会因找不到
# 顶层 lib/ 路径而静默 "Skipped patch" 并返回 0（导致补丁从未真正打入！）。
# 逆序定位已应用的最高序号补丁，再顺序打入其后补丁（避免后续补丁修改前序
# 补丁上下文行时，对前序补丁的 --reverse --check 误报未应用）；应用失败或
# 应用后复核失败均 FATAL_ERROR。
find_package(Git REQUIRED)
execute_process(
    COMMAND "${GIT_EXECUTABLE}" rev-parse --show-toplevel
    WORKING_DIRECTORY "${UXPLAY}"
    OUTPUT_VARIABLE _git_root
    OUTPUT_STRIP_TRAILING_WHITESPACE
    RESULT_VARIABLE _git_root_rc)
if(NOT _git_root_rc EQUAL 0)
    message(FATAL_ERROR "airplay: unable to determine git root for ${UXPLAY}")
endif()
file(RELATIVE_PATH _uxplay_rel "${_git_root}" "${UXPLAY}")
file(GLOB UXPLAY_PATCH_FILES "${UXPLAY_PATCHES}/*.patch")
list(SORT UXPLAY_PATCH_FILES)
list(LENGTH UXPLAY_PATCH_FILES _patch_count)
set(_first_unapplied 0)
if(_patch_count GREATER 0)
    math(EXPR _last_idx "${_patch_count} - 1")
    foreach(_idx RANGE ${_last_idx} 0 -1)
        list(GET UXPLAY_PATCH_FILES ${_idx} _patch)
        execute_process(
            COMMAND "${GIT_EXECUTABLE}" apply --reverse --check "--directory=${_uxplay_rel}" "${_patch}"
            WORKING_DIRECTORY "${_git_root}"
            OUTPUT_QUIET ERROR_QUIET
            RESULT_VARIABLE _rev_rc)
        if(_rev_rc EQUAL 0)
            math(EXPR _first_unapplied "${_idx} + 1")
            break()
        endif()
    endforeach()
endif()
if(_first_unapplied LESS _patch_count)
    math(EXPR _last_idx "${_patch_count} - 1")
    foreach(_idx RANGE ${_first_unapplied} ${_last_idx})
        list(GET UXPLAY_PATCH_FILES ${_idx} _patch)
        execute_process(
            COMMAND "${GIT_EXECUTABLE}" apply "--directory=${_uxplay_rel}" "${_patch}"
            WORKING_DIRECTORY "${_git_root}"
            OUTPUT_VARIABLE _apply_out
            ERROR_VARIABLE _apply_err
            RESULT_VARIABLE _apply_rc)
        if(NOT _apply_rc EQUAL 0)
            message(FATAL_ERROR "UxPlay patch apply failed: ${_patch} (rc=${_apply_rc})\n${_apply_out}\n${_apply_err}")
        endif()
        execute_process(
            COMMAND "${GIT_EXECUTABLE}" apply --reverse --check "--directory=${_uxplay_rel}" "${_patch}"
            WORKING_DIRECTORY "${_git_root}"
            OUTPUT_QUIET ERROR_QUIET
            RESULT_VARIABLE _verify_rc)
        if(NOT _verify_rc EQUAL 0)
            message(FATAL_ERROR "UxPlay patch post-apply verify failed: ${_patch}")
        endif()
        message(STATUS "airplay: applied ${_patch}")
    endforeach()
else()
    message(STATUS "airplay: all ${_patch_count} UxPlay patches already applied")
endif()

# ---- libplist（jqssun 同款 17 个 .c 显式清单，STATIC）----
include("${THIRD_PARTY}/libplist/CMakeLists.txt")

# ---- OpenSSL 3.4.4（openssl-cmake 适配层，crypto/ssl STATIC）----
include("${THIRD_PARTY}/openssl/CMakeLists.android.txt")

# ---- llhttp（UxPlay 内嵌版本，third_party 同源副本，STATIC；T-D1 提前解封——
#      raop/httpd/http_request 在 1.73.6 依赖 llhttp，无法等到 T-D3）----
set(LLHTTP_SRC "${THIRD_PARTY}/llhttp")
add_library(llhttp STATIC
    "${LLHTTP_SRC}/llhttp.c"
    "${LLHTTP_SRC}/api.c"
    "${LLHTTP_SRC}/http.c")
set_target_properties(llhttp PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_include_directories(llhttp PUBLIC "${LLHTTP_SRC}")

# ---- playfair（UxPlay 内嵌副本 uxplay/lib/playfair——内含 playfair.c/playfair.h，
#      omg_hax include 拼写已被上游修复，无需 patches/playfair；独立副本
#      third_party/playfair 仍按 vendored 原样保留不编，T-D2 复核取舍）----
set(PLAYFAIR_SRC "${UXPLAY_LIB}/playfair")
add_library(playfair STATIC
    "${PLAYFAIR_SRC}/playfair.c"
    "${PLAYFAIR_SRC}/hand_garble.c"
    "${PLAYFAIR_SRC}/modified_md5.c"
    "${PLAYFAIR_SRC}/omg_hax.c"
    "${PLAYFAIR_SRC}/sap_hash.c")
set_target_properties(playfair PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_include_directories(playfair PUBLIC "${PLAYFAIR_SRC}")

# ---- raop 状态机裁剪集（UxPlay lib/，构建排除 dnssd.c——airplay_dnssd_shim.c 代替）----
set(RAOP_STATE_MACHINE_SRC
    "${UXPLAY_LIB}/raop.c"
    "${UXPLAY_LIB}/raop_buffer.c"
    "${UXPLAY_LIB}/raop_rtp.c"
    "${UXPLAY_LIB}/raop_rtp_mirror.c"
    "${UXPLAY_LIB}/raop_ntp.c"
    "${UXPLAY_LIB}/airplay_video.c"
    "${UXPLAY_LIB}/httpd.c"
    "${UXPLAY_LIB}/http_request.c"
    "${UXPLAY_LIB}/http_response.c"
    "${UXPLAY_LIB}/pairing.c"
    "${UXPLAY_LIB}/srp.c"
    "${UXPLAY_LIB}/crypto.c"
    "${UXPLAY_LIB}/mirror_buffer.c"
    "${UXPLAY_LIB}/netutils.c"
    "${UXPLAY_LIB}/utils.c"
    "${UXPLAY_LIB}/logger.c"
    "${UXPLAY_LIB}/byteutils.c"
    "${UXPLAY_LIB}/compat.c"
    "${UXPLAY_LIB}/fairplay_playfair.c")

# ---- JNI 桥 + 链接探针 + RTSP 端点组胶水 + pair-verify/fp-setup/身份编排胶水 + dnssd shim + HTTP 端点面 + 流通道面 ----
# （T-D2：plan 步骤 1「解封 playfair」已在 T-D1 提前完成（上方内嵌副本 STATIC）。
#   T-D3：plan 步骤 1「解封 llhttp」为死文字——llhttp 已在 T-D1 提前解封（上方
#   STATIC，raop/httpd/http_request 1.73.6 硬依赖）；T-D4：plan 步骤
#   「stream_glue.c 新增 7100/UDP socket + Create mirror_unpack.c/aes_ctr.c」为
#   死文字——拆包/AES-CTR/socket 全由 vendored 原生承接（raop_rtp_mirror.c/
#   mirror_buffer.c/SETUP 建链），stream_glue.c=回环自测+出口数据面（见该文件头）。）
add_library(airplay SHARED
    jni_bridge.c
    probe.c
    rtsp_glue.c
    pair_verify_glue.c
    http_endpoints.c
    stream_glue.c
    airplay_dnssd_shim.c
    ${RAOP_STATE_MACHINE_SRC})

target_include_directories(airplay PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${UXPLAY_LIB}")
target_compile_definitions(airplay PRIVATE
    AIRPLAY_NO_RENDERERS=1
    AIRPLAY_NO_DNSSD_ANNOUNCE=1
    AIRPLAY_NO_BLE=1
    AIRPLAY_NO_AIRPLAY2=1
    # libplist 2.6.0（jqssun 同款）具备 plist_get_data_ptr——UxPlay http_handlers.h
    # 的 PLIST_210 分支（现代 data_ptr API）为本 libplist 版本的正确路径；
    # 非 PLIST_210 分支的 plist_get_data_val 返回值签名不匹配（void vs char*）。
    PLIST_210=1)
target_compile_options(airplay PRIVATE
    -fstack-protector-strong
    "$<$<NOT:$<CONFIG:Debug>>:-D_FORTIFY_SOURCE=2>")
target_link_options(airplay PRIVATE
    -Wl,-z,relro,-z,now)
target_link_libraries(airplay PRIVATE ssl crypto plist llhttp playfair log android)
