# SignalProtocol Java 工程导读（Review 指南）

> 本目录是 **SignalProtocol（IOT 通用跨介质点对点通讯协议）Phase 1 的 Java 21 黄金参考实现**，协议字节格式与状态机语义严格对齐 [docs/protocol-design.md](../docs/protocol-design.md)，后续将作为 C/C++ 跨端移植与二进制向量对测的基准。

---

## 一、工程定位与设计约束

- **运行时零外部依赖**：生产代码仅使用 OpenJDK 21 标准库；仅测试依赖本地缓存的 `junit:4.13.2`，免安装本机 Gradle，直接用 `.\gradlew.bat` 运行。
- **Sans-I/O 严格隔离（拉式发送）**：`l1` / `l2` / `l3` / `l4` 核心层为纯单线程状态机（无 `CompletableFuture`、`ConcurrentHashMap` 与直接磁盘 I/O），绝不在收包/消息回调里重入写 Socket；外层通过循环调用 `pollTransmit(txBuf, nowMs)` 拉取待发字节，可直接 1:1 移植到 C/C++。
- **统一日志封装**：核心层仅通过 [ProtocolLogger](src/main/java/com/signalprotocol/log/ProtocolLogger.java) 回调输出日志；外层 `transport` / `demo` / 测试统一使用 [SpLogger](src/main/java/com/signalprotocol/log/SpLogger.java)，无裸 `System.out.println`。
- **统一小端序（Little-Endian）**：所有多字节整数编解码集中于 [ByteCodec](src/main/java/com/signalprotocol/l1/ByteCodec.java)，校验集中于 [CrcUtils](src/main/java/com/signalprotocol/l1/CrcUtils.java)。

---

## 二、核心数据流与调用链

```text
业务调用: SignalTransportSession.request() / push() / sendFile()
    │  (外层承接 CompletableFuture、线程锁与 LocalFileStore)
    ▼  [L4] SignalEndpoint / FileTransferSender (8B RPC/File 头，通过 FileStore 流式读片)
    │
    ▼  [L3] MessageFragmenter (不可靠限单帧；可靠多帧仅首帧前置 4B total_len)
    │
    ▼  [L2] ProtocolEngine + ChannelArqState (64槽位环形窗口、按 Ch0 > Ch1 > Ch2 排队)
    │
    ▼  外层循环拉取 pollTransmit(txBuf, nowMs) ──▶ [L1] FrameCodec.encodeInto 原地写入 txBuf
    │
    ▼  UdpTransport (FULL_ARQ) / TcpTransport (TCP_LIGHT + TCP_NODELAY)

收包驱动: Socket readLoop ──▶ onInboundBytes() ──▶ FrameStreamParser (先验 Hdr CRC16，坏头右移 1B 重同步)
    │
    ▼  [L2] ChannelArqState (64槽位乱序环形缓冲 + SACK、去重回 ACK、Rwnd 流控)
    │
    ▼  [L3] MessageReassembler (按通道重组，尾帧核对 total_len)
    │
    ▼  [L4] SignalEndpoint (通过 EndpointListener 回调 RPC 响应 / PUSH / FileStore 写 .part+.meta)
    │
    ▼  处理完毕后外层统一循环 pollTransmit(txBuf, nowMs) 发送响应或 ACK（无重入回调）

定时驱动: 外部每 5ms 调用 tick(nowMs) + pollTransmit(txBuf, nowMs) ──▶ 超时重传、延迟 ACK、Rwnd=0 探测、心跳与 RPC 超时
```

---

## 三、推荐 Review 顺序与源码索引

建议按 **自底向上（L1 → L3 → L2 → L4 → Transport → Demo/Test）** 顺序阅读：

