cmake_minimum_required(VERSION 3.16)
project(scan_harness CXX)

# Host build of the app's Scan mode code (app/src/main/cpp/ScanEngine.cpp): OpenCV core and
# imgproc only. Point OpenCV_DIR at a build when the system has none (libopencv-dev).
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
find_package(OpenCV REQUIRED COMPONENTS core imgproc)

set(APP_CPP "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp")
add_executable(scan_synthetic synthetic.cpp "${APP_CPP}/ScanEngine.cpp")
target_include_directories(scan_synthetic PRIVATE "${APP_CPP}" ${OpenCV_INCLUDE_DIRS})
target_link_libraries(scan_synthetic PRIVATE ${OpenCV_LIBS})
target_compile_options(scan_synthetic PRIVATE -Wall -Wextra)
