cmake_minimum_required(VERSION 3.18)
project(netq-native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Warnings / hardening (best-effort; some flags are toolchain-dependent)
if (CMAKE_CXX_COMPILER_ID MATCHES "Clang|GNU")
  add_compile_options(-Wall -Wextra -Wpedantic)
  add_compile_options(-fstack-protector-strong)
  add_compile_options(-fno-omit-frame-pointer)
  add_compile_options(-fvisibility=hidden)
endif()

# ── Core sources (compile once) ─────────────────────────────────
add_library(netq-obj OBJECT
  src/log_ema_estimator.cpp
  src/hysteresis.cpp
  src/quality_classifier.cpp
  src/netq_monitor.cpp
  src/netq_error.cpp
  src/device_traffic_sampler.cpp
)
target_include_directories(netq-obj PUBLIC include)

# ── Static library ──────────────────────────────────────────────
add_library(netq-core STATIC $<TARGET_OBJECTS:netq-obj>)
target_include_directories(netq-core PUBLIC include)
find_package(Threads REQUIRED)
target_link_libraries(netq-obj PUBLIC Threads::Threads)
target_link_libraries(netq-core PUBLIC Threads::Threads)

# ── Shared library (Android .so / iOS .dylib) ───────────────────
option(NETQ_BUILD_SHARED "Build the standalone shared library" ON)
if(NETQ_BUILD_SHARED)
  add_library(netq SHARED $<TARGET_OBJECTS:netq-obj>)
  target_include_directories(netq PUBLIC include)
  target_link_libraries(netq PRIVATE Threads::Threads)

# Ensure hidden visibility (works on multi-config generators too)
  set_target_properties(netq PROPERTIES
    C_VISIBILITY_PRESET hidden
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES
  )
endif()

option(NETQ_BUILD_JNI "Build host JNI library for JVM regression tests" OFF)
if(NETQ_BUILD_JNI)
  find_package(JNI REQUIRED)
  add_library(netq_jni SHARED ../netq/src/androidMain/cpp/netq_jni.cpp)
  target_include_directories(netq_jni PRIVATE ${JNI_INCLUDE_DIRS})
  target_link_libraries(netq_jni PRIVATE netq-core)
endif()

# ── Tests (desktop only) ────────────────────────────────────────
option(NETQ_BUILD_TESTS "Build C++ unit tests" OFF)
if(NETQ_BUILD_TESTS)
  enable_testing()
  add_executable(netq-tests
    tests/netq_tests.cpp
  )
  target_link_libraries(netq-tests PRIVATE netq-core)
  add_test(NAME netq-tests COMMAND netq-tests)
endif()
