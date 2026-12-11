# SignalProtocol C99 / C++ 实现

本目录是 `docs/protocol-design.md` 的 **Phase 2 跨平台 C99 核心与可选 C++17 封装**，线格式、校验算法、状态机流转及 L4 消息语义与 `java/` 黄金参考实现保持字节级 1:1 一致。

## 目录结构

```text
cpp/
├── CMakeLists.txt
├── README.md
├── include/sp/
│   ├── sp_types.h        # 基础类型、错误码、常量、日志级别与跨层结构
│   ├── sp_frame.h        # L1 16B 帧头编解码、CRC-16/CCITT、CRC-32 IEEE 802.3
│   ├── sp_engine.h       # L2/L3 Sans-I/O 状态机（FULL_ARQ / TCP_LIGHT / 分片 / SHA-256）
│   ├── sp_endpoint.h     # L4 RPC / Push / 大文件 Macro-Chunk 发送与接收端点
│   ├── sp_platform.h     # 统一日志封装、跨平台时钟/本地 FileStore 与 UDP/TCP Socket 适配
│   └── sp_cpp.hpp        # 可选 header-only C++17 RAII 封装（按需启用）
├── src/
│   ├── sp_frame.c        # L1 纯 C99 实现（零 OS 依赖）
│   ├── sp_engine.c       # L2 + L3 纯 C99 实现（零 OS 依赖）
│   ├── sp_endpoint.c     # L4 纯 C99 实现（通过文件回调接口与存储解耦）
│   ├── sp_file_local.c   # 统一日志 + 本地 .part/.meta 文件存储
│   └── sp_net_socket.c   # Windows Winsock2 / Linux POSIX 非阻塞 UDP & TCP 适配器
└── tests/
    ├── test_core.c       # L1-L4 单元测试 + vectors/protocol-vectors.json 二进制一致性校验
    ├── test_net_interop.c # 本机 UDP/TCP 回环与丢包乱序验证 + Java DemoServerMain 跨端联调入口
    └── test_cpp_wrapper.cpp # 可选 C++17 RAII 封装验证
```

## 与 Java 参考实现对照

| 协议层 | Java (`java/src/main/java/com/signalprotocol`) | C99 (`cpp/src` + `cpp/include/sp`) |
|---|---|---|
| 日志与常量 | `log/*`, `l1/FrameCodec`, `l1/Crc16Ccitt`, `l1/Crc32Ieee` | `sp_types.h`, `sp_frame.c` |
| L1 流式解析与打包 | `l1/L1Decoder`, `l1/L1Encoder` | `sp_frame_decoder_*`, `sp_frame_encode` |
| L2 ARQ / SACK / 流控 | `l2/ArqConnection`, `l2/AckControlCodec` | `sp_engine.c` |
| L3 通道调度与分片 | `l3/ChannelScheduler`, `l3/FragmentReassembler` | `sp_engine.c` |
| L4 RPC 与大文件 | `l4/RpcCodec`, `l4/FileTransferCodec`, `l4/FileSender`, `l4/FileReceiver`, `l4/Endpoint` | `sp_endpoint.c` |
| 本地存储与网络适配 | `l4/LocalFileStore`, `transport/*` | `sp_file_local.c`, `sp_net_socket.c` |

## 构建与测试

### Windows（CLion 内置工具链）

```powershell
cd e:\PragProjects\web\IOT\cpp
& "E:\Program Files\Jetbrains\CLion\bin\cmake\win\x64\bin\cmake.exe" -S . -B build-win -G Ninja `
  -DCMAKE_MAKE_PROGRAM="E:\Program Files\Jetbrains\CLion\bin\ninja\win\x64\ninja.exe" `
  -DCMAKE_C_COMPILER="E:\Program Files\Jetbrains\CLion\bin\mingw\bin\gcc.exe" `
  -DCMAKE_CXX_COMPILER="E:\Program Files\Jetbrains\CLion\bin\mingw\bin\g++.exe"
& "E:\Program Files\Jetbrains\CLion\bin\cmake\win\x64\bin\cmake.exe" --build build-win
ctest --test-dir build-win --output-on-failure
```

### Linux（WSL 2 `Ubuntu-24.04`）

```powershell
wsl -d Ubuntu-24.04 -- bash -c "cd /mnt/e/PragProjects/web/IOT/cpp && cmake -S . -B build-linux -G Ninja && cmake --build build-linux && ctest --test-dir build-linux --output-on-failure"
```

> 说明：若当前环境中未安装 `g++`，CMake 会自动仅编译纯 C99 目标（`sp_core`、`sp_platform`、`test_core`、`test_net_interop`），自动跳过 `test_cpp_wrapper`。

## Java <-> C99 跨端联调

1. 在一个终端启动 Java 服务端：

```powershell
cd e:\PragProjects\web\IOT\java
.\gradlew.bat classes
java "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -cp "build\classes\java\main" com.signalprotocol.demo.DemoServerMain
```

2. 在另一个终端运行 C99 跨端联调客户端（覆盖 UDP 直连、15% 丢包 + 25% 乱序代理、TCP `TCP_LIGHT` 三条链路及 256 KB 文件 SHA-256 校验）：

```powershell
e:\PragProjects\web\IOT\cpp\build-win\test_net_interop.exe --java-interop 19001 19101 19002
```
