cmake_minimum_required(VERSION 3.22.1)
project(stemdj CXX)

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

# ---------------------------------------------------------------- Oboe (prefab AAR)
find_package(oboe REQUIRED CONFIG)

# ---------------------------------------------------------------- our code
set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../Core)

add_library(stemdj SHARED
    ${CORE_DIR}/StemEngine.cpp
    ${CORE_DIR}/WavIO.cpp
    ${CORE_DIR}/Resampler.cpp
    ${CORE_DIR}/Separator.cpp
    ${CORE_DIR}/DemucsBackend.cpp
    AudioPlayer.cpp
    jni_bridge.cpp)

target_include_directories(stemdj PRIVATE ${CORE_DIR})
target_compile_options(stemdj PRIVATE -Wall -Wextra -O2 -fopenmp)
target_link_libraries(stemdj demucs oboe::oboe log android)
