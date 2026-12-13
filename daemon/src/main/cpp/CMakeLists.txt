cmake_minimum_required(VERSION 3.22.1)

project(tekit_snapshot CXX)

add_library(tekit_snapshot SHARED tekit_snapshot.cpp)
target_compile_features(tekit_snapshot PRIVATE cxx_std_17)
target_link_libraries(tekit_snapshot android nativewindow log EGL GLESv2)
