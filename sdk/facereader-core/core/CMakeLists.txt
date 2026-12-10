# FaceReader core (stage R, ADR-0022). Red zone: ML lead and security lead.
#   cmake -S sdk/facereader-core/core -B build/facereader -G Ninja && cmake --build build/facereader
#   ctest --test-dir build/facereader --output-on-failure
# Android builds it through the NDK (externalNativeBuild); iOS through SwiftPM (Package.swift).
cmake_minimum_required(VERSION 3.22)
project(facereader VERSION 0.1.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(FR_TESTS "Build the core tests" ON)
option(FR_SANITIZE "Build with address and undefined-behaviour sanitizers" OFF)
option(FR_JNI "Build the JNI library for the Kotlin binding" OFF)

if(FR_SANITIZE)
  add_compile_options(-fsanitize=address,undefined -fno-omit-frame-pointer -fno-sanitize-recover=all)
  add_link_options(-fsanitize=address,undefined)
endif()

set(FR_WARNINGS -Wall -Wextra -Wpedantic -Wshadow -Wfloat-conversion -Werror)

add_library(facereader STATIC
  src/image.cpp src/align.cpp src/quality.cpp src/rppg.cpp src/liveness.cpp src/matcher.cpp src/pipeline.cpp)
target_include_directories(facereader PUBLIC include PRIVATE src)
target_compile_options(facereader PRIVATE ${FR_WARNINGS})

if(FR_JNI)
  add_library(facereader_jni SHARED ../bindings/kotlin/src/main/cpp/facereader_jni.cpp)
  if(NOT ANDROID)  # the NDK's sysroot already has jni.h
    find_package(JNI REQUIRED COMPONENTS JVM)
    target_include_directories(facereader_jni PRIVATE ${JNI_INCLUDE_DIRS})
  endif()
  target_link_libraries(facereader_jni PRIVATE facereader)
  target_compile_options(facereader_jni PRIVATE ${FR_WARNINGS})
endif()

if(FR_TESTS)
  enable_testing()
  add_executable(facereader_tests
    tests/main.cpp tests/scene.cpp tests/test_image_align.cpp tests/test_rppg.cpp
    tests/test_liveness_matcher.cpp tests/test_pipeline.cpp)
  target_include_directories(facereader_tests PRIVATE src tests)
  target_link_libraries(facereader_tests PRIVATE facereader)
  target_compile_options(facereader_tests PRIVATE -Wall -Wextra -Werror)
  add_test(NAME facereader_tests COMMAND facereader_tests)
endif()
