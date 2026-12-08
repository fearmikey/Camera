# Desktop harness for the app's HDR fusion. Not part of the Android build: it compiles
# app/src/main/cpp/HdrFusion.cpp (OpenCV core + imgproc + photo) and times it against
# OpenCV's full Mertens fusion on the same frames.
cmake_minimum_required(VERSION 3.16)

project(hdr_harness CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

find_package(OpenCV REQUIRED COMPONENTS core imgproc photo)

set(ENGINE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp")

add_executable(hdr_bench main.cpp "${ENGINE_DIR}/HdrFusion.cpp")
target_include_directories(hdr_bench PRIVATE "${ENGINE_DIR}" ${OpenCV_INCLUDE_DIRS})
target_link_libraries(hdr_bench PRIVATE ${OpenCV_LIBS})
