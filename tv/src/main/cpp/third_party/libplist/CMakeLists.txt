# M6 T-A3 libplist 静态编译清单（jqssun CMakeLists 44-64 行同款模式，17 个 C 文件显式清单）
# 红线（T-A3/A11 口径）：STATIC，不独立出 .so，最终链入 libairplay.so。
set(PLIST_SRC "${CMAKE_CURRENT_LIST_DIR}/src")
set(PLIST_CNARY "${CMAKE_CURRENT_LIST_DIR}/libcnary")

# A11/JNI 红线：最终链入 libairplay.so（SHARED），STATIC 库需 PIC（POSITION_INDEPENDENT_CODE）
add_library(plist STATIC
    ${PLIST_SRC}/base64.c
    ${PLIST_SRC}/bplist.c
    ${PLIST_SRC}/bytearray.c
    ${PLIST_SRC}/hashtable.c
    ${PLIST_SRC}/jplist.c
    ${PLIST_SRC}/jsmn.c
    ${PLIST_SRC}/oplist.c
    ${PLIST_SRC}/out-default.c
    ${PLIST_SRC}/out-limd.c
    ${PLIST_SRC}/out-plutil.c
    ${PLIST_SRC}/plist.c
    ${PLIST_SRC}/ptrarray.c
    ${PLIST_SRC}/time64.c
    ${PLIST_SRC}/xplist.c
    ${PLIST_CNARY}/cnary.c
    ${PLIST_CNARY}/node.c
    ${PLIST_CNARY}/node_list.c
)
set_target_properties(plist PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_include_directories(plist
    PUBLIC "${CMAKE_CURRENT_LIST_DIR}/include"
    PRIVATE "${PLIST_SRC}" "${PLIST_CNARY}/include")
target_compile_definitions(plist PRIVATE
    _GNU_SOURCE
    HAVE_STRNDUP
    PACKAGE_VERSION="2.6.0"
)
