cmake_minimum_required(VERSION 3.22)
project(tekit_cmdsrv C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_executable(tekit-cmdsrv
    main.c
    proto.c
    cmdsrv.c
    priv.c
    mdm.c
    third_party/sqlite3.c
)

target_include_directories(tekit-cmdsrv PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_definitions(tekit-cmdsrv PRIVATE
    SQLITE_THREADSAFE=0
    SQLITE_OMIT_LOAD_EXTENSION=1
    SQLITE_OS_UNIX=1
    SQLITE_DEFAULT_MEMSTATUS=0
)
target_compile_options(tekit-cmdsrv PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter)
target_link_options(tekit-cmdsrv PRIVATE -static -s)
target_link_libraries(tekit-cmdsrv PRIVATE m)

# ABI-tagged copy for APK asset packaging. The file is the same static executable,
# not a shared library; keeping it out of jniLibs avoids AGP stripping it.
add_custom_command(TARGET tekit-cmdsrv POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E make_directory
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/native/${CMAKE_ANDROID_ARCH_ABI}"
    COMMAND ${CMAKE_COMMAND} -E copy
        "$<TARGET_FILE:tekit-cmdsrv>"
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/native/${CMAKE_ANDROID_ARCH_ABI}/tekit-cmdsrv"
)
