cmake_minimum_required(VERSION 3.16)
project(xiaomicamera_cpp LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_executable(xiaomicamera-cpp
    src/main.cpp
    src/util.cpp
    src/framesource.cpp
    src/analyzer.cpp
    src/store.cpp
    src/scene.cpp
    src/agentio.cpp
    src/ha_upload.cpp
    src/ha_rest.cpp
    src/ha_discover.cpp
    src/webserver.cpp
    src/console.cpp
    src/dashboard.cpp
)
target_include_directories(xiaomicamera-cpp PRIVATE src)

if(MSVC)
    target_compile_options(xiaomicamera-cpp PRIVATE /utf-8 /W3 /O2 /EHsc)
else()
    target_compile_options(xiaomicamera-cpp PRIVATE
        -Wall -Wextra -O2 -finput-charset=UTF-8 -fexec-charset=UTF-8)
endif()

if(WIN32)
    # WinHTTP / Winsock 都是 Windows 系统库，编译期链接即可，运行时不需任何第三方 DLL
    target_link_libraries(xiaomicamera-cpp PRIVATE winhttp ws2_32)
endif()

if(WIN32 AND NOT MSVC)
    # 静态链接 C++ 运行时：exe 不再依赖 libstdc++-6 / libgcc / libwinpthread DLL。
    # 否则 PATH 上任何一台机器装了旧版 GCC 运行时（如 Git 自带的 mingw64 DLL），
    # 加载时会 STATUS_ENTRYPOINT_NOT_FOUND 秒退（exit 127、无任何输出）。
    # 静态链接后 exe 单文件即可在任意 Windows 上双击运行。
    target_link_options(xiaomicamera-cpp PRIVATE -static -static-libgcc -static-libstdc++)
endif()

# 纯标准库 + ffmpeg 子进程，不需要 OpenCV / ONNX / vcpkg
