cmake_minimum_required(VERSION 3.22.1)
project(helioraw_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(helioraw_native SHARED
    helioraw_jni.cpp
    hdr_plus_engine.cpp
    long_exposure_stacker.cpp
    yuv_compute_engine.cpp
)

target_include_directories(helioraw_native PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(helioraw_native
    ${log-lib}
    ${android-lib}
)
