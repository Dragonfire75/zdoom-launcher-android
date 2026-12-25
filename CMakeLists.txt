cmake_minimum_required(VERSION 3.22)
project(ZDoomRaylibLauncher LANGUAGES C CXX)

# Root CMake build for the raylib Android NativeActivity APK.
# Build with the Termux Android clang target supplied by build-apk-raylib.sh.
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(ROOT_DIR "${CMAKE_CURRENT_SOURCE_DIR}")
set(RAYLIB_DIR "${ROOT_DIR}/third_party/raylib")
set(RAYLIB_SRC "${RAYLIB_DIR}/src")
set(LAUNCHER_SOURCE "${ROOT_DIR}/raylib-launcher/src/main.cpp")
set(GLUE_DIR "${ROOT_DIR}/third_party/android_native_app_glue")

if(NOT EXISTS "${LAUNCHER_SOURCE}")
    message(FATAL_ERROR "Launcher source missing: ${LAUNCHER_SOURCE}")
endif()
if(NOT EXISTS "${RAYLIB_SRC}/rcore.c")
    message(FATAL_ERROR "Raylib source missing: ${RAYLIB_SRC}/rcore.c")
endif()
if(NOT EXISTS "${GLUE_DIR}/android_native_app_glue.c")
    message(FATAL_ERROR "android_native_app_glue.c missing: ${GLUE_DIR}")
endif()

set(RAYLIB_CORE_NAMES rcore.c rshapes.c rtextures.c rtext.c rmodels.c raudio.c utils.c)
set(RAYLIB_SOURCES "")
foreach(source_name IN LISTS RAYLIB_CORE_NAMES)
    if(EXISTS "${RAYLIB_SRC}/${source_name}")
        list(APPEND RAYLIB_SOURCES "${RAYLIB_SRC}/${source_name}")
    else()
        message(STATUS "Optional Raylib source not found, skipping ${source_name}")
    endif()
endforeach()

add_library(main SHARED
    "${LAUNCHER_SOURCE}"
    "${ROOT_DIR}/raylib-launcher/src/fopen_shim.cpp"
    ${RAYLIB_SOURCES}
    "${GLUE_DIR}/android_native_app_glue.c"
)
target_link_options(main PRIVATE -Wl,-u,ANativeActivity_onCreate)
set_target_properties(main PROPERTIES OUTPUT_NAME "main")
# 16 KB page size support (Pixel 8+, Android 15): align loadable segments
# to 16 KB or the linker refuses to load libmain.so on those devices.
target_link_options(main PRIVATE -Wl,-z,max-page-size=16384)


# IMPORTANT: do not add raylib/src/external to include directories.
# It contains a Windows compatibility dirent.h that can shadow Android's
# system <dirent.h> and fail with a missing <io.h>.
target_include_directories(main PRIVATE "${RAYLIB_SRC}" "${GLUE_DIR}")
target_compile_definitions(main PRIVATE
    PLATFORM_ANDROID
    GRAPHICS_API_OPENGL_ES2
    SUPPORT_FILEFORMAT_BMP
    SUPPORT_FILEFORMAT_PNG
    SUPPORT_FILEFORMAT_JPG
    SUPPORT_FILEFORMAT_GIF
    SUPPORT_FILEFORMAT_QOI
    SUPPORT_FILEFORMAT_TGA
    SUPPORT_FILEFORMAT_WAV
    SUPPORT_FILEFORMAT_OGG
)
if(ANDROID OR PLATFORM_ANDROID)
    target_link_libraries(main PRIVATE android log EGL GLESv2 OpenSLES dl m)
endif()

add_library(crashlog SHARED "${ROOT_DIR}/raylib-launcher/src/crashlog.cpp")
if(ANDROID OR PLATFORM_ANDROID)
    target_link_libraries(crashlog PRIVATE log dl)
endif()

message(STATUS "Launcher source: ${LAUNCHER_SOURCE}")
message(STATUS "Raylib source: ${RAYLIB_SRC}")
message(STATUS "Native glue: ${GLUE_DIR}")
message(STATUS "Output library: libmain.so")
