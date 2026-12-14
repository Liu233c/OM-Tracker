cmake_minimum_required(VERSION 3.22.1)
project(ompreproc LANGUAGES CXX)

add_library(ompreproc SHARED preproc_neon.cpp)

target_compile_features(ompreproc PRIVATE cxx_std_17)
target_compile_options(ompreproc PRIVATE -O3 -fvisibility=hidden -ffast-math)
# Enforce 16 KB ELF LOAD alignment for Android 15/16/17 compatibility
target_link_options(ompreproc PRIVATE "-Wl,-z,max-page-size=16384")
