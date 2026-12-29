cmake_minimum_required(VERSION 3.22.1)
project(lumapro_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Offline SPIR-V compilation of Vulkan 1.3 Compute shaders via NDK glslc
find_program(GLSLC_EXECUTABLE
    NAMES glslc
    HINTS
        "${ANDROID_NDK}/shader-tools/linux-x86_64"
        "${ANDROID_NDK}/shader-tools/darwin-x86_64"
        "${ANDROID_NDK}/shader-tools/windows-x86_64"
        "/opt/android-sdk/ndk/27.2.12479018/shader-tools/linux-x86_64"
    REQUIRED
)

set(SHADER_SRC_DIR "${CMAKE_CURRENT_SOURCE_DIR}/shaders")
set(SHADER_GEN_DIR "${CMAKE_CURRENT_BINARY_DIR}/generated_shaders")
file(MAKE_DIRECTORY "${SHADER_GEN_DIR}")

set(COMPUTE_SHADERS
    01_ref_demosaic
    02_sabre_bayer_accum
    03_hdr_resolve_grade
    04_chroma_psf_finish
)

set(GENERATED_SPV_HEADERS "")
foreach(SHADER_NAME ${COMPUTE_SHADERS})
    set(SRC_FILE "${SHADER_SRC_DIR}/${SHADER_NAME}.comp")
    set(OUT_HDR "${SHADER_GEN_DIR}/${SHADER_NAME}.spv.h")
    add_custom_command(
        OUTPUT "${OUT_HDR}"
        COMMAND "${GLSLC_EXECUTABLE}"
                -fshader-stage=compute
                --target-env=vulkan1.1
                -O
                -mfmt=c
                "${SRC_FILE}"
                -o "${OUT_HDR}"
        DEPENDS "${SRC_FILE}"
        COMMENT "Compiling Vulkan Compute shader ${SHADER_NAME}.comp -> SPIR-V"
        VERBATIM
    )
    list(APPEND GENERATED_SPV_HEADERS "${OUT_HDR}")
endforeach()

add_custom_target(lumapro_shaders DEPENDS ${GENERATED_SPV_HEADERS})

add_library(
    lumapro_native
    SHARED
    neon_align.cpp
    raw_ring_buffer.cpp
    vk_device_probe.cpp
    jpeg_encoder.cpp
    vk_compute_engine.cpp
    lumapro_jni.cpp
)

add_dependencies(lumapro_native lumapro_shaders)

target_include_directories(
    lumapro_native
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${SHADER_GEN_DIR}
)

target_compile_definitions(
    lumapro_native
    PRIVATE
    VK_USE_PLATFORM_ANDROID_KHR=1
)

target_compile_options(
    lumapro_native
    PRIVATE
    -O3
    -ffast-math
    -fno-exceptions
    -fno-rtti
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

if (ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_options(
        lumapro_native
        PRIVATE
        -march=armv8.2-a+dotprod+fp16
    )
endif()

find_library(log-lib log)
find_library(android-lib android)
find_library(mediandk-lib mediandk)
find_library(vulkan-lib vulkan)

target_link_libraries(
    lumapro_native
    PRIVATE
    ${mediandk-lib}
    ${android-lib}
    ${vulkan-lib}
    ${log-lib}
    m
)
