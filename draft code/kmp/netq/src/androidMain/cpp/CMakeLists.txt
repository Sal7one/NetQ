cmake_minimum_required(VERSION 3.18)
project(netq_jni C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_library(netq_jni SHARED
  netq_jni.cpp
  core/log_ema_estimator.cpp
  core/hysteresis.cpp
  core/quality_classifier.cpp
  core/netq_monitor.cpp
  core/netq_error.cpp
)

target_include_directories(netq_jni PRIVATE
  ${CMAKE_CURRENT_SOURCE_DIR}/include
)

find_library(log-lib log)
target_link_libraries(netq_jni PRIVATE ${log-lib})
