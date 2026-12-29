cmake_minimum_required(VERSION 3.18)
project(netq_jni C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(NETQ_BUILD_SHARED OFF CACHE BOOL "" FORCE)
# This project provides both bridges; do not also build the core's monitor-only host target.
set(NETQ_BUILD_JNI OFF)
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../../native ${CMAKE_CURRENT_BINARY_DIR}/netq-core)
add_library(netq_jni SHARED netq_jni.cpp netq_traffic_jni.cpp)
target_link_libraries(netq_jni PRIVATE netq-core)
set_target_properties(netq_jni PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN YES)

if(ANDROID)
  target_link_options(netq_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
  )
else()
  # Standalone host checks can exercise both JNI bridges without an Android runtime.
  find_package(JNI REQUIRED)
  target_include_directories(netq_jni PRIVATE ${JNI_INCLUDE_DIRS})
endif()
