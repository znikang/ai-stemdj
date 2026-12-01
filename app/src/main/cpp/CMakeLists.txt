cmake_minimum_required(VERSION 3.22.1)
project(stemdj C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---------------------------------------------------------------- demucs.cpp (MIT)
# Fetched at configure time, pinned to a commit. Pulls the Eigen submodule too.
include(FetchContent)
FetchContent_Declare(
    demucs_cpp
    GIT_REPOSITORY https://github.com/sevagh/demucs.cpp.git
    GIT_TAG        4edae497a114de1ccb17ac9b4a2b8fc0144714d7
    GIT_SUBMODULES vendor/eigen
    GIT_SHALLOW    FALSE
    SOURCE_SUBDIR  do-not-add-subdirectory  # we build its sources ourselves (its CMake wants BLAS)
)
FetchContent_MakeAvailable(demucs_cpp)

file(GLOB DEMUCS_SOURCES ${demucs_cpp_SOURCE_DIR}/src/*.cpp)
add_library(demucs STATIC ${DEMUCS_SOURCES})
target_include_directories(demucs PUBLIC
    ${demucs_cpp_SOURCE_DIR}/src
    ${demucs_cpp_SOURCE_DIR}/vendor/eigen)
# Inference speed matters a lot here: always optimise, even in Debug builds,
# otherwise separating one song takes many minutes.
target_compile_options(demucs PRIVATE
    -O3 -ffp-contract=fast -freciprocal-math -fno-signed-zeros -fopenmp -w)
target_compile_definitions(demucs PRIVATE NDEBUG)  # Eigen bounds checks off: big speedup
target_link_options(demucs PUBLIC -fopenmp -static-openmp)

# ---------------------------------------------------------------- ONNX Runtime
# Headers + libonnxruntime.so from the official AAR on Maven Central. The NPU
# (QNN) is a plugin execution provider loaded at runtime, not linked here.
# Keep ORT_VERSION in sync with app/build.gradle.kts (which packages the .so).
set(ORT_VERSION 1.32.0)
set(ORT_ARTIFACT onnxruntime-android)
set(ORT_DIR ${CMAKE_BINARY_DIR}/${ORT_ARTIFACT}-${ORT_VERSION})
if(NOT EXISTS ${ORT_DIR}/headers/onnxruntime_cxx_api.h)
    set(ORT_AAR ${CMAKE_BINARY_DIR}/${ORT_ARTIFACT}-${ORT_VERSION}.aar)
    file(DOWNLOAD
        https://repo1.maven.org/maven2/com/microsoft/onnxruntime/${ORT_ARTIFACT}/${ORT_VERSION}/${ORT_ARTIFACT}-${ORT_VERSION}.aar
        ${ORT_AAR} STATUS ORT_DL_STATUS TLS_VERIFY ON)
    list(GET ORT_DL_STATUS 0 ORT_DL_CODE)
    if(NOT ORT_DL_CODE EQUAL 0)
        message(FATAL_ERROR "Downloading ONNX Runtime AAR failed: ${ORT_DL_STATUS}")
    endif()
    file(ARCHIVE_EXTRACT INPUT ${ORT_AAR} DESTINATION ${ORT_DIR})
endif()
set(ORT_LIB ${ORT_DIR}/jni/${ANDROID_ABI}/libonnxruntime.so)

# sevagh/demucs.onnx (MIT): STFT in C++, network in ONNX Runtime.
set(DEMUCS_ONNX_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../Core/third_party/demucs_onnx)
add_library(demucs_onnx STATIC
    ${DEMUCS_ONNX_DIR}/dsp.cpp
    ${DEMUCS_ONNX_DIR}/model_apply.cpp
    ${DEMUCS_ONNX_DIR}/model_inference.cpp)
target_include_directories(demucs_onnx PUBLIC
    ${ORT_DIR}/headers
    ${demucs_cpp_SOURCE_DIR}/vendor/eigen)
target_compile_options(demucs_onnx PRIVATE -O3 -ffp-contract=fast -w)
target_compile_definitions(demucs_onnx PRIVATE NDEBUG)

# ---------------------------------------------------------------- Oboe (prefab AAR)
find_package(oboe REQUIRED CONFIG)

# ---------------------------------------------------------------- LAME (MP3 export, LGPL)
FetchContent_Declare(
    lame
    GIT_REPOSITORY https://github.com/lameproject/lame.git
    GIT_TAG        1f5cc9487284d5950343aa5d4f70de433468070a  # 3.100
)
FetchContent_GetProperties(lame)
if(NOT lame_POPULATED)
    FetchContent_Populate(lame)   # sources only: LAME's own build is autotools
endif()
file(GLOB LAME_SOURCES ${lame_SOURCE_DIR}/libmp3lame/*.c)
add_library(mp3lame STATIC ${LAME_SOURCES})
target_include_directories(mp3lame
    PUBLIC  ${lame_SOURCE_DIR}/include
    PRIVATE ${lame_SOURCE_DIR}/libmp3lame ${CMAKE_CURRENT_SOURCE_DIR}/lame)
target_compile_definitions(mp3lame PRIVATE HAVE_CONFIG_H)
target_compile_options(mp3lame PRIVATE -O2 -w)

# ---------------------------------------------------------------- whisper.cpp (MIT)
# Word-timed lyrics on the phone. CPU only (ggml, NEON + OpenMP), pinned tag.
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(WHISPER_SDL2 OFF CACHE BOOL "" FORCE)
set(WHISPER_CURL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
# whisper-abort.patch: the stop (whisperCancel) is checked between graph nodes, not
# only after a whole 30 s encoder pass (up to a minute on a phone's CPU).
set(WHISPER_PATCH ${CMAKE_CURRENT_SOURCE_DIR}/whisper-abort.patch)
FetchContent_Declare(
    whisper
    GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp.git
    GIT_TAG        v1.7.5
    GIT_SHALLOW    TRUE
    PATCH_COMMAND  sh -c "git apply --reverse --check '${WHISPER_PATCH}' 2>/dev/null || git apply '${WHISPER_PATCH}'"
    UPDATE_DISCONNECTED TRUE
)
FetchContent_MakeAvailable(whisper)

# ---------------------------------------------------------------- our code
set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../Core)

add_library(stemdj SHARED
    ${CORE_DIR}/StemEngine.cpp
    ${CORE_DIR}/BeatTracker.cpp
    ${CORE_DIR}/WavIO.cpp
    ${CORE_DIR}/Resampler.cpp
    ${CORE_DIR}/Separator.cpp
    ${CORE_DIR}/DemucsBackend.cpp
    ${CORE_DIR}/OnnxBackend.cpp
    AudioPlayer.cpp
    jni_bridge.cpp
    mp3_jni.cpp
    whisper_jni.cpp)

target_include_directories(stemdj PRIVATE ${CORE_DIR})
target_compile_options(stemdj PRIVATE -Wall -Wextra -O2 -fopenmp)
target_link_libraries(stemdj mp3lame demucs demucs_onnx whisper ${ORT_LIB} oboe::oboe log android)
# Android 15+ devices may use 16 KB memory pages: align our library's LOAD
# segments to 16 KB (NDK r27 defaults to 4 KB). The prebuilt ORT/QNN/Oboe
# libraries already are.
target_link_options(stemdj PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
