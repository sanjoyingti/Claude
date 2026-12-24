cmake_minimum_required(VERSION 3.22.1)
project(arinwhisper C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_BUILD_TYPE Release)
set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)

set(WHISPER_BUILD_TESTS OFF)
set(WHISPER_BUILD_EXAMPLES OFF)
set(WHISPER_BUILD_SERVER OFF)
set(GGML_OPENMP OFF)
set(GGML_NATIVE OFF)
set(GGML_LLAMAFILE OFF)

if (ANDROID_ABI STREQUAL "arm64-v8a")
    # One maths library per processor generation; the best one is picked on the phone (see loadBackends).
    set(BUILD_SHARED_LIBS ON)
    set(GGML_BACKEND_DL ON)
    set(GGML_CPU_ALL_VARIANTS ON)
else ()
    set(BUILD_SHARED_LIBS OFF)
endif ()

include(FetchContent)
FetchContent_Declare(whisper
    GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp.git
    GIT_TAG d1be6fde11ac6e0407606b4e42fe72d34add8037
    # very short sounds could end the whole app
    PATCH_COMMAND git checkout -- src/whisper.cpp COMMAND git apply --ignore-whitespace ${CMAKE_CURRENT_SOURCE_DIR}/whisper.patch
    UPDATE_DISCONNECTED ON
)
FetchContent_MakeAvailable(whisper)

add_library(arinwhisper SHARED arin_whisper.cpp)
target_link_libraries(arinwhisper PRIVATE whisper ggml log)
# 16 KB memory pages (Android 15+)
target_link_options(arinwhisper PRIVATE -Wl,-z,max-page-size=16384)
