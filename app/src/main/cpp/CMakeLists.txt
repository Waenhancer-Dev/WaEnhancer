cmake_minimum_required(VERSION 3.22.1)
project(waenhancer)

# Ogg
set(BUILD_SHARED_LIBS OFF CACHE BOOL "Build shared libs" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "Build testing" FORCE)
set(INSTALL_DOCS OFF CACHE BOOL "Install docs" FORCE)
set(INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "Install pkgconfig" FORCE)
set(INSTALL_CMAKE_PACKAGE_MODULE OFF CACHE BOOL "Install cmake pkg" FORCE)
add_subdirectory(ogg)

# Opus
set(OPUS_BUILD_TESTS OFF CACHE BOOL "Build tests" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "Build programs" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "Install pkgconfig" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "Install cmake pkg" FORCE)
add_subdirectory(opus)

# libopusenc
set(OPUSENC_SRC
    libopusenc/src/opusenc.c
    libopusenc/src/picture.c
    libopusenc/src/ogg_packer.c
    libopusenc/src/opus_header.c
    libopusenc/src/resample.c
    libopusenc/src/random.c
    libopusenc/src/unicode_support.c
)

add_library(opusenc STATIC ${OPUSENC_SRC})
target_include_directories(opusenc PUBLIC libopusenc/include)
target_include_directories(opusenc PRIVATE libopusenc/src)
target_compile_definitions(opusenc PRIVATE RANDOM_PREFIX=libopusenc OUTSIDE_SPEEX PACKAGE_NAME="\\"libopusenc\\"" PACKAGE_VERSION="\\"0.2.1\\"")
# link libopus and libogg
target_link_libraries(opusenc PUBLIC opus ogg)

# Our App's Native Library
add_library(
    audio_opus_converter
    SHARED
    AudioOpusConverter.cpp
)

target_link_libraries(
    audio_opus_converter
    opusenc
    log
)

# Native root/system command string table
add_library(
    wppenhacer
    SHARED
    root_strings.cpp
)

target_include_directories(wppenhacer PRIVATE ${CMAKE_CURRENT_LIST_DIR})
target_compile_features(wppenhacer PRIVATE cxx_std_17)
target_compile_options(wppenhacer PRIVATE -fvisibility=hidden -fvisibility-inlines-hidden)

# TinyASR on-device speech recognition (Apache-2.0). The Rust staticlib is
# prebuilt per-ABI by tools/build-tinyasr.ps1. Its ARM SIMD path is aarch64-only,
# so it exists only for arm64-v8a and x86_64; on armeabi-v7a the JNI library is a
# no-op stub (HAVE_TINYASR undefined) so the APK still builds for every ABI.
add_library(
    tinyasr_jni
    SHARED
    tinyasr_jni.cpp
)
target_include_directories(tinyasr_jni PRIVATE ${CMAKE_CURRENT_LIST_DIR})
target_compile_features(tinyasr_jni PRIVATE cxx_std_17)

set(TINYASR_LIB "${CMAKE_CURRENT_LIST_DIR}/tinyasr/lib/${ANDROID_ABI}/libtinyasr.a")
if(EXISTS "${TINYASR_LIB}")
    target_compile_definitions(tinyasr_jni PRIVATE HAVE_TINYASR)
    # TinyASR is a Rust staticlib; it needs the C math lib and (for std file I/O)
    # Android's log/dl are already in the sysroot. Link the archive whole so no
    # referenced symbols are dropped.
    target_link_libraries(tinyasr_jni
        -Wl,--whole-archive "${TINYASR_LIB}" -Wl,--no-whole-archive
        log m)
else()
    message(WARNING "libtinyasr.a missing for ABI ${ANDROID_ABI}; building no-op stub. Run tools/build-tinyasr.ps1 to enable local transcription on this ABI.")
    target_link_libraries(tinyasr_jni log)
endif()