### 1. L1 帧同步适配层（`com.signalprotocol.l1`）
| 类 | 核心职责与 Review 重点 |
| :--- | :--- |
| [ProtocolConstants.java](src/main/java/com/signalprotocol/l1/ProtocolConstants.java) | 魔数 `0xAA 0x55`、版本号 `0x1`、Flags 掩码、通道号 `0/1/2` 与各介质 MTU 常量 |
| [ByteCodec.java](src/main/java/com/signalprotocol/l1/ByteCodec.java) | 小端 `u16/u32/u64` 读写及 32 位序号回绕安全比较（`seqLt / seqLe / seqGt / seqDiff`） |
| [CrcUtils.java](src/main/java/com/signalprotocol/l1/CrcUtils.java) | `CRC-16/CCITT-FALSE`（查表，`"123456789" -> 0x29B1`）与 `CRC-32/IEEE 802.3` |
| [Frame.java](src/main/java/com/signalprotocol/l1/Frame.java) / [FrameType.java](src/main/java/com/signalprotocol/l1/FrameType.java) | 不可变帧对象与 `DATA(1)..FIN_ACK(9)` 枚举 |
| [FrameCodec.java](src/main/java/com/signalprotocol/l1/FrameCodec.java) | 提供 `encodeInto(...)` 原地写入复用 `txBuf`，`Len == 0` 输出 16B 紧凑帧，`Len > 0` 输出 `16 + Len + 4` 字节 |
| [FrameStreamParser.java](src/main/java/com/signalprotocol/l1/FrameStreamParser.java) | **重点**：先校验 `Hdr CRC16` + 合法字段 + 负载上限，再按 `Payload Len` 收取，防错长卡死 |

### 2. L3 消息分片与重组（`com.signalprotocol.l3`）
| 类 | 核心职责与 Review 重点 |
| :--- | :--- |
| [MessageFragmenter.java](src/main/java/com/signalprotocol/l3/MessageFragmenter.java) | QoS 0 禁拆片；单帧可靠消息 0 开销；多帧可靠消息仅首帧前置 4B `total_len` |
| [MessageReassembler.java](src/main/java/com/signalprotocol/l3/MessageReassembler.java) | 按通道重组，首帧检查 `maxMsgSize` 预分配缓冲，尾帧核对 `receivedBytes == total_len` |

### 3. L2 可靠传输与流控（`com.signalprotocol.l2`）
| 类 | 核心职责与 Review 重点 |
| :--- | :--- |
| [LinkProfile.java](src/main/java/com/signalprotocol/l2/LinkProfile.java) | `udp()` / `tcp()` / `bluetooth()` / `usbHid()` / `serial()` 参数预设与 RTO Profile |
| [HandshakePayload.java](src/main/java/com/signalprotocol/l2/HandshakePayload.java) / [AckPayload.java](src/main/java/com/signalprotocol/l2/AckPayload.java) | 12B `SYN/SYN_ACK` 能力协商载荷；`0 / 8 / 12 B` 紧凑 `ACK + 64-bit SACK` 载荷 |
| [RttEstimator.java](src/main/java/com/signalprotocol/l2/RttEstimator.java) | Jacobson/Karels 平滑 RTT 与上下限钳位 |
| [ChannelArqState.java](src/main/java/com/signalprotocol/l2/ChannelArqState.java) | **核心状态机**：`SendSlot[64]`/`RecvSlot[64]` 定长环形数组（零哈希/零装箱）、窗口跨度限制（`nextSeq - sndUna`）、SACK 单趟倒序快速重传、`Rwnd=0` 队首探测防死锁、`pollNextOutboundInto` 原地成帧 |
| [ProtocolEngine.java](src/main/java/com/signalprotocol/l2/ProtocolEngine.java) | **核心调度器**：`Session ID` 隔离与 `RST`、握手状态流转、拉式 `pollTransmit(outBuf, nowMs)`（控制帧 `> ACK > Ch0 > Ch1 > Ch2`）、心跳与零窗口探测 |

