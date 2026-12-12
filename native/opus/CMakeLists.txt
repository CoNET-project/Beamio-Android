cmake_minimum_required(VERSION 3.16)
project(beamio_opus_android C)

# OPUS_ROOT must point at an extracted libopus 1.6.1 tree (set by scripts/build-android.sh).
set(OPUS_ROOT "" CACHE PATH "Extracted libopus 1.6.1 tree")
set(BEAMIO_OPUS_BUILD_SHARED ON CACHE BOOL "Build libbeamio_opus shared (.so / .dylib)")
set(BEAMIO_OPUS_BUILD_SMOKE OFF CACHE BOOL "Build host smoke binary (macOS/Linux)")
set(BEAMIO_OPUS_DETERMINISTIC ON CACHE BOOL "Deterministic Android .so (SOURCE_DATE_EPOCH + prefix-map + strip)")
# ON = fixed-point production build; OFF = float reference only
set(BEAMIO_OPUS_FIXED_POINT ON CACHE BOOL "Pass OPUS_FIXED_POINT to libopus")

if(OPUS_ROOT STREQUAL "" OR NOT EXISTS "${OPUS_ROOT}/CMakeLists.txt")
  message(FATAL_ERROR "Missing opus sources: set -DOPUS_ROOT= to an extracted libopus 1.6.1 tree")
endif()

# --- Beamio locked opus options (c9 2026-12-10; must match receipt table) ---
set(OPUS_FIXED_POINT ${BEAMIO_OPUS_FIXED_POINT} CACHE BOOL "" FORCE)
set(OPUS_ENABLE_FLOAT_API ON CACHE BOOL "" FORCE)
set(OPUS_FLOAT_APPROX OFF CACHE BOOL "" FORCE)
set(OPUS_DRED OFF CACHE BOOL "" FORCE)
set(OPUS_OSCE OFF CACHE BOOL "" FORCE)
# Not an official option() in 1.6.1; set cache so references see OFF.
set(OPUS_DEEP_PLC OFF CACHE BOOL "Not an option() in opus 1.6.1; forced OFF" FORCE)
set(OPUS_CUSTOM_MODES OFF CACHE BOOL "" FORCE)
set(OPUS_FAST_MATH OFF CACHE BOOL "" FORCE)
set(OPUS_ASSERTIONS OFF CACHE BOOL "" FORCE)
set(OPUS_FIXED_POINT_DEBUG OFF CACHE BOOL "" FORCE)
set(OPUS_DNN_FLOAT_DEBUG OFF CACHE BOOL "" FORCE)
set(OPUS_CHECK_ASM OFF CACHE BOOL "" FORCE)
set(OPUS_FUZZING OFF CACHE BOOL "" FORCE)
set(OPUS_HARDENING ON CACHE BOOL "" FORCE)
set(OPUS_DISABLE_INTRINSICS OFF CACHE BOOL "" FORCE)
# Stack: alloca ON, VLA OFF (mutually exclusive dependent options)
set(OPUS_VAR_ARRAYS OFF CACHE BOOL "" FORCE)
set(OPUS_USE_ALLOCA ON CACHE BOOL "" FORCE)
set(OPUS_NONTHREADSAFE_PSEUDOSTACK OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
endif()

if(BEAMIO_OPUS_DETERMINISTIC)
  if(NOT DEFINED ENV{SOURCE_DATE_EPOCH})
    set(ENV{SOURCE_DATE_EPOCH} "1768348800")
  endif()
  get_filename_component(_OPUS_ABS "${OPUS_ROOT}" ABSOLUTE)
  get_filename_component(_SRC_ABS "${CMAKE_CURRENT_SOURCE_DIR}" ABSOLUTE)
  get_filename_component(_BIN_ABS "${CMAKE_BINARY_DIR}" ABSOLUTE)
  add_compile_options(
    "-ffile-prefix-map=${_OPUS_ABS}=/opus-src"
    "-ffile-prefix-map=${_SRC_ABS}=/beamio-opus-src"
    "-ffile-prefix-map=${_BIN_ABS}=/beamio-opus-build"
  )
endif()

add_subdirectory("${OPUS_ROOT}" "${CMAKE_BINARY_DIR}/opus-build" EXCLUDE_FROM_ALL)

# Android ARM fixed-point: supply celt_pitch_xcorr_neon (missing from Opus CMake).
if(ANDROID AND BEAMIO_OPUS_FIXED_POINT)
  if(ANDROID_ABI MATCHES "^(armeabi-v7a|arm64-v8a)$")
    target_sources(opus PRIVATE
      "${CMAKE_CURRENT_SOURCE_DIR}/cmake/celt_pitch_xcorr_neon_shim.c")
  endif()
endif()

add_library(beamio_opus_jni STATIC
  jni/beamio_opus_jni.c
)
target_include_directories(beamio_opus_jni PUBLIC
  "${CMAKE_CURRENT_SOURCE_DIR}/jni"
)
target_link_libraries(beamio_opus_jni PUBLIC opus)

if(BEAMIO_OPUS_BUILD_SHARED)
  add_library(beamio_opus SHARED
    jni/beamio_opus_jni.c
  )
  target_include_directories(beamio_opus PUBLIC
    "${CMAKE_CURRENT_SOURCE_DIR}/jni"
  )
  target_link_libraries(beamio_opus PRIVATE opus)
  if(ANDROID)
    target_link_options(beamio_opus PRIVATE
      "-Wl,-z,max-page-size=16384"
      "-Wl,-z,common-page-size=16384"
    )
    if(BEAMIO_OPUS_DETERMINISTIC)
      target_link_options(beamio_opus PRIVATE "-Wl,--build-id=none")
    endif()
  endif()
  set_target_properties(beamio_opus PROPERTIES
    OUTPUT_NAME "beamio_opus"
    C_VISIBILITY_PRESET default
  )
endif()

if(BEAMIO_OPUS_BUILD_SMOKE)
  add_executable(beamio_opus_smoke
    smoke/beamio_opus_smoke.c
  )
  target_link_libraries(beamio_opus_smoke PRIVATE beamio_opus_jni m)
endif()
