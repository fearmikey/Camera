# Desktop harness for the app's Portrait pipeline. Not part of the Android build: it compiles
# app/src/main/cpp/PortraitEngine.cpp (OpenCV core + imgproc only), PortraitSegNet.cpp and
# PortraitDepthNet.cpp (OpenCV dnn) against the system OpenCV, and runs the app's own models.
cmake_minimum_required(VERSION 3.16)

project(portrait_harness CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

find_package(OpenCV REQUIRED COMPONENTS core imgproc imgcodecs objdetect dnn)

set(ENGINE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp")
get_filename_component(MODEL_FILE
        "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/assets/models/human_segmentation_pphumanseg_2023mar.onnx"
        ABSOLUTE)
get_filename_component(DEPTH_MODEL_FILE
        "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/assets/models/midas_v21_small_256.onnx"
        ABSOLUTE)

add_library(portrait_engine STATIC
        "${ENGINE_DIR}/PortraitEngine.cpp"
        "${ENGINE_DIR}/PortraitSegNet.cpp"
        "${ENGINE_DIR}/PortraitDepthNet.cpp")
target_include_directories(portrait_engine PUBLIC "${ENGINE_DIR}" ${OpenCV_INCLUDE_DIRS})
target_link_libraries(portrait_engine PUBLIC ${OpenCV_LIBS})

add_executable(portrait_synthetic synthetic.cpp)
target_link_libraries(portrait_synthetic PRIVATE portrait_engine)

# The motion measure that hides the live blur, over a sequence of frames (see motion.cpp).
add_executable(portrait_motion motion.cpp)
target_link_libraries(portrait_motion PRIVATE portrait_engine)

add_executable(portrait_photo photo.cpp)
target_link_libraries(portrait_photo PRIVATE portrait_engine)
target_compile_definitions(portrait_photo PRIVATE
        PORTRAIT_MODEL_FILE="${MODEL_FILE}"
        PORTRAIT_DEPTH_MODEL_FILE="${DEPTH_MODEL_FILE}")
