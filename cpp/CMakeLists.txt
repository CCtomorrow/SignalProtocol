cmake_minimum_required(VERSION 3.16)
project(SignalProtocol C)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)

# 纯 Sans-I/O 协议核心库（L1 + L2 + L3 + L4，零平台 I/O 依赖）
add_library(sp_core STATIC
    src/sp_frame.c
    src/sp_engine.c
    src/sp_endpoint.c
)
target_include_directories(sp_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
if(NOT MSVC)
    target_compile_options(sp_core PRIVATE -Wall -Wextra)
endif()

# 跨平台文件存储与 UDP/TCP Socket 适配库
add_library(sp_platform STATIC
    src/sp_file_local.c
    src/sp_net_socket.c
)
target_include_directories(sp_platform PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
target_link_libraries(sp_platform PUBLIC sp_core)
if(WIN32)
    target_link_libraries(sp_platform PUBLIC ws2_32)
endif()
if(NOT MSVC)
    target_compile_options(sp_platform PRIVATE -Wall -Wextra)
endif()

enable_testing()

get_filename_component(SP_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)

add_executable(test_core tests/test_core.c)
target_link_libraries(test_core PRIVATE sp_platform sp_core)
target_compile_definitions(test_core PRIVATE SP_REPO_ROOT="${SP_REPO_ROOT}")
add_test(NAME test_core COMMAND test_core)

add_executable(test_net_interop tests/test_net_interop.c)
target_link_libraries(test_net_interop PRIVATE sp_platform sp_core)
add_test(NAME test_net_interop COMMAND test_net_interop)

# 自动探测 C++ 编译器；存在时额外编译 C++17 薄封装测试，缺失时（如纯 C99 环境）跳过不报错
include(CheckLanguage)
check_language(CXX)
if(CMAKE_CXX_COMPILER)
    enable_language(CXX)
    set(CMAKE_CXX_STANDARD 17)
    set(CMAKE_CXX_STANDARD_REQUIRED ON)
    add_executable(test_cpp_wrapper tests/test_cpp_wrapper.cpp)
    target_link_libraries(test_cpp_wrapper PRIVATE sp_platform sp_core)
    if(MINGW)
        # 静态链接 libgcc 与 libstdc++，避免脱离 CLion PATH 运行报缺少运行库 DLL
        target_link_options(test_cpp_wrapper PRIVATE -static-libgcc -static-libstdc++)
    endif()
    add_test(NAME test_cpp_wrapper COMMAND test_cpp_wrapper)
endif()
