# IOT 项目规范

> 基于通用 `AGENTS.md` 模板制定，结合 [`docs/protocol-design.md`](docs/protocol-design.md) 裁剪与预填；文中 `[TODO]` 项待项目技术栈、仓库与工程细节确定后补全。

## 通用规范

### 编码约定

- 所有注释用中文，变量 / 函数 / 类型名用英文。
- 优先使用纯函数，避免不必要的全局状态（协议核心严格遵循 Sans-I/O 纯状态机设计）。
- 复用已有错误类型、错误码及工具函数，不要重复造轮子（CRC16/CRC32、字节编解码、帧序列化等集中复用，禁止散落多份实现）。
- **统一日志规范：** 全项目日志输出统一使用项目封装的日志工具（具体封装见「项目专有规范」），禁止业务代码散落直调平台原生裸日志接口（如 `printf`、`console.log`、`print`、`android.util.Log` 等）；Sans-I/O 协议核心层不直接耦合平台日志 I/O，通过回调或编译期隔离输出。

### 工作风格

#### 动手前先想清楚

- 做非平凡的改动前，先说明你的假设。如果不确定，停下来问。
- 如果存在多种理解，把它们列出来 —— 不要默默选一个。
- 如果有更简单的方案，主动说出来。

#### 保持简单

- 只写解决问题所需的最少代码，不加任何未被要求的功能。
- 不为一次性使用引入抽象层。
- 不为不可能发生的场景写冗余错误处理。
- 如果你写了 200 行但 50 行就能搞定，重写它。

#### 手术式修改

- 只动与需求直接相关的文件，不顺手重构、不改格式、不改注释。
- 匹配项目现有风格，即使你觉得另一种写法更漂亮。
- 你的改动留下的死代码（import / 变量 / 函数）要清理干净；但不删除改动前就存在的死代码。
- 衡量标准：diff 里的每一行都能追溯到用户的需求。

#### 目标驱动

- 把模糊任务转化为可验证目标："修 bug" → "先用复现用例或二进制测试向量跑红，再修复使其变绿"。
- 多步骤任务先列出简要计划：

```text
1. [步骤] → 验证: [检查项]
2. [步骤] → 验证: [检查项]
3. [步骤] → 验证: [检查项]
```

### 通用安全边界

#### 禁止（NEVER）

- 不要主动重构用户没提到的文件。
- 不要删除任何文件，除非用户明确要求。
- 不要修改 `.env`、lockfile、CI 配置，除非明确批准。
- 不要在未确认前安装或引入新依赖。
- 新功能先写实现，不主动加无关重型测试，除非明确要求（协议编解码、状态机流转、分片/ARQ 边界场景可按需用轻量单测或跨端测试向量护航）。
- 简单修改完成后不用默认运行全量编译或测试验证，除非用户明确要求。
- 不要删除已有的注释。
- 不要在业务代码中绕过项目日志封装直接调用原生裸日志接口。
- 严禁打不带 `v` 前缀的 Git Tag（如 `1.0.0`、`2.7.0`），严禁一次发布同时打两个 Tag。

#### 必须（ALWAYS）

- 改动前先说明你打算改什么，确认后再动手。
- 提交前展示 diff。
- 用户说「提交一下」时默认提交后立即推送到跟踪的远端分支（如 `origin master` / `origin main`）；除非用户明确说明只提交不推送。
- 发布版本打 Git Tag 时，严格统一使用带 `v` 前缀的格式（如 `v1.0.0`），每次发布只打一个对应的 `v*` 标签，保持与 CI / Release 触发规则一致。
- 直连 GitHub 推送失败（连接重置 / 超时）时，改用本机代理 `127.0.0.1:10808`（SOCKS5）重试，例如 `git -c http.proxy=socks5h://127.0.0.1:10808 push origin master`；代理只对单次命令生效，不要修改全局或仓库 Git 配置。
- 推送后只汇报提交哈希与推送结果，不轮询 GitHub Actions、不频繁访问 GitHub，发布结果由用户自行确认。
- **文档留痕规范（`plans/`）：**
  - 改动涉及多文件协作、公共逻辑、数据模型、构建配置或架构调整时，要在 `plans/` 对应主题文档中留痕；提交代码时确认文档已同步。单文件的局部修改（改文案、调数值、修一处样式或注释）不必留痕。
  - `plans/` 按**主题**组织，不按任务新建文件：同主题改动一律追加到已有文档的「变更记录」，禁止再建一事一文的文档。只有出现新功能域时才新建 `<主题>.md`，并登记到 `plans/README.md` 的索引表与「新任务写到哪篇」对照表；不确定归哪篇时先问。
  - 每篇主题文档固定三段：`## 现状与关键决策`（长期有效，改代码时同步更新；被推翻的做法删除或标注「已废弃」并留教训）、`## 变更记录`（时间倒序，每条 `- **YYYY-MM-DD** \`commit\` 要点 —— 验证：xxx`）、`## 遗留与待办`（没有就写「无」）。
  - 大块参考资料与测试向量台账放 `plans/reference/`，正文只留链接。
  - 目录结构、文档索引与写作模板见 `plans/README.md`（当前项目尚未启用 `plans/`，仅含 `docs/`；启用时再按此模板补建）。
