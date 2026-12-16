cmake_minimum_required(VERSION 3.22)
project(beambox_whisper CXX C)

set(CMAKE_CXX_STANDARD 17)

# NDK r27 does not opt into 16 KiB ELF segment alignment by default. Android
# 15+ devices and current Play submissions require every shared object,
# including dynamically loaded ggml variants, to support 16 KiB pages.
if(ANDROID)
    add_link_options(
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384")
endif()

# android/third_party/whisper.cpp, relative to app/src/main/cpp
set(WHISPER_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/whisper.cpp)
if(NOT EXISTS ${WHISPER_DIR}/src/whisper.cpp)
    message(FATAL_ERROR "whisper.cpp not found at ${WHISPER_DIR}. Run tools/fetch_whisper.sh")
endif()

# Build ggml's Android CPU variants as separate shared backends. The baseline
# arm64-v8a ABI guarantees ARMv8-A, but dotprod, fp16 vector arithmetic, and i8mm
# are optional. ggml scores the variants at runtime and loads the fastest one
# supported by the actual SoC, avoiding SIGILL on older 64-bit phones.
unset(GGML_CPU_ARM_ARCH CACHE)  # clear the pre-migration single-architecture cache value
set(GGML_CPU              ON  CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS ON  CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL       ON  CACHE BOOL "" FORCE)
set(GGML_OPENMP           OFF CACHE BOOL "" FORCE)  # no libomp in the NDK sysroot
set(GGML_LLAMAFILE        OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS     ON  CACHE BOOL "" FORCE)
add_subdirectory(${WHISPER_DIR}/ggml ${CMAKE_CURRENT_BINARY_DIR}/ggml)

add_library(beambox_whisper SHARED
    ${WHISPER_DIR}/src/whisper.cpp
    whisper_jni.cpp
)

target_include_directories(beambox_whisper PRIVATE
    ${WHISPER_DIR}
    ${WHISPER_DIR}/src
    ${WHISPER_DIR}/include
    ${WHISPER_DIR}/ggml/include
    ${WHISPER_DIR}/ggml/src
)

# whisper.cpp expects its version to be injected by the build; without this the
# library fails to compile whisper_version(). Upstream sets it as three separate
# CMake variables, so read those rather than the project() line.
file(READ "${WHISPER_DIR}/CMakeLists.txt" _whisper_cmake)
set(WHISPER_VERSION_STR "unknown")
if(_whisper_cmake MATCHES "WHISPER_VERSION_MAJOR ([0-9]+)")
    set(_v_major ${CMAKE_MATCH_1})
    string(REGEX MATCH "WHISPER_VERSION_MINOR ([0-9]+)" _ "${_whisper_cmake}")
    set(_v_minor ${CMAKE_MATCH_1})
    string(REGEX MATCH "WHISPER_VERSION_PATCH ([0-9]+)" _ "${_whisper_cmake}")
    set(_v_patch ${CMAKE_MATCH_1})
    set(WHISPER_VERSION_STR "${_v_major}.${_v_minor}.${_v_patch}")
endif()
message(STATUS "whisper.cpp version: ${WHISPER_VERSION_STR}")

target_compile_definitions(beambox_whisper PRIVATE
    WHISPER_VERSION="${WHISPER_VERSION_STR}")

# Keep the JNI/Whisper layer on the ABI baseline. Optimized math lives only in
# the runtime-selected ggml backend modules above.
target_compile_options(beambox_whisper PRIVATE
    -march=armv8-a -O3 -fvisibility=hidden)

find_library(LOG_LIB log)
target_link_libraries(beambox_whisper ${LOG_LIB} android ggml)