### 4. L4 应用业务层（`com.signalprotocol.l4`）
| 类 | 核心职责与 Review 重点 |
| :--- | :--- |
| [L4Codec.java](src/main/java/com/signalprotocol/l4/L4Codec.java) / [L4Message.java](src/main/java/com/signalprotocol/l4/L4Message.java) | 8B 小端应用消息头（`MsgType | Status | CmdID | ReqID`） |
| [FileStore.java](src/main/java/com/signalprotocol/l4/FileStore.java) / [LocalFileStore.java](src/main/java/com/signalprotocol/l4/LocalFileStore.java) | 存储抽象接口与本地 `.part` + `.meta` 文件系统实现（与状态机彻底解耦，便于 C/C++ 替换成 Flash/自定义存储） |
| [FileTransferPayloads.java](src/main/java/com/signalprotocol/l4/FileTransferPayloads.java) | `FILE_OFFER / RESUME / DATA / CHUNK_CHECK / CHUNK_ACK / FINISH / DONE` 编解码与流式 SHA-256 |
| [FileTransferSender.java](src/main/java/com/signalprotocol/l4/FileTransferSender.java) | 单向纯状态机（64-bit 在途宏块位图 + 2 块流水线）、收到 `CHUNK_ACK(RETRY)` 回退重传单块 |
| [FileTransferReceiver.java](src/main/java/com/signalprotocol/l4/FileTransferReceiver.java) | 接收纯状态机：通过 `FileStore` 落盘、宏块 CRC32 校验与整文件 SHA-256 终验 |
| [SignalEndpoint.java](src/main/java/com/signalprotocol/l4/SignalEndpoint.java) | 纯单线程 Sans-I/O 应用端点：`sendRequest()`、`push()`、`registerHandler()`、`sendFile()`、`pollTransmit()` 与 `EndpointListener` |

### 5. 外层传输适配与联调 Demo（`transport` & `demo`）
| 类 | 核心职责与 Review 重点 |
| :--- | :--- |
| [SignalTransportSession.java](src/main/java/com/signalprotocol/transport/SignalTransportSession.java) | 外层异步外壳：承接 `engineLock`、复用 `txBuf` 循环拉取 `pollTransmit`、`CompletableFuture`、`LocalFileStore` 与 `5ms` `tick()` 调度 |
| [UdpTransport.java](src/main/java/com/signalprotocol/transport/UdpTransport.java) | UDP 适配器（`FULL_ARQ`，支持服务端多轮接入与 `<= 1200B` 校验） |
| [TcpTransport.java](src/main/java/com/signalprotocol/transport/TcpTransport.java) | TCP 适配器（`TCP_LIGHT`，强制 `setTcpNoDelay(true)`，服务端断开后循环 `accept()`） |
| [FaultyUdpProxy.java](src/main/java/com/signalprotocol/demo/FaultyUdpProxy.java) / [FaultyTcpProxy.java](src/main/java/com/signalprotocol/demo/FaultyTcpProxy.java) | 真实本地端口故障注入代理（丢包、定向丢 ACK、乱序、1bit 翻转、伪魔数垃圾、HID 1024B 补零、TCP 5~29B 半包拆分） |
| [DemoServerMain.java](src/main/java/com/signalprotocol/demo/DemoServerMain.java) / [DemoClientMain.java](src/main/java/com/signalprotocol/demo/DemoClientMain.java) | 独立先开服务端、再开客户端运行的 7 大实战场景联调入口 |

---

## 四、Review 重点不变量检查清单

在看代码时，可以重点核对下面 6 个最容易出边界 Bug 的地方：

