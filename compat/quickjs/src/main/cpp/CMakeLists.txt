cmake_minimum_required(VERSION 3.22.1)
project(quickjs LANGUAGES C CXX)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

get_filename_component(COMPAT_QUICKJS_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../build/upstream" ABSOLUTE)
set(QUICKJS_SOURCE_DIR "${COMPAT_QUICKJS_ROOT}/quickjs/common/native")
set(QUICKJS_CORE_DIR "${QUICKJS_SOURCE_DIR}/quickjs")
if (NOT EXISTS "${QUICKJS_CORE_DIR}/quickjs.c")
    message(FATAL_ERROR "Pinned QuickJS sources are absent. Run :preparePinnedQuickJsSources first.")
endif ()

file(GLOB QUICKJS_C_SOURCES CONFIGURE_DEPENDS "${QUICKJS_CORE_DIR}/*.c")
file(GLOB QUICKJS_JNI_SOURCES CONFIGURE_DEPENDS "${QUICKJS_SOURCE_DIR}/*.cpp")
add_library(quickjs SHARED
    ${QUICKJS_C_SOURCES}
    ${QUICKJS_JNI_SOURCES}
    "${CMAKE_CURRENT_LIST_DIR}/timed_scripts_jni.cpp")
target_include_directories(quickjs PRIVATE "${QUICKJS_CORE_DIR}" "${QUICKJS_SOURCE_DIR}")
find_package(Threads REQUIRED)
target_link_libraries(quickjs PRIVATE Threads::Threads)

if (NOT DEFINED QUICKJS_VERSION)
    file(READ "${QUICKJS_CORE_DIR}/VERSION" QUICKJS_VERSION)
    string(STRIP "${QUICKJS_VERSION}" QUICKJS_VERSION)
endif ()
target_compile_definitions(quickjs PRIVATE CONFIG_VERSION="${QUICKJS_VERSION}")
if (ANDROID)
    target_compile_definitions(quickjs PRIVATE CONFIG_BIGNUM)
else ()
    if (NOT DEFINED ENV{JAVA_HOME})
        message(FATAL_ERROR "Set JAVA_HOME to a JDK before building the JVM native library.")
    endif ()
    file(TO_CMAKE_PATH "$ENV{JAVA_HOME}" JAVA_HOME_PATH)
    target_include_directories(quickjs PRIVATE "${JAVA_HOME_PATH}/include")
    if (CMAKE_SYSTEM_NAME STREQUAL "Windows")
        target_include_directories(quickjs PRIVATE "${JAVA_HOME_PATH}/include/win32")
    elseif (APPLE OR CMAKE_SYSTEM_NAME STREQUAL "Darwin")
        target_include_directories(quickjs PRIVATE "${JAVA_HOME_PATH}/include/darwin")
    else ()
        target_include_directories(quickjs PRIVATE "${JAVA_HOME_PATH}/include/linux")
    endif ()
endif ()

if (WIN32)
    set_target_properties(quickjs PROPERTIES PREFIX "")
    if (MINGW)
        # Keep winpthreads and compiler runtime dependencies inside the single JVM DLL.
        target_link_options(quickjs PRIVATE -static)
    endif ()
elseif (UNIX AND NOT APPLE AND NOT ANDROID)
    # Keep the C++ runtime inside the single JVM shared library; the OS C runtime stays external.
    target_link_options(quickjs PRIVATE -static-libstdc++ -static-libgcc)
endif ()

if (DEFINED COMPAT_QUICKJS_LIBRARY_OUTPUT_DIR)
    set_target_properties(quickjs PROPERTIES
        LIBRARY_OUTPUT_DIRECTORY "${COMPAT_QUICKJS_LIBRARY_OUTPUT_DIR}"
        RUNTIME_OUTPUT_DIRECTORY "${COMPAT_QUICKJS_LIBRARY_OUTPUT_DIR}"
        ARCHIVE_OUTPUT_DIRECTORY "${COMPAT_QUICKJS_LIBRARY_OUTPUT_DIR}")
endif ()
