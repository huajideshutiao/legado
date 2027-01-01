cmake_minimum_required(VERSION 3.22.1)
project(quickjs LANGUAGES C CXX)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(COMPAT_QUICKJS_ROOT "${CMAKE_CURRENT_LIST_DIR}")

# 引擎源码: vendored quickjs (来自 cashapp/zipline 1.28.0, 带 Windows 头适配)
set(QUICKJS_CORE_DIR "${COMPAT_QUICKJS_ROOT}/quickjs")
file(GLOB QUICKJS_CORE_SOURCES CONFIGURE_DEPENDS "${QUICKJS_CORE_DIR}/*.c")

# 公共补丁: 只取 finalization-registry / global-gc;
# context-no-eval.c 被有意排除 —— 官方构建用它移除 eval, 而本包必须能执行源码字符串
set(QUICKJS_COMMON_SOURCES
    "${COMPAT_QUICKJS_ROOT}/common/finalization-registry.c"
    "${COMPAT_QUICKJS_ROOT}/common/global-gc.c"
)

add_library(quickjs SHARED
    ${QUICKJS_CORE_SOURCES}
    ${QUICKJS_COMMON_SOURCES}
    "${COMPAT_QUICKJS_ROOT}/Context.cpp"
    "${COMPAT_QUICKJS_ROOT}/ExceptionThrowers.cpp"
    "${COMPAT_QUICKJS_ROOT}/InboundCallChannel.cpp"
    "${COMPAT_QUICKJS_ROOT}/OutboundCallChannel.cpp"
    "${COMPAT_QUICKJS_ROOT}/quickjs-jni.cpp"
)

target_include_directories(quickjs PRIVATE
    "${COMPAT_QUICKJS_ROOT}"
    "${QUICKJS_CORE_DIR}"
)

# Android 使用 NDK 的 JNI 头，交叉编译 macOS 时使用仓库内的 Unix 头。
if (ANDROID)
    # NDK 自带 jni.h, 无需额外路径
elseif(APPLE AND CMAKE_CROSSCOMPILING)
    target_include_directories(quickjs PRIVATE "${COMPAT_QUICKJS_ROOT}/include/share"
                                              "${COMPAT_QUICKJS_ROOT}/include/unix")
else ()
    if (NOT JDK_INCLUDE_DIR AND DEFINED ENV{JAVA_HOME})
        set(JDK_INCLUDE_DIR "$ENV{JAVA_HOME}/include")
    endif ()
    if (NOT JDK_INCLUDE_DIR)
        message(FATAL_ERROR "Set -DJDK_INCLUDE_DIR or JAVA_HOME to the JDK include directory")
    endif ()
    target_include_directories(quickjs PRIVATE "${JDK_INCLUDE_DIR}")
    if (WIN32)
        # 上游 Windows 补丁头: 覆盖 JDK jni.h, 使 binding 能在 MinGW 下编译
        target_include_directories(quickjs PRIVATE "${COMPAT_QUICKJS_ROOT}/include/share"
                                                  "${JDK_INCLUDE_DIR}/win32"
                                                  "${COMPAT_QUICKJS_ROOT}/include/windows")
    elseif (APPLE)
        target_include_directories(quickjs PRIVATE "${JDK_INCLUDE_DIR}/darwin"
                                                  "${COMPAT_QUICKJS_ROOT}/include/unix")
    else ()
        target_include_directories(quickjs PRIVATE "${JDK_INCLUDE_DIR}/linux"
                                                  "${COMPAT_QUICKJS_ROOT}/include/unix")
    endif ()
endif ()

find_package(Threads REQUIRED)
target_link_libraries(quickjs PRIVATE Threads::Threads)

if (NOT DEFINED QUICKJS_VERSION)
    file(READ "${QUICKJS_CORE_DIR}/VERSION.txt" QUICKJS_VERSION)
    string(STRIP "${QUICKJS_VERSION}" QUICKJS_VERSION)
endif ()
target_compile_definitions(quickjs PRIVATE CONFIG_VERSION="${QUICKJS_VERSION}")

if (ANDROID)
    target_compile_definitions(quickjs PRIVATE CONFIG_BIGNUM)
    target_link_libraries(quickjs PRIVATE log)
endif ()

set_target_properties(quickjs PROPERTIES
    C_VISIBILITY_PRESET hidden
    CXX_VISIBILITY_PRESET hidden
    POSITION_INDEPENDENT_CODE ON)

# MinGW 默认产出 liblegado 前缀; 包内统一用 {"quickjs.dll"} 等名字, 与旧的加载路径一致
if (WIN32 AND NOT ANDROID)
    set_target_properties(quickjs PROPERTIES PREFIX "")
    # 静态链接 GCC/C++ 运行库: 否则产物依赖 libstdc++-6/winpthread 等 DLL,
    # 宿主机器无这些库时 dlopen 直接报「找不到指定的程序」
    target_link_options(quickjs PRIVATE -static -static-libgcc -static-libstdc++)
endif ()

if (DEFINED COMPAT_QUICKJS_LIBRARY_OUTPUT_DIR)
    set_target_properties(quickjs PROPERTIES
        LIBRARY_OUTPUT_DIRECTORY "${COMPAT_QUICKJS_LIBRARY_OUTPUT_DIR}"
        RUNTIME_OUTPUT_DIRECTORY "${COMPAT_QUICKJS_LIBRARY_OUTPUT_DIR}"
        ARCHIVE_OUTPUT_DIRECTORY "${COMPAT_QUICKJS_LIBRARY_OUTPUT_DIR}")
endif ()
