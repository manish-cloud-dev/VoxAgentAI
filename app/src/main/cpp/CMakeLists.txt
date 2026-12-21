cmake_minimum_required(VERSION 3.22.1)
project("llama_android")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Keep -O3 active in Debug builds so ARM NEON runs at full speed
set(CMAKE_C_FLAGS_DEBUG "${CMAKE_C_FLAGS_DEBUG} -O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG} -O3 -DNDEBUG")

# Disable mmap so FUSE / Scoped Storage GGUF files never trigger SIGBUS
set(GGML_USE_MMAP OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)

# Disable unnecessary llama.cpp targets
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp)

add_library(llama_android SHARED llama_android.cpp)

target_compile_options(llama_android PRIVATE
    -O3
    -ffast-math
)

target_include_directories(llama_android PRIVATE
    llama.cpp/include
    llama.cpp/ggml/include
)

find_library(log-lib log)

target_link_libraries(llama_android
    llama
    ggml
    ${log-lib}
)
