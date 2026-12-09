# Desktop harness for the app's Portrait pipeline. Not part of the Android build: it compiles
# app/src/main/cpp/PortraitEngine.cpp (OpenCV core + imgproc only), PortraitSegNet.cpp (OpenCV
# dnn) and PortraitDepthNet.cpp (ONNX Runtime) against the system OpenCV and a desktop ONNX
# Runtime, and runs the app's own models.
cmake_minimum_required(VERSION 3.16)

project(portrait_harness CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

find_package(OpenCV REQUIRED COMPONENTS core imgproc imgcodecs objdetect dnn)

# ONNX Runtime, the version the app uses (gradle/libs.versions.toml): the library from its Python
# wheel (pip install onnxruntime==1.32.0 ships onnxruntime/capi/libonnxruntime.so.1.32.0; run.sh
# finds it) and the C/C++ headers the app's build unpacks from the Android AAR
# (./gradlew :app:unpackOnnxRuntime).
set(ORT_LIBRARY "" CACHE FILEPATH "libonnxruntime.so of the ONNX Runtime version the app uses")
set(ORT_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/build/onnxruntime/headers" CACHE PATH
        "ONNX Runtime C/C++ headers")
if(NOT EXISTS "${ORT_LIBRARY}")
    message(FATAL_ERROR "Set ORT_LIBRARY to libonnxruntime.so (pip install onnxruntime==1.32.0, see run.sh)")
endif()
if(NOT EXISTS "${ORT_INCLUDE_DIR}/onnxruntime_cxx_api.h")
    message(FATAL_ERROR "No ONNX Runtime headers in ${ORT_INCLUDE_DIR}: run ./gradlew :app:unpackOnnxRuntime")
endif()
# The wheel ships only libonnxruntime.so.1.32.0, but the library's SONAME (what the programs look
# for at run time) is libonnxruntime.so.1: link through a symlink of that name in the build tree,
# whose directory then ends up in the programs' RPATH.
get_filename_component(ORT_LIBRARY_NAME "${ORT_LIBRARY}" NAME)
string(REGEX REPLACE "^(libonnxruntime\\.so\\.[0-9]+).*$" "\\1" ORT_SONAME "${ORT_LIBRARY_NAME}")
set(ORT_LINK "${CMAKE_BINARY_DIR}/onnxruntime/${ORT_SONAME}")
file(MAKE_DIRECTORY "${CMAKE_BINARY_DIR}/onnxruntime")
file(CREATE_LINK "${ORT_LIBRARY}" "${ORT_LINK}" SYMBOLIC)

set(ENGINE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp")
get_filename_component(MODEL_FILE
        "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/assets/models/human_segmentation_pphumanseg_2023mar.onnx"
        ABSOLUTE)
get_filename_component(DEPTH_MODEL_FILE
        "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/assets/models/depth_anything_v2_small.onnx"
        ABSOLUTE)

add_library(portrait_engine STATIC
        "${ENGINE_DIR}/PortraitEngine.cpp"
        "${ENGINE_DIR}/PortraitSegNet.cpp"
        "${ENGINE_DIR}/PortraitDepthNet.cpp")
target_include_directories(portrait_engine PUBLIC "${ENGINE_DIR}" ${OpenCV_INCLUDE_DIRS} "${ORT_INCLUDE_DIR}")
target_link_libraries(portrait_engine PUBLIC ${OpenCV_LIBS} "${ORT_LINK}")

add_executable(portrait_synthetic synthetic.cpp)
target_link_libraries(portrait_synthetic PRIVATE portrait_engine)

# The motion measure that hides the live blur, over a sequence of frames (see motion.cpp).
add_executable(portrait_motion motion.cpp)
target_link_libraries(portrait_motion PRIVATE portrait_engine)

add_executable(portrait_drift drift.cpp)
target_link_libraries(portrait_drift PRIVATE portrait_engine)

add_executable(portrait_photo photo.cpp)
target_link_libraries(portrait_photo PRIVATE portrait_engine)
target_compile_definitions(portrait_photo PRIVATE
        PORTRAIT_MODEL_FILE="${MODEL_FILE}"
        PORTRAIT_DEPTH_MODEL_FILE="${DEPTH_MODEL_FILE}")

# The viewfinder's subject without a face over simulated hand-held frames, against the photo's
# (see preview.cpp).
add_executable(portrait_preview preview.cpp)
target_link_libraries(portrait_preview PRIVATE portrait_engine)
target_compile_definitions(portrait_preview PRIVATE
        PORTRAIT_MODEL_FILE="${MODEL_FILE}"
        PORTRAIT_DEPTH_MODEL_FILE="${DEPTH_MODEL_FILE}")
