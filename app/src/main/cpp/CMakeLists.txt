cmake_minimum_required(VERSION 3.22.1)
project("sky_native" LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# ----------------------------------------------------------------------------------------------
# Always compile native code optimised by default. A Gradle *debug* build would otherwise build
# ggml at -O0, which makes LLM inference 10-50x slower. Pass -DSKY_ALLOW_DEBUG_NATIVE=ON when
# debugging native code or running sanitizers.
# ----------------------------------------------------------------------------------------------
option(SKY_ALLOW_DEBUG_NATIVE "Allow non-Release CMAKE_BUILD_TYPE and custom flags" OFF)
if(NOT SKY_ALLOW_DEBUG_NATIVE)
    set(CMAKE_BUILD_TYPE "Release" CACHE STRING "" FORCE)
    if(NOT CMAKE_C_FLAGS_RELEASE)
        set(CMAKE_C_FLAGS_RELEASE "-O3 -DNDEBUG" CACHE STRING "")
    endif()
    if(NOT CMAKE_CXX_FLAGS_RELEASE)
        set(CMAKE_CXX_FLAGS_RELEASE "-O3 -DNDEBUG" CACHE STRING "")
    endif()
endif()

# 16 KB page alignment required for modern Android 15+ arm64-v8a devices.
# Apply globally before llama.cpp so libllama.so and libggml*.so are aligned too (N21).
set(PAGE_ALIGN_FLAGS "-Wl,-z,max-page-size=16384")
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} ${PAGE_ALIGN_FLAGS}")

find_library(log-lib log)
find_library(android-lib android)

# ----------------------------------------------------------------------------------------------
# 1. llama.cpp (pinned release b12282)
#
#    Source resolution order:
#      a) -DSKY_LLAMA_CPP_DIR=/path/to/llama.cpp
#      b) <repo>/third_party/llama.cpp   (e.g. `git clone` / submodule)
#      c) FetchContent from GitHub at configure time (default; needs git + internet once)
#
#    The CPU backend is built as runtime-selected variants (dotprod / i8mm / fp16 / SVE ...), so a
#    single APK runs on every arm64 phone and uses the fastest kernels the SoC supports.
# ----------------------------------------------------------------------------------------------
set(BUILD_SHARED_LIBS      ON  CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL        ON  CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS  ON  CACHE BOOL "" FORCE)
set(GGML_CPU_REPACK        ON  CACHE BOOL "" FORCE)
set(GGML_NATIVE            OFF CACHE BOOL "" FORCE)
# Enable OpenMP so ggml reuses a persistent thread pool instead of recreating threads per token
# (PERF-S1). Ensure libomp.so is packaged from the NDK if Android reports libomp.so not found.
set(GGML_OPENMP            ON  CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE         OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI      OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL          OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON     OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER     OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP        OFF CACHE BOOL "" FORCE)

set(SKY_LOCAL_LLAMA "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp")
if(SKY_LLAMA_CPP_DIR AND EXISTS "${SKY_LLAMA_CPP_DIR}/CMakeLists.txt")
    message(STATUS "Sky: using llama.cpp from ${SKY_LLAMA_CPP_DIR}")
    add_subdirectory("${SKY_LLAMA_CPP_DIR}" llama_cpp_build)
elseif(EXISTS "${SKY_LOCAL_LLAMA}/CMakeLists.txt")
    message(STATUS "Sky: using vendored llama.cpp at ${SKY_LOCAL_LLAMA}")
    add_subdirectory("${SKY_LOCAL_LLAMA}" llama_cpp_build)
else()
    # Note (N20): pin to an immutable commit SHA or vendor third_party/llama.cpp for offline builds.
    include(FetchContent)
    set(FETCHCONTENT_QUIET OFF)
    FetchContent_Declare(
        llama_cpp
        GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
        GIT_TAG        b12282
        GIT_SHALLOW    TRUE
    )
    FetchContent_MakeAvailable(llama_cpp)
endif()

# 2. Real llama.cpp inference bridge (libllama_jni.so)
add_library(llama_jni SHARED llama_jni.cpp)
target_link_libraries(llama_jni PRIVATE llama ${log-lib} ${android-lib})
target_link_options(llama_jni PRIVATE "${PAGE_ALIGN_FLAGS}")

# 3. Needle JNI (hashing embeddings for semantic search; stub unless libneedle.a is provided)
add_library(needle_jni SHARED needle_jni.cpp)

# If prebuilt libneedle.a is present in jniLibs/arm64-v8a, link it directly
if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libneedle.a")
    add_library(needle_static STATIC IMPORTED)
    set_target_properties(needle_static PROPERTIES
        IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libneedle.a"
    )
    target_compile_definitions(needle_jni PRIVATE HAVE_PREBUILT_LIBNEEDLE=1)
    target_link_libraries(needle_jni PRIVATE needle_static ${log-lib} ${android-lib})
else()
    target_link_libraries(needle_jni PRIVATE ${log-lib} ${android-lib})
endif()

target_link_options(needle_jni PRIVATE "${PAGE_ALIGN_FLAGS}")
