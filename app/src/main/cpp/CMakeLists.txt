cmake_minimum_required(VERSION 3.22.1)
project(ompreproc LANGUAGES CXX)

set(NCNN_ABI_DIR "${NCNN_ROOT}/${ANDROID_ABI}")
set(ncnn_DIR "${NCNN_ABI_DIR}/lib/cmake/ncnn")
find_package(ncnn REQUIRED)
find_library(VULKAN_LIB vulkan)
find_library(ANDROID_LIB android)
find_library(LOG_LIB log)

add_library(ompreproc SHARED
    preproc_neon.cpp
    ncnn_vulkan.cpp
    mimo_bridge.cpp
)

target_compile_features(ompreproc PRIVATE cxx_std_17)
target_compile_options(ompreproc PRIVATE -O3 -fvisibility=hidden -ffast-math)
set_source_files_properties(mimo_bridge.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math")
# Enforce 16 KB ELF LOAD alignment for Android 15/16/17 compatibility
target_link_options(ompreproc PRIVATE "-Wl,-z,max-page-size=16384")

target_link_libraries(ompreproc PRIVATE
    ncnn
    dl
    ${VULKAN_LIB}
    ${ANDROID_LIB}
    ${LOG_LIB}
)
