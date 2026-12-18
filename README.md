# Shizuku Console

> 基于 Shizuku 的 Android shell 控制台、常驻桥接服务与本地自动化 CLI。  
> Android shell console, persistent Shizuku bridge, and a local automation CLI.

[![GitHub release](https://img.shields.io/github/v/release/chenrex008-tech/shizuku-console)](https://github.com/chenrex008-tech/shizuku-console/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

## 项目介绍

Shizuku Console 通过 Shizuku 的 UserService，在 shell / root 身份下执行 Android 命令。它包含三部分：

- **Android App**：手动命令控制台 + 前台生命周期管理
- **Shizuku Bridge**：运行在 Shizuku UserService 进程中的 loopback TCP 服务，支持命令执行与二进制上传
- **CLI 客户端**：`tools/shizuku`，让脚本或自动化环境直接调用桥接服务

桥接服务只监听 `127.0.0.1`，请求带随机 token 校验。它本身**不调用 `su`**，也不依赖 Magisk / KernelSU / APatch；在未 root 设备上以 `uid=2000(shell)` 运行，在 Shizuku 以 root 启动时以 `uid=0` 运行。

## 下载 Release

最新 Release：**v1.3**（2026-12-18）

- Release 页面：https://github.com/chenrex008-tech/shizuku-console/releases/tag/v1.3
- APK 下载：https://github.com/chenrex008-tech/shizuku-console/releases/download/v1.3/ShizukuConsole-v1.3-debug.apk
- SHA-256：`128c6df5c97638282b68fa5afe8252a8c103de5a849709a6a77ffb41c94e5709`
- 该 APK 为 debug 签名，正式分发请使用自己的 release keystore 重新构建

## 与 dsh-go 的关系（全自动临时 Root）

这个项目不是通用的远程控制工具，而是给 **dsh-go 手机端 Agent** 提供“全自动临时 root”的执行通道。

dsh-go 在 Android 手机上运行一个 proot Ubuntu 环境，Agent 的 bash 工具、`tools/shizuku` CLI 和 Shizuku Console 都在同一台手机上，共享 `/sdcard` 和 loopback 网络。链路是：

```text
dsh-go 聊天框
   │ 用户告诉 Agent 机型 / 内核 / 版本
   ▼
dsh-go Agent bash（proot Ubuntu）
   │ /usr/local/bin/shizuku
   ▼
/sdcard/Download/DSH-Go/shizuku-bridge.json  ── port + token
   │ 127.0.0.1:23457 TCP + JSON
   ▼
BridgeServer（Shizuku UserService，uid=2000/0）
   │ /system/bin/sh -c 或上传的 native payload
   ▼
Android shell / exploit / root helper
```

### 设计目标

- 用户只在 dsh-go 聊天框里提供机型、内核、Android 版本、build fingerprint、SPL 等信息
- Agent 负责判断匹配的漏洞利用链，生成并上传载荷，启动、轮询、验证 `uid=0`
- 用户不需要自己敲 shell，也不需要每条命令去点手机界面
- 桥接由 Shizuku UserService 托管（`daemon(true)`），dsh-go 退到后台后仍可被 Agent 调用
- dsh-go 的 Agent 通过 bash 调 `shizuku` CLI，即可完成“识别设备 → 上传载荷 → 运行 exploit → 验证 root → 执行 root 命令”的闭环

### 一次配置，之后自动

1. 安装 Shizuku 和 Shizuku Console APK
2. 在 Shizuku Console 里授权 Shizuku 并点「启动桥接」
3. 把 `tools/shizuku` 放到 dsh-go 的 Ubuntu 环境中（例如 `/usr/local/bin/shizuku`）
4. 在 dsh-go 聊天框里说明要提权的设备信息；Agent 后续只需要调用：

```sh
shizuku ping --json
shizuku exec --json 'id; uname -a; getprop ro.build.fingerprint'
shizuku upload ./exploit /data/local/tmp/exploit 0755
shizuku exec 'nohup /data/local/tmp/exploit ... > /data/local/tmp/exploit.log 2>&1 < /dev/null &'
shizuku exec 'tail -20 /data/local/tmp/exploit.log'
shizuku exec 'su -c "id"'
```

### 多命中漏洞的处理

对于 CVE-2026-64560 这类需要多次命中的竞态漏洞，Agent 不会用外部 `shizuku exec` 一次一次地撞；正确方式是：

1. 上传一次 exploit 二进制并校验哈希
2. 让 exploit 自己在 native 层循环执行 trigger / retry / reclaim
3. 用 `shizuku exec` 后台启动 worker，并定期轮询日志、状态文件或 root helper socket
4. 成功后用 `su -c id` 或 root helper 返回的 `uid=0` 验证
5. 临时 root 只在当前 boot 有效，重启后重新走流程

### 与 dsh-go 内置手机工具的区别

dsh-go 自带的 `mcp__phone__android_shell` 走原生确认，每条命令需要用户在手机界面点一次，适合手动辅助操作。本项目提供的 loopback bridge 是给 Agent 的 bash 环境用的无逐条确认通道（随机 token 认证、仅本机监听），适合“全自动提权脚本/漏洞利用”这种需要连续多步和多轮轮询的场景。

本仓库不包含设备特定的 exploit 文件；漏洞载荷由 dsh-go Agent 按目标设备信息选择和生成/上传。

## 特性

- 通过 AIDL UserService 执行命令，不使用已弃用的 `Shizuku#newProcess`
- 桥接监听器托管在 Shizuku UserService 进程内（`daemon(true)`），App 进程切后台被冻结或结束后仍可响应
- 支持结构化 `exec`：返回 `uid`、退出码、超时、输出截断状态
- 支持 `upload`：分块上传二进制到 `/data/local/tmp/` 或 `/sdcard/`，自动设置权限
- 自动申请 Doze 白名单、后台运行许可和 active standby，降低 HyperOS / MIUI 后台冻结概率
- 随机 token 认证、仅 loopback 监听、上传路径白名单
- 不内置任何设备漏洞或 exploit；设备相关载荷由使用者按需单独提供

## 架构

```text
┌─────────────────────────────────────┐
│ CLI / automation (tools/shizuku)    │
└──────────────────┬──────────────────┘
                   │ 127.0.0.1 TCP + JSON + token
┌──────────────────▼──────────────────┐
│ BridgeServer                        │
│ Shizuku UserService process         │
│ uid=2000(shell) or uid=0(root)      │
└──────────────────┬──────────────────┘
                   │ /system/bin/sh -c
              shell commands / payloads
```

App 内的 `BridgeService` 负责前台服务、绑定 UserService 和生命周期管理；真正处理 TCP 请求的 `BridgeServer` 位于 UserService 进程。

## 权限模型

| Shizuku 启动方式 | UserService 身份 | 说明 |
|---|---|---|
| ADB / 无线调试 | `uid=2000(shell)` | 等同 `adb shell` 权限 |
| root 启动 | `uid=0(root)` | 完整 root |

未 root 设备上，Shizuku 只能提供 ADB shell 级别的能力，不能自动变成 root。若需要临时 root，需要针对具体机型、内核和 SPL 匹配的漏洞载荷，通过桥接上传并运行。本仓库不附带此类载荷。

命令执行是非交互式的：通过 `sh -c` 执行并回收输出，无 PTY。需要交互终端时请使用 Shizuku 的 `rish`。

## 快速开始

### 构建

环境要求：

- JDK 17
- Android SDK Platform 35
- Gradle 8.9（项目自带 wrapper）

```sh
./gradlew assembleDebug
```

APK 输出：

```text
app/build/outputs/apk/debug/app-debug.apk
```

也可以直接用 Android Studio 打开本目录。

### 安装与启动

1. 安装并启动 Shizuku（无线调试 / ADB / root 任选）
2. 安装本 App，打开
3. 点「申请授权」，在 Shizuku 弹窗中允许
4. 状态栏出现 `服务已连接(uid=2000)` 或 `服务已连接(uid=0)`
5. 点「启动桥接」，首次会请求通知权限
6. 桥接启动后写入配置：

```text
/sdcard/Download/DSH-Go/shizuku-bridge.json
```

配置文件包含 `port` 和随机 `token`。服务只监听 `127.0.0.1`。

### 安装 CLI

```sh
install -m 755 tools/shizuku /usr/local/bin/shizuku
```

如果配置目录不在 `/sdcard/Download/DSH-Go/`，请修改 `tools/shizuku` 顶部的 `META_PATHS`。

### 使用

```sh
shizuku ping --json

shizuku exec --json 'id'
shizuku exec --json 'uname -a; getprop ro.build.version.release'
shizuku exec --timeout 300000 '命令'

shizuku upload ./payload /data/local/tmp/payload 0755
shizuku exec '/data/local/tmp/payload'
```

通过 stdin 发送多行脚本：

```sh
cat > /tmp/check.sh <<'SH'
id
uname -a
getprop ro.build.fingerprint
SH
shizuku exec - < /tmp/check.sh
```

## TCP 协议

每个连接发送一个请求：

```text
[4 字节大端 header 长度][UTF-8 JSON header][可选的 upload 原始字节]
```

Header 示例：

```json
{"op":"exec","token":"...","command":"id","timeoutMs":30000}
{"op":"upload","token":"...","path":"/data/local/tmp/payload","mode":493,"size":12345}
{"op":"ping","token":"..."}
```

响应格式：

```text
[4 字节大端长度][JSON]
```

## 安全设置

- 仅 bind `127.0.0.1`
- 每次请求校验随机 token；token 在 App 首次启动时生成
- 上传接口只允许 `/data/local/tmp/`、`/sdcard/`、`/storage/emulated/0/`
- 单次执行默认超时 60 秒，最大 600 秒
- 输出上限 128 KiB，上传上限 64 MiB
- 桥接服务不自动执行 `su`，不修改系统分区

## 测试与性能

测试方法：

```sh
shizuku ping --json
shizuku exec --json 'id; uname -a; getprop ro.build.fingerprint'
shizuku exec 'exit 7'; echo $?
shizuku exec --timeout 1000 'sleep 5'; echo $?
printf '#!/system/bin/sh\necho upload-ok\n' > /tmp/t.sh
shizuku upload /tmp/t.sh /data/local/tmp/t.sh 0755
shizuku exec '/data/local/tmp/t.sh'
```

参考结果：

- `ping`：约 35–50 ms
- `exec`：约 140–160 ms（包含 shell 进程创建）
- 退出码、stderr 合并、超时、上传后执行均已验证
- App 切到后台 40 秒后 `ping` 仍可响应

## 临时 Root 工作流

本仓库只提供执行通道，不提供漏洞载荷。面向未 root 设备的临时 root 流程通常是：

1. 读取机型、内核、build fingerprint、SPL、ABI、SELinux
2. 选择与目标设备匹配的漏洞利用链
3. 通过 `shizuku upload` 上传 exploit 二进制到 `/data/local/tmp/`
4. 通过 `shizuku exec` 启动 exploit，等待 root helper / socket
5. 用 `su -c id` 或 root helper 验证 `uid=0`
6. 临时 root 只在当前 boot 有效，重启后需重新执行

不要将来源不明的二进制或设备私有的 exploit 直接提交到本仓库。

## 相关文件

- `app/src/main/java/com/example/shizukuconsole/BridgeServer.java`：UserService 内的 TCP 桥接实现
- `app/src/main/java/com/example/shizukuconsole/BridgeService.java`：前台服务与生命周期管理
- `app/src/main/java/com/example/shizukuconsole/ShizukuShellService.java`：AIDL UserService 实现
- `app/src/main/aidl/com/example/shizukuconsole/IShellService.aidl`：跨进程接口
- `tools/shizuku`：Python CLI 客户端

## License

MIT License，见 [LICENSE](LICENSE)。

## 致谢

- [RikkaApps/Shizuku-API](https://github.com/RikkaApps/Shizuku-API)：Shizuku 与 Sui 的 API 与 Provider
- Shizuku 社区及所有提供测试反馈的用户