- 始终使用中文进行回复，包括计划、说明、注释等。
- 修改代码时保留已有注释。

### 验证

- 简单修改完成并 review 后直接汇报，不默认运行全量测试或编译。
- 涉及多文件协作、协议核心状态机、编解码格式、介质 Adapter 或构建配置的复杂修改，需要运行范围合适的测试或编译验证。
- 优先跑范围最小、反馈最快的相关测试。
- 如果跳过了某些测试（如真实串口/蓝牙/USB HID 硬件联调），必须如实说明原因。
- 没有实际验证通过就不报成功。

### 压缩时保留

长对话被自动压缩时，按优先级保留：

1. 架构与协议设计决策及其背后的理由（帧格式、Sans-I/O 边界、ARQ/TCP_LIGHT 策略，绝不压缩）
2. 修改过的文件及关键变更内容
3. 当前进展状态（做什么、做到哪了）
4. 还没完成的 TODO 和已知风险

---

## 项目专有规范

### 项目背景

- **项目名称：** IOT
- **一句话定位：** 面向串口（UART/RS485）、USB HID、经典蓝牙（RFCOMM/SPP）、TCP、UDP 五种传输介质的通用跨介质点对点通讯协议与跨端实现。
- **技术栈：** Phase 1 为 Java（OpenJDK 21，零外部运行时依赖，优先打通 UDP `FULL_ARQ` 与 TCP `TCP_LIGHT` 作为黄金参考实现）；Phase 2 为**纯 C99 核心（外层按需套薄 C++ 封装）**，先打通 Windows 与 Linux（WSL `Ubuntu-24.04`）版本并与 Java 跨端对测，Android 版本待 Windows/Linux 调通后再推进，后续扩展串口 / USB HID / 经典蓝牙 Adapter。
- **功能边界 / MVP 范围：**
  - 四层解耦协议：L1 帧同步适配层、L2 可靠传输层、L3 消息与通道层、L4 应用业务层（内置 8 B RPC/Push 消息头 + 单向单文件串行 Macro-Chunk 大文件断点续传）。
  - 纯点对点（1 对 1）、大 MTU 场景，当前阶段聚焦端到端防传输误码（CRC16/CRC32/SHA-256），帧头预留扩展位，暂不内置加密/认证。
- **设计文档目录：** `docs/`（当前架构与协议草案见 [`docs/protocol-design.md`](docs/protocol-design.md)）；`plans/`（如后续启用变更台账，按通用模板建 `plans/README.md`）。

### 工程基线

- **仓库目录结构：**
  - `docs/`：协议设计规范（`docs/protocol-design.md`）
  - `vectors/`：跨端二进制测试向量（`vectors/protocol-vectors.json`）
  - `java/`：Java 21 Gradle Wrapper 黄金参考实现（`com.signalprotocol.log / l1 / l2 / l3 / l4 / transport`）
  - `cpp/`：纯 C99 Sans-I/O 核心（`sp_frame.c` / `sp_engine.c` / `sp_endpoint.c`）、可选 C++17 RAII 封装（`sp_cpp.hpp`）及本地存储与 Socket 适配层（`sp_file_local.c` / `sp_net_socket.c`）
