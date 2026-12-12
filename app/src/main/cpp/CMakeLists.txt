# Beamio Opus JNI glue — links pinned IMPORTED libbeamio_opus.so (no encode policy here).
cmake_minimum_required(VERSION 3.22.1)
project(beamio_opus_jni LANGUAGES C)

add_library(beamio_opus SHARED IMPORTED)
set_target_properties(beamio_opus PROPERTIES
    IMPORTED_LOCATION
    "${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libbeamio_opus.so"
)

add_library(beamio_opus_jni SHARED beamio_opus_java_jni.c)
target_include_directories(beamio_opus_jni PRIVATE
    "${CMAKE_SOURCE_DIR}/include"
)
target_link_libraries(beamio_opus_jni
    beamio_opus
    log
)
target_link_options(beamio_opus_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
)
