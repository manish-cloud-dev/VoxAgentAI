cmake_minimum_required(VERSION 3.22.1)
project(voxagent_llama CXX C)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Point to cloned llama.cpp directory inside app/src/main/cpp/llama.cpp
set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")

if(NOT EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "llama.cpp not found at ${LLAMA_CPP_DIR}. Run: git clone https://github.com app/src/main/cpp/llama.cpp")
endif()

# Enable ARMv8.2+ dotprod & fp16 acceleration on modern Android SoCs
if(${ANDROID_ABI} STREQUAL "arm64-v8a")
    add_compile_options(-march=armv8.2-a+fp16+dotprod)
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