- **语言与工具链基线：**
  - **Phase 1（Java）：** OpenJDK 21 + Gradle Wrapper 9.8.2（`java/gradlew.bat`，运行时零外部依赖，测试仅用 `junit:4.13.2`）。
  - **Phase 2（Windows C99/C++）：** 统一使用 CLion 内置工具链（`E:\Program Files\Jetbrains\CLion`）：
    - GCC / MinGW：`E:\Program Files\Jetbrains\CLion\bin\mingw\bin\gcc.exe`（GCC 15.2.0）
    - CMake：`E:\Program Files\Jetbrains\CLion\bin\cmake\win\x64\bin\cmake.exe`（CMake 4.4.2）
    - Ninja：`E:\Program Files\Jetbrains\CLion\bin\ninja\win\x64\ninja.exe`（Ninja 1.13.2）
  - **Phase 2（Linux C99）：** 固定使用 WSL 2 **`Ubuntu-24.04`**（非默认发行版，命令必须显式指定 `wsl -d Ubuntu-24.04`）：`gcc` 13.3.0、`cmake` 3.28.3、`ninja` 1.11.1、`make` 4.3（注：当前 `Ubuntu-24.04` 未安装 `g++`，纯 C99 核心不受影响；若后续需在 Linux 编译可选 C++ 外层封装再安装 `g++`）。
  - **Phase 2（Android）：** 暂缓，待 Windows 与 Linux 版本调通后再接入。
- **版本控制：** 使用 `git`，默认远端分支 `origin main`（`https://github.com/CCtomorrow/SignalProtocol.git`）

| 操作 | 命令 |
|------|------|
| 状态 | `git status` |
| 差异 | `git diff` |
| 提交 | `git commit -m "..."` |
| 更新/拉取 | `git pull` |
| 添加文件 | `git add ...` |
| 回退 | `git restore ...` |

- **构建 & 运行：**

| 目标 | 命令 |
|------|------|
| 构建 | `cd java && .\gradlew.bat build` |
| 单元测试与向量生成 | `cd java && .\gradlew.bat test` |
| 离线全量重跑测试 | `cd java && .\gradlew.bat test --rerun-tasks --offline` |
| Java 清理 | `cd java && .\gradlew.bat clean` |
| C99 Windows 构建与测试 | `cd cpp && & "E:\Program Files\Jetbrains\CLion\bin\cmake\win\x64\bin\cmake.exe" -S . -B build-win -G Ninja -DCMAKE_MAKE_PROGRAM="E:\Program Files\Jetbrains\CLion\bin\ninja\win\x64\ninja.exe" -DCMAKE_C_COMPILER="E:\Program Files\Jetbrains\CLion\bin\mingw\bin\gcc.exe" -DCMAKE_CXX_COMPILER="E:\Program Files\Jetbrains\CLion\bin\mingw\bin\g++.exe" && & "E:\Program Files\Jetbrains\CLion\bin\cmake\win\x64\bin\cmake.exe" --build build-win && ctest --test-dir build-win --output-on-failure` |
| C99 Linux (WSL 24.04) 构建与测试 | `wsl -d Ubuntu-24.04 -- bash -c "cd /mnt/e/PragProjects/web/IOT/cpp && cmake -S . -B build-linux -G Ninja && cmake --build build-linux && ctest --test-dir build-linux --output-on-failure"` |

### 架构边界与协议约定

