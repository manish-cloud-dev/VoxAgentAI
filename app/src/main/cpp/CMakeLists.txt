cmake_minimum_required(VERSION 3.22.1)
project(voxagent_llama CXX C)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Point to cloned llama.cpp directory inside app/src/main/cpp/llama.cpp
set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")

if(NOT EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "llama.cpp not found at ${LLAMA_CPP_DIR}. Run: git clone https://github.com app/src/main/cpp/llama.cpp")
endif()


# Enforce baseline arm64-v8a with mandatory NEON SIMD
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
if(${ANDROID_ABI} STREQUAL "arm64-v8a")
    set(GGML_CPU_ARM_ARCH "armv8-a" CACHE STRING "" FORCE)
endif()

add_subdirectory(${LLAMA_CPP_DIR} build-llama)

add_library(voxagent_jni SHARED
    llama-android.cpp
)

target_include_directories(voxagent_jni PRIVATE
    ${LLAMA_CPP_DIR}/include
    ${LLAMA_CPP_DIR}/ggml/include
    ${LLAMA_CPP_DIR}/src
)

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(voxagent_jni
    llama
    ggml
    ${log-lib}
    ${android-lib}
)
