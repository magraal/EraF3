cmake_minimum_required(VERSION 3.22.1)

project(graalera)

# Native JNI library loaded by com.winlator.graalera.MainActivity.
# Provides Java_com_winlator_graalera_MainActivity_initializeEmulator.
add_library(graalera SHARED main_activity_jni.cpp)

find_library(log-lib log)

target_link_libraries(graalera android ${log-lib})
