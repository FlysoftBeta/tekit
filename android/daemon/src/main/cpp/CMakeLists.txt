cmake_minimum_required(VERSION 3.22)
project(tekrootd C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_executable(tekrootd
    main.c
    proto.c
    rootd.c
    filed.c
)

target_include_directories(tekrootd PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(tekrootd PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter)
target_link_options(tekrootd PRIVATE -static -s)

# ABI-tagged copy for APK asset packaging. The file is the same static executable,
# not a shared library; keeping it out of jniLibs avoids AGP stripping it.
add_custom_command(TARGET tekrootd POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E make_directory
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/native/${CMAKE_ANDROID_ARCH_ABI}"
    COMMAND ${CMAKE_COMMAND} -E copy
        "$<TARGET_FILE:tekrootd>"
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/native/${CMAKE_ANDROID_ARCH_ABI}/tekrootd"
)
