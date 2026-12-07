cmake_minimum_required(VERSION 3.22.1)

project(dextop_input LANGUAGES C CXX ASM)

option(DEXTOP_STRIP_LOGS "Write nothing to logcat (release builds)" OFF)
if(DEXTOP_STRIP_LOGS)
    add_compile_options("$<$<COMPILE_LANGUAGE:C,CXX>:SHELL:-include ${CMAKE_CURRENT_SOURCE_DIR}/dextop_no_log.h>")
endif()

add_library(
    dextop_input
    SHARED
    native_input.cpp
)

target_compile_features(dextop_input PRIVATE cxx_std_20)

target_link_libraries(
    dextop_input
    android
    log
)