- **Sans-I/O 核心隔离（强制）：** 协议核心只操作内存字节缓冲区与单调时钟时间戳（`feed_bytes` / `send_message` / `tick` → `emit_bytes` / `on_message` / `on_event`），严禁在核心层直接调用系统 Socket、串口、USB HID 或蓝牙 API；五种介质均以外层薄 Transport Adapter 接入。
- **四层职责边界与禁止跨层依赖：**
  - **L1 帧同步适配层：** 16 字节固定小端帧头（`0xAA 0x55`、`Ver|Type`、`Flags`、固定 2 字节 `Session ID (uint16)`、`ChID`、`Rwnd`、`Seq(uint32)`、`Payload Len`、`Hdr CRC16`）与尾部 `Payload CRC32`（`Len == 0` 时省略）。字节流必须**先校验 `Hdr CRC16` 再按 `Payload Len` 收取负载**，严禁未验头先按超长 `Len` 阻塞收包；外层单包上限严格约束为 USB HID `1024 B`（发端已定稿为一帧占一个 1024 B Report 末尾补 `0x00`，收端统一走 L1 字节流解析器）、经典蓝牙 `≤ 990 B`、UDP `≤ 1200 B`。
  - **L2 可靠传输层：** 按 `ChID` 独立维护发送序号与滑动窗口；UART / USB HID / 经典蓝牙 / UDP 启用 `FULL_ARQ`（累积 ACK + 64-bit SACK + 零窗口探测 + 动态 RTO）；TCP 握手自动切换 `TCP_LIGHT` 模式（禁用 L2 单帧超时重传并强制设置 `TCP_NODELAY`），严禁在 TCP 上叠加短超时重传；幂等去重时重复帧绝不重复提交上层，但必须回执最新 ACK。
  - **L3 消息与通道层：** 严格按通道优先级抢占调度（`Ch0` 控制/心跳 > `Ch1` 普通 RPC/长数据 > `Ch2` 大文件流），复用 `FRAG_START` / `FRAG_END` 完成长消息分片重组并限制 `max_msg_size`；不可靠帧（QoS 0）限单帧不拆片，可靠多帧仅首帧前置 4 B 小端 `total_len (uint32)`（单帧 0 额外开销），严禁让大文件流阻塞 `Ch0` 控制指令。
  - **L4 应用业务层：** 内置 8 字节小端 RPC/Push 消息头（`MsgType | Status | CmdID | ReqID`），提供 `request()` / `push()` / `sendFile()`；数百 MB 大文件聚焦单向、单文件串行传输，采用 Macro-Chunk（`.part` + `.meta`）分块校验（`CHUNK_CHECK` CRC32）与整文件 SHA-256 终验，禁止在内存中拼装整文件。
- **统一日志实现：**
  - Java 端核心层（`l1`/`l2`/`l3`/`l4`）仅通过 `com.signalprotocol.log.ProtocolLogger` 回调输出日志；外层 `transport` 与测试代码统一使用 `com.signalprotocol.log.SpLogger`（基于 `java.util.logging.Logger`），禁止业务代码直调 `System.out.println` 等裸输出。
  - C99 端核心层（`sp_frame.c`/`sp_engine.c`/`sp_endpoint.c`）仅通过 `sp_logger_fn` 回调输出日志；外层平台适配与测试代码统一使用 `sp_log_write` / `sp_log_core_callback`（`sp_platform.h` / `sp_file_local.c`），禁止直调 `printf`。
- **字节序与编码约定：** 协议线格式统一采用**小端序（Little-Endian）**，帧头校验采用 `CRC-16/CCITT`，负载校验采用 `CRC-32 (IEEE 802.3)`；`Flags` 预留位（`bit 4..7`）必须填 `0`，跨端实现必须与 [`docs/protocol-design.md`](docs/protocol-design.md) 保持字节级 1:1 一致。

### 已确认的现状（不要主动改动）

- [`docs/protocol-design.md`](docs/protocol-design.md) 中已确定的第一阶段核心设计（点对点无地址字段、`uint32` 序号、按 `ChID` 独立序号、16B 帧头小端布局、`Session ID` 固定 2 B、L3 首帧 4 B `total_len`、L4 内置 8 B RPC 消息头、USB HID 一帧一包、单向单文件串行大文件传输、`FULL_ARQ` 与 `TCP_LIGHT` 自适应）不要擅自推翻重构，除非先与用户讨论定稿。
- `[TODO: 后续如有已评估风险并有意保持现状的配置，补充记录于此]`

### 项目专有安全边界与验证

- **协议兼容性与变更边界：** 任何涉及 L1 帧格式、L2 ACK/SACK 语义、L3 分片规则或 L4 RPC 头与文件握手消息的修改，必须同步更新 [`docs/protocol-design.md`](docs/protocol-design.md) 与跨端二进制测试向量；不得破坏 `Session ID` 隔离与 `Hdr CRC16` 断流重同步保证。
- **项目专有验证：**
  - 核心状态机 / 编解码变更：`cd java && .\gradlew.bat test`（覆盖粘包半包、误码重同步、乱序/丢包/重复帧、零窗口死锁探测、断点续传及 `vectors/protocol-vectors.json` 导出验证）
  - 介质 Adapter 变更：`cd java && .\gradlew.bat test --tests com.signalprotocol.transport.NetworkIntegrationTest`（实测本地 UDP `FULL_ARQ` 与 TCP `TCP_LIGHT`；未连接真实串口/蓝牙/USB HID 硬件设备时须如实说明）
