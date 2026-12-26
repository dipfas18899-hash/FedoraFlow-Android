cmake_minimum_required(VERSION 3.22.1)
project(fedoraflow_profiler LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(fedoraflow_profiler SHARED
    hardware_profiler_jni.cpp
)

target_compile_options(fedoraflow_profiler PRIVATE
    -Wall
    -Wextra
    -O2
    -fvisibility=hidden
)

# Enforce 16 KiB ELF PT_LOAD alignment required on Android 15+/targetSdk 36.
target_link_options(fedoraflow_profiler PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(fedoraflow_profiler PRIVATE
    log
    EGL
    GLESv2
    vulkan
    aaudio
)
