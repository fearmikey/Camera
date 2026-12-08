cmake_minimum_required(VERSION 3.22.1)

project("panorama_engine")

# OpenCV is consumed as a prefab package from the official Maven Central AAR
# (org.opencv:opencv, Apache-2.0). No prebuilt binaries are vendored in the repo.
find_package(OpenCV REQUIRED CONFIG)

add_library(panorama_engine SHARED
        HdrFusion.cpp
        NightMerge.cpp
        OnnxPin.cpp
        PanoramaEngine.cpp
        PortraitDepthNet.cpp
        PortraitEngine.cpp
        PortraitSegNet.cpp
        ScanEngine.cpp
        panorama_jni.cpp
        vision_jni.cpp
        ZoomBurst.cpp
        ZoomEnhanceNet.cpp)

# ONNX Runtime (MIT) runs Portrait's depth network and Zoom Enhance's upscaler. Its Maven
# Central AAR has no prefab module:
# app/build.gradle.kts (unpackOnnxRuntime) unpacks the library and headers into app/build, which
# runs before this is configured. The headers are added to our target directly (not as the
# imported target's interface), so configuring before the first unpack (an IDE sync) still works.
set(ORT_DIR "${CMAKE_SOURCE_DIR}/../../../build/onnxruntime")
add_library(onnxruntime SHARED IMPORTED)
set_target_properties(onnxruntime PROPERTIES IMPORTED_LOCATION "${ORT_DIR}/jni/${ANDROID_ABI}/libonnxruntime.so")
target_include_directories(panorama_engine PRIVATE "${ORT_DIR}/headers")

target_link_libraries(panorama_engine
        OpenCV::opencv_java4
        onnxruntime
        android
        log
        jnigraphics)

# Debug builds of the app get optimized native code too (after the toolchain's -O0, so it
# wins): the per-pixel loops here are several times slower without it, which made the debug
# app's Portrait, Night and Panorama timings say little about a release. Release builds
# already compile with -O2 and are not affected.
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(panorama_engine PRIVATE -O2)
endif()

# Reproducible builds (F-Droid verifies its build against the signed GitHub release APK):
# the library must not depend on where the repo, the Gradle cache or the NDK live.
# __FILE__ (used by CV_Assert in OpenCV's inline headers) and debug info would otherwise
# embed absolute paths, and the linker's build-id is a hash over that debug info.
get_filename_component(REPO_ROOT "${CMAKE_SOURCE_DIR}/../../../.." ABSOLUTE)
set(REPRO_PREFIX_MAPS "${REPO_ROOT}=.")
if(ANDROID_NDK)
    list(APPEND REPRO_PREFIX_MAPS "${ANDROID_NDK}=ndk")
endif()
get_target_property(OPENCV_INCLUDE_DIRS OpenCV::opencv_java4 INTERFACE_INCLUDE_DIRECTORIES)
if(OPENCV_INCLUDE_DIRS)
    foreach(dir IN LISTS OPENCV_INCLUDE_DIRS)
        list(APPEND REPRO_PREFIX_MAPS "${dir}=opencv")
    endforeach()
endif()
foreach(map IN LISTS REPRO_PREFIX_MAPS)
    target_compile_options(panorama_engine PRIVATE "-ffile-prefix-map=${map}")
endforeach()
target_link_options(panorama_engine PRIVATE "-Wl,--build-id=none")