1. **字节流防错长卡死**：[FrameStreamParser.java](src/main/java/com/signalprotocol/l1/FrameStreamParser.java) 在匹配 `0xAA 0x55` 后是否一定先校验 `Hdr CRC16` 和 `payloadLen <= maxFramePayload`，失败是否只丢弃 1 字节向右滑窗。
2. **SACK 后的滑动窗口上限**：[ChannelArqState.java](src/main/java/com/signalprotocol/l2/ChannelArqState.java) 发送新帧必须受 `ByteCodec.seqDiff(nextSeq, sndUna) < windowLimit` 约束，不能只看 `inFlight.size()`（否则高序号被 SACK 移除后会推高 `nextSeq` 导致收端超窗丢帧）。
3. **空洞占满缓冲时的零窗口防死锁**：当 `peerRwnd == 0` 时，新数据暂停发送，但 [ChannelArqState.java](src/main/java/com/signalprotocol/l2/ChannelArqState.java) 仍需对队首最早未确认帧（`sndUna`）按 RTO 进行探测重传，同时 [ProtocolEngine.java](src/main/java/com/signalprotocol/l2/ProtocolEngine.java) 定期发 `PING` 拉取 `Rwnd`。
4. **ACK 丢失时的业务幂等性**：`seq < rcvNxt` 的重复帧绝不能二次交付给 L3/L4，但必须立即回执最新 `ACK + SACK`。
5. **TCP 不叠加短超时重传**：[ProtocolEngine.java](src/main/java/com/signalprotocol/l2/ProtocolEngine.java) 协商为 `TCP_LIGHT` 后不缓存 `inFlight`、不发 L2 `ACK`、不触发 L2 超时重传，且 [TcpTransport.java](src/main/java/com/signalprotocol/transport/TcpTransport.java) 开启 `TCP_NODELAY`。
6. **大文件 Windows 句柄与断点一致性**：[LocalFileStore.java](src/main/java/com/signalprotocol/l4/LocalFileStore.java) 在 `FILE_FINISH` 计算整文件 SHA-256 与 `Files.move` 之前，必须先关闭 `.part` 的 `RandomAccessFile` 句柄，且只有宏块 CRC32 校验通过并 `force(false)` 后才调用 `commitChunk()` 推进 `.meta` 进度。

---

## 五、运行测试与双进程联调

### 1. 运行全量单元测试与集成测试（14 项）

```powershell
cd e:\PragProjects\web\IOT\java
.\gradlew.bat test --rerun-tasks --offline
```

包含 5 个测试套件：
- [L1FrameTest.java](src/test/java/com/signalprotocol/l1/L1FrameTest.java)（CRC、紧凑帧、逐字节半包、坏 `Len=60000` 重同步）
- [ArqAndChannelTest.java](src/test/java/com/signalprotocol/l2l3/ArqAndChannelTest.java)（内存故障回环：15% 丢包乱序、ACK 丢失去重、零窗口、通道抢占、`Session ID` 隔离、`TCP_LIGHT`）
- [RpcAndFileTransferTest.java](src/test/java/com/signalprotocol/l4/RpcAndFileTransferTest.java)（并发乱序 RPC、超时、宏块损坏重传、跨会话断点续传）
- [NetworkIntegrationTest.java](src/test/java/com/signalprotocol/transport/NetworkIntegrationTest.java)（本机真实 UDP/TCP RPC + 1MB 文件传输）
- [ClientServerScenarioTest.java](src/test/java/com/signalprotocol/demo/ClientServerScenarioTest.java)（全套 7 大故障链路客户端/服务端端到端场景）
- [TestVectorExportTest.java](src/test/java/com/signalprotocol/vectors/TestVectorExportTest.java)（校验并生成跨端向量 [protocol-vectors.json](../vectors/protocol-vectors.json)）

### 2. 双进程实操（先开服务端，再开客户端）

- **在 IDEA 中**：先运行 [DemoServerMain.java](src/main/java/com/signalprotocol/demo/DemoServerMain.java)，再运行 [DemoClientMain.java](src/main/java/com/signalprotocol/demo/DemoClientMain.java)。
- **在终端中**：
  - 终端 1：`cd java && .\gradlew.bat runServer`
  - 终端 2：`cd java && .\gradlew.bat runClient`

服务端默认同时监听 7 个本地端口以覆盖不同链路模拟：
- `19001`：UDP 直连基准（`FULL_ARQ`）
- `19002`：TCP 直连基准（`TCP_LIGHT`）
- `19101`：UDP 15% 丢包 + 25% 乱序代理
- `19102`：UDP 40% 定向丢 ACK 代理
- `19103`：模拟串口/蓝牙误码 + 伪 `0xAA 0x55` 垃圾前导代理
- `19104`：模拟 USB HID `1024 B` 补零 + 8% 丢包代理
- `19105`：TCP `5~29 B` 极端半包粘包代理
