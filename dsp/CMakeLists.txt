cmake_minimum_required(VERSION 3.18)
project(openoscdsp LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

option(OPENOSC_DSP_JNI "Build the JNI library used by the app" ON)
option(OPENOSC_DSP_TESTS "Build the host unit tests" OFF)

add_library(openoscdsp_core STATIC
    src/fft.cpp
    src/interp.cpp
    src/measure.cpp
    src/decode.cpp)
target_include_directories(openoscdsp_core PUBLIC include)
set_target_properties(openoscdsp_core PROPERTIES POSITION_INDEPENDENT_CODE ON)
if(CMAKE_CXX_COMPILER_ID MATCHES "Clang|GNU")
    target_compile_options(openoscdsp_core PRIVATE -Wall -Wextra -O3)
endif()

if(OPENOSC_DSP_JNI)
    add_library(openoscdsp SHARED src/jni.cpp)
    target_link_libraries(openoscdsp PRIVATE openoscdsp_core)
    if(ANDROID)
        # 16 KB page alignment (Android 15+ devices).
        target_link_options(openoscdsp PRIVATE "-Wl,-z,max-page-size=16384")
    else()
        find_package(JNI REQUIRED)
        target_include_directories(openoscdsp PRIVATE ${JNI_INCLUDE_DIRS})
    endif()
endif()

if(OPENOSC_DSP_TESTS)
    enable_testing()
    add_executable(dsp_tests tests/dsp_tests.cpp)
    target_link_libraries(dsp_tests PRIVATE openoscdsp_core)
    add_test(NAME dsp_tests COMMAND dsp_tests)
endif()
