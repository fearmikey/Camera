# Desktop harness for Zoom Enhance. Not part of the Android build: it compiles
# app/src/main/cpp/ZoomEnhanceNet.cpp and OnnxPin.cpp (OpenCV core + imgproc, ONNX Runtime)
# against a desktop OpenCV and ONNX Runtime and runs the app's own model.
cmake_minimum_required(VERSION 3.16)

project(zoom_enhance_harness CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

find_package(OpenCV REQUIRED COMPONENTS core imgproc)

# ONNX Runtime, the version the app uses (gradle/libs.versions.toml): the library from its Python
# wheel (pip install onnxruntime==1.32.0; run.sh finds it) and the C/C++ headers the app's build
# unpacks from the Android AAR (./gradlew :app:unpackOnnxRuntime). Same as tools/portrait-harness.
set(ORT_LIBRARY "" CACHE FILEPATH "libonnxruntime.so of the ONNX Runtime version the app uses")
set(ORT_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../app/build/onnxruntime/headers" CACHE PATH
        "ONNX Runtime C/C++ headers")
if(NOT EXISTS "${ORT_LIBRARY}")
    message(FATAL_ERROR "Set ORT_LIBRARY to libonnxruntime.so (pip install onnxruntime==1.32.0, see run.sh)")
endif()
if(NOT EXISTS "${ORT_INCLUDE_DIR}/onnxruntime_cxx_api.h")
    message(FATAL_ERROR "No ONNX Runtime headers in ${ORT_INCLUDE_DIR}: run ./gradlew :app:unpackOnnxRuntime")
endif()
# The wheel ships only libonnxruntime.so.1.32.0 but its SONAME is libonnxruntime.so.1: link
# through a symlink of that name, whose directory ends up in the program's RPATH.
get_filename_component(ORT_LIBRARY_NAME "${ORT_LIBRARY}" NAME)
string(REGEX REPLACE "^(libonnxruntime\\.so\\.[0-9]+).*$" "\\1" ORT_SONAME "${ORT_LIBRARY_NAME}")
set(ORT_LINK "${CMAKE_BINARY_DIR}/onnxruntime/${ORT_SONAME}")
file(MAKE_DIRECTORY "${CMAKE_BINARY_DIR}/onnxruntime")
file(CREATE_LINK "${ORT_LIBRARY}" "${ORT_LINK}" SYMBOLIC)

set(ENGINE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../app/src/main/cpp")
get_filename_component(MODEL_FILE
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../app/src/main/assets/models/realesr_general_x4v3_dni.onnx" ABSOLUTE)

add_executable(zoom_enhance main.cpp "${ENGINE_DIR}/ZoomEnhanceNet.cpp" "${ENGINE_DIR}/OnnxPin.cpp")
target_compile_options(zoom_enhance PRIVATE -Wall -Wextra)
target_include_directories(zoom_enhance PRIVATE "${ENGINE_DIR}" ${OpenCV_INCLUDE_DIRS} "${ORT_INCLUDE_DIR}")
target_link_libraries(zoom_enhance PRIVATE ${OpenCV_LIBS} "${ORT_LINK}")
target_compile_definitions(zoom_enhance PRIVATE ZOOM_MODEL_FILE="${MODEL_FILE}")
