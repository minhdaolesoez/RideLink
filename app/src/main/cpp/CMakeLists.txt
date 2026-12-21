cmake_minimum_required(VERSION 3.22.1)
project(ridelink_rnnoise C CXX)

set(CMAKE_C_STANDARD 99)
set(CMAKE_CXX_STANDARD 17)

set(RNNOISE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/rnnoise)

# Vendored xiph/rnnoise v0.2 (BSD-3-Clause) with the default model weights
# (rnnoise_data-0b50c45) compiled in. Only the runtime pieces needed for
# ARM/AArch64 are built; training tools and x86 RTCD objects are excluded.
set(RNNOISE_SOURCES
    ${RNNOISE_DIR}/src/denoise.c
    ${RNNOISE_DIR}/src/rnn.c
    ${RNNOISE_DIR}/src/pitch.c
    ${RNNOISE_DIR}/src/kiss_fft.c
    ${RNNOISE_DIR}/src/celt_lpc.c
    ${RNNOISE_DIR}/src/nnet.c
    ${RNNOISE_DIR}/src/nnet_default.c
    ${RNNOISE_DIR}/src/parse_lpcnet_weights.c
    ${RNNOISE_DIR}/src/rnnoise_data.c
    ${RNNOISE_DIR}/src/rnnoise_tables.c
)

add_library(ridelink_rnnoise SHARED
    rnnoise_jni.cpp
    ${RNNOISE_SOURCES}
)

target_include_directories(ridelink_rnnoise PRIVATE
    ${RNNOISE_DIR}/include
    ${RNNOISE_DIR}/src
)

target_compile_options(ridelink_rnnoise PRIVATE
    -O3
    -fvisibility=hidden
    -fno-math-errno
    -Wno-unused-function
    -Wno-unused-variable
    -Wno-unused-but-set-variable
)

# AArch64 has Advanced SIMD (NEON) as part of the base ISA. On 32-bit ARM
# enable the NEON FPU explicitly so RNNoise's vector path in vec_neon.h is
# selected (__ARM_NEON is defined by the compiler with -mfpu=neon).
if(ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(ridelink_rnnoise PRIVATE -mfpu=neon -mfloat-abi=softfp)
endif()

target_link_libraries(ridelink_rnnoise PRIVATE m log)
