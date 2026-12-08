# Desktop harness for Zoom Enhance's burst merge. Not part of the Android build: it compiles
# app/src/main/cpp/ZoomBurst.cpp + NightMerge.cpp (OpenCV core + imgproc) and ZoomEnhanceNet.cpp
# (ONNX Runtime) and runs the app's own upscaler. burst.py simulates handheld bursts at high
# digital zoom from sharp photos and compares single-frame and burst results (see README.md).
cmake_minimum_required(VERSION 3.16)

project(zoom_burst_harness CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

find_package(OpenCV REQUIRED COMPONENTS core imgproc)

# ONNX Runtime as in tools/portrait-harness: the library from the Python wheel of the version
# the app uses, the headers the app's build unpacks (./gradlew :app:unpackOnnxRuntime).
set(ORT_LIBRARY "" CACHE FILEPATH "libonnxruntime.so of the ONNX Runtime version the app uses")
set(ORT_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/build/onnxruntime/headers" CACHE PATH
        "ONNX Runtime C/C++ headers")
if(NOT EXISTS "${ORT_LIBRARY}")
    message(FATAL_ERROR "Set ORT_LIBRARY to libonnxruntime.so (pip install onnxruntime==1.32.0, see run.sh)")
endif()
if(NOT EXISTS "${ORT_INCLUDE_DIR}/onnxruntime_cxx_api.h")
    message(FATAL_ERROR "No ONNX Runtime headers in ${ORT_INCLUDE_DIR}: run ./gradlew :app:unpackOnnxRuntime")
endif()
get_filename_component(ORT_LIBRARY_NAME "${ORT_LIBRARY}" NAME)
string(REGEX REPLACE "^(libonnxruntime\\.so\\.[0-9]+).*$" "\\1" ORT_SONAME "${ORT_LIBRARY_NAME}")
set(ORT_LINK "${CMAKE_BINARY_DIR}/onnxruntime/${ORT_SONAME}")
file(MAKE_DIRECTORY "${CMAKE_BINARY_DIR}/onnxruntime")
file(CREATE_LINK "${ORT_LIBRARY}" "${ORT_LINK}" SYMBOLIC)

set(ENGINE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp")

add_executable(zoom_burst main.cpp
        "${ENGINE_DIR}/ZoomBurst.cpp"
        "${ENGINE_DIR}/NightMerge.cpp"
        "${ENGINE_DIR}/ZoomEnhanceNet.cpp")
target_compile_options(zoom_burst PRIVATE -Wall -Wextra)
target_include_directories(zoom_burst PRIVATE "${ENGINE_DIR}" ${OpenCV_INCLUDE_DIRS} "${ORT_INCLUDE_DIR}")
target_link_libraries(zoom_burst PRIVATE ${OpenCV_LIBS} "${ORT_LINK}")
