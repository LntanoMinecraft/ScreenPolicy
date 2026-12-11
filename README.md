# 录屏策略（ScreenPolicy）

> 专为 Android 17（API 37）打造的轻量级 `system_server` 单作用域白名单策略模块（Modern Xposed API 102）

- [GitHub 仓库](https://github.com/LntanoMinecraft/ScreenPolicy)
- [Releases 下载](https://github.com/LntanoMinecraft/ScreenPolicy/releases)
- [GPL-3.0 许可证](https://github.com/LntanoMinecraft/ScreenPolicy/blob/main/LICENSE)

## 项目简介

**录屏策略（ScreenPolicy）** 是一款面向类原生 **Android 17（API 37）** 的轻量级 LSPosed 模块，基于 Modern Xposed API 102 构建。模块仅作用于 `system`（`system_server` 系统框架）单一作用域，采用**白名单隔离机制**，按应用独立控制截图限制、录屏限制、音频内录与录屏状态检测。

模块**不注入任何第三方应用与游戏进程**，默认完整保留银行、支付与密码管理器等敏感应用的系统安全保护，仅对用户在白名单中手动勾选的应用按需放行。

## 核心特性

| 模块 | 说明 |
| :--- | :--- |
| **分应用 4 项独立开关** | 仅对白名单内手动勾选的应用按需开启：`截图限制`、`录屏限制`、`音频内录`、`录屏检测`；分屏与多窗口场景下严格遵守窗口隔离 |
| **纯 `system` 单作用域** | 仅挂载于 `system_server`，不涉及 `com.android.systemui`，绝不注入任何第三方应用或游戏进程 |
| **零卡顿热路径架构** | 所有反射句柄在安装期一次性缓存，白名单拆分 4 个不可变 `@Volatile Set<String>` 与纯内存 UID 映射做 O(1) 查询；热路径零 IPC、零全局锁、零字符串分配，命中计数在后台低优先级单线程按 ≥ 30 秒周期合并上报 |
| **零敏感权限** | 无需 Root / `su`、联网、无障碍、悬浮窗、存储或 `QUERY_ALL_PACKAGES` 权限，基于 `Remote Preferences` 与 `XposedService` 实时同步配置与激活状态 |
| **配置与界面体验** | 白名单修改无需重启手机（重启目标应用即可生效）；支持系统 SAF 导入/导出 JSON（自动兼容旧版备份）；采用 Material Design 3 Expressive、悬浮胶囊导航栏、Google Sans Flex 字体、中英文双语切换与动态取色 7 色主题 |

## 架构原则

1. **单作用域最小暴露面**：通过 `META-INF/xposed/scope.list` 静态锁定为 `system`（`staticScope=true`），不在应用进程或系统界面进程中驻留代码。
2. **默认保护优先**：未加入白名单的应用保持 Android 原生安全策略，不全局解除 `FLAG_SECURE` 或音频捕获限制。
3. **热路径零阻塞**：高频系统调用点（`WindowState.isSecureLocked()`、`PackageInfoUtils.generateApplicationInfo()` 等）不执行 `deoptimize()`，不触发同步 `ContentProvider` IPC、文件 I/O 或刷屏日志；详细日志默认关闭，开启后按 10 秒时间窗口对同一 `(Hook, 包名)` 节流。
4. **音频安全边界**：仅处理白名单应用的捕获策略标志位与 `audioserver` 策略同步，不修改蓝牙 A2DP / LE Audio 及语音通话路由。

## 使用方法

1. 前往 [GitHub Releases](https://github.com/LntanoMinecraft/ScreenPolicy/releases) 下载最新签名 Release APK 并安装。
2. 在支持 Modern Xposed API 102 的 **LSPosed 管理器** 中启用「录屏策略」，作用域**仅勾选**：
   - `系统框架`（`system` / `android`）
   - 请勿勾选任何第三方应用、游戏或其他系统组件。
3. 重启设备并解锁进入桌面，等待后台完成异步同步后打开应用，确认首页状态卡显示「运行正常」。
4. 在「应用」页为指定应用按需开启对应开关，重启目标应用即可生效。

## 常见问题与已知限制

### 部分游戏开启「音频内录」后仍无法录到声音（AAudio MMAP 直通通道）

部分大型游戏在播放音频时采用底层 `AAudio MMAP` 硬件直通通道输出音频，系统原生 `REMOTE_SUBMIX` 内录架构无法捕获已经建立的 `MMAP` 直通流。该行为属于 Android 音频子系统底层通道限制，与 `CapturePolicy` 权限放行无关。

针对此类游戏，可使用以下任一方式规避：

1. **先开启录屏，再启动游戏**：在游戏初始化音频流前启动系统录屏，使系统音频策略优先路由至可捕获通道。
2. **回退至 `FastMixer` 混音通道**：通过系统属性设置 `aaudio.mmap_policy=1`（强制禁用 AAudio MMAP 直通），使游戏音频经由标准 `FastMixer` 混音通道输出，即可被系统原生内录正常捕获。

### 旧版备份 JSON 兼容性

导入早期版本导出的 JSON 备份文件时，已废弃的旧字段（如历史版本中的游戏侧边栏配置项）会被自动静默忽略，不会触发格式报错或影响现有应用白名单恢复。

## 系统要求

- **目标系统**：类原生 Android 17（API 37）
- **框架环境**：支持 Modern Xposed API 102 的 LSPosed 框架（与底层 Root 方案无关，模块本身不申请超级用户权限）

## 项目信息

- **项目名称**：录屏策略（ScreenPolicy）
- **应用包名**：`com.lntano.screenpolicy`
- **项目主页**：[https://github.com/LntanoMinecraft/ScreenPolicy](https://github.com/LntanoMinecraft/ScreenPolicy)
- **维护者**：[LntanoMinecraft](https://github.com/LntanoMinecraft) · [酷安主页（UID 34054336）](https://www.coolapk.com/u/34054336)

## 开源许可证

Copyright (C) 2026 LntanoMinecraft

本项目采用 [GNU General Public License v3.0 (GPL-3.0)](https://github.com/LntanoMinecraft/ScreenPolicy/blob/main/LICENSE) 协议开源。你可以在遵守 GPL-3.0 条款的前提下自由使用、修改与分发，分发修改版本时需同步开放对应源代码。
