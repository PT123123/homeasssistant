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

# 纯标准库 + ffmpeg 子进程，不需要 OpenCV / ONNX / vcpkg
