# ScreenPolicy（录屏策略）v2.1 架构精简与零卡顿重构提示词

请对当前 `ScreenPolicy`（`com.lntano.screenpolicy`）Android 17（API 37）LSPosed 模块项目执行一次聚焦重构：**彻底移除 `com.android.systemui` 作用域与游戏侧边栏录屏修复相关代码，根治勾选白名单应用后的间歇卡顿/掉帧，并全面更新项目描述、应用内文案与 `README.md`。**

---

## 一、彻底移除 SystemUI 作用域与游戏侧边栏录屏修复

1. **收窄 Xposed 作用域为纯 `system`（`system_server`）**
   - 修改 `META-INF/xposed/scope.list`，**仅保留一行 `system`**（纯 UTF-8 无 BOM、LF 换行），彻底移除 `com.android.systemui`。
   - 从 `PolicyModuleEntry` 及整个 `hook/` 目录中彻底删除 `com.android.systemui` 的包名分支、12s 延迟挂载线程以及所有 SystemUI 相关 Hook 注册代码。

2. **彻底删除游戏侧边栏录屏修复与自动确认逻辑**
   - 删除 `GameDashboardRecordHook` 及所有针对 `MediaProjectionPermissionActivity`、`GameSessionTrampoline` 的 Hook 类与单元测试。
   - 从数据模型、Repository、`Remote Preferences` 读写、`PolicyCache`、JSON 导入/导出模型及设置页 UI 中，彻底移除：
     - `fixGameDashboardRecord`（游戏侧边栏高画质录屏修复）
     - `autoConfirmGameDashboardRecord`（跳过游戏侧边栏投屏确认）
   - **旧备份兼容**：JSON 导入必须开启 `ignoreUnknownKeys = true`（或等价忽略未知字段逻辑），确保用户导入旧版本备份 JSON 时，若包含上述已废弃字段会自动静默跳过而不报错。

---

## 二、根治「勾选白名单应用后游戏间歇卡顿 / 掉帧」

实测在白名单勾选大型游戏后会出现周期性掉帧与 1–2 秒卡顿，根因是高频 Hook 命中白名单分支时触发了额外 IPC、锁竞争或重复对象/日志操作。请对 `system_server` 内所有 Hook 做如下零卡顿重构：

1. **高频热路径严禁任何 IPC、磁盘 I/O 与刷屏日志**
   - 对 `WindowState.isSecureLocked()`、`PackageInfoUtils.generateApplicationInfo()`、`AudioSystem.setAllowedCapturePolicy()`、`AudioService.getAllowedCapturePolicy()`、`PlaybackActivityMonitor.getAllowedCapturePolicy()` 等高频调用点：
     - 命中白名单后**严禁**同步调用 `ContentProvider`、发送 Broadcast、唤醒 `com.lntano.screenpolicy` 进程、写文件或高频打印 `XposedBridge.log`。
     - 命中计数统一改为内存无锁结构（如 `ConcurrentHashMap<String, AtomicLong>` / `AtomicLong`），**仅在后台低优先级单线程中按 ≥ 30 秒周期合并上报**（且仅在 `UserManager.isUserUnlocked()` 为 `true` 时执行），绝不阻塞 `WindowManager` / `AudioService` / Binder 线程。
     - 将「详细日志」默认关闭（`false`），且即使开启详细日志，也必须对同一 `(hookName, packageName)` 做 ≥ 10 秒的时间窗口节流（throttle），严禁每帧或每次查询都打日志。

2. **极限轻量化 `WindowState.isSecureLocked()`**
   - 仅通过预先缓存的 `Field`/`Method` 句柄读取窗口所属包名/UID，并与 `@Volatile` 不可变白名单 `Set<String>` 做 O(1) 查表。
   - 严禁在 `isSecureLocked()` 内调用 `PackageManager`、`ActivityManager`、获取全局锁、创建临时集合或拼接调试字符串（未命中或未开启节流日志时零字符串分配）。

3. **优化 `PackageInfoUtils.generateApplicationInfo()` 与 `AudioCaptureHook`**
   - 严格禁止对 `PackageInfoUtils.generateApplicationInfo()` 等热路径方法调用 `deoptimize()`。
   - 仅当 `allowAudioCapture` 白名单非空且目标包名命中时才检查 `ApplicationInfo` 标志位；若目标 flag 已处于放行状态则直接返回，不做多余赋值或日志输出。
   - `AudioService.setMode` 保持纯观测（先原样执行 `chain.proceed()`、不改参数、不拦截、不 `deoptimize()`），且仅在 `allowAudioCapture` 白名单非空、距离上次刷新 ≥ 5 秒时，才向 `MIN_PRIORITY` 单线程调度器提交异步 `audioserver` 缓存刷新任务。
   - 保留独立 `try-catch (Throwable)` 隔离，严禁触碰蓝牙 A2DP / LE Audio 及通话路由。

---

## 三、全面更新项目描述、应用内文案与 README.md

将项目定位统一收口为：**专为 Android 17（API 37）打造的轻量级 `system_server` 单作用域白名单策略模块**，按应用独立控制截图限制、录屏限制、音频内录与录屏状态检测。

1. **同步更新以下位置的文案（中英文 `strings.xml`、模块元数据、关于页、`README.md`）**：
   - `META-INF/xposed/module.prop` 的 `description`：改为简洁准确的定位描述（不提及游戏侧边栏或 SystemUI）。
   - 应用内首页/设置页/关于页：移除所有关于「游戏侧边栏录屏修复」「跳过投屏确认」「SystemUI 作用域」「12 秒延迟挂载」的开关、卡片与说明文案；强调「仅作用于 `system`（系统框架），不注入任何第三方应用与游戏进程」「默认保护所有应用，仅对白名单放行」。
   - `README.md`（纯标准 Markdown，不使用原始 HTML 标签）：
     - 更新项目简介、核心特性、作用域说明（仅 `system`）与架构原则；
     - 在常见问题 / 限制说明中客观补充一条：部分游戏采用底层 `AAudio MMAP` 硬件直通通道输出音频，系统原生 `REMOTE_SUBMIX` 内录无法捕获已建立的 `MMAP` 直通流（与 `CapturePolicy` 权限无关）；此类游戏需先开启录屏再启动游戏，或通过系统属性 `aaudio.mmap_policy=1` 回退至 `FastMixer` 混音通道。
     - 保持开源协议（GPL-3.0）及仓库链接完整准确。
   - 文案风格保持克制、客观、贴近 Pixel 原生设置，不使用营销口号或夸张修饰词。

---

## 四、严禁破坏的现有架构与构建配置（Do-Not-Touch）

- **Modern Xposed API 102 架构**：完整保留 `compileOnly("io.github.libxposed:api:102.0.0")`、`implementation("io.github.libxposed:service:102.0.1")`、`staticScope=true`、`Remote Preferences`、`XposedService` 实时激活状态检测，以及 `META-INF/xposed/{module.prop,java_init.list,scope.list}` 的 R8 打包保护（纯 UTF-8 无 BOM、LF）。
- **零权限红线**：严禁引入 `su` / Root 调用、`INTERNET`、`QUERY_ALL_PACKAGES`、存储/无障碍/悬浮窗权限；严禁注入任何第三方应用或游戏进程。
- **构建与 CI 配置**：完整保留 `check*AarMetadata` 绕过逻辑、AGP 9.1.1 / Gradle 9.9.1、`gradle-version: wrapper`、`gradle assembleDebug/Release --no-configuration-cache`（不要加 `-x lintVitalAnalyzeRelease`）、`resolveVersionCode()` / `resolveVersionName()` 动态版本号逻辑，以及 AI Studio 预览元数据文件（`metadata.json`、`public/assets/aistudio`、`.env.example`、`debugConfig`）。
- **UI 与基础功能**：完整保留 Material Design 3 Expressive 视觉体系（悬浮胶囊导航栏、Google Sans Flex 圆角字体、Dynamic Color + 7 色主题、纯白底渐变自适应图标与 `<monochrome>` 图标、关于页、双语切换、SAF JSON 备份与恢复、4 项按应用独立策略开关：`allowScreenshot` / `allowScreenRecord` / `allowAudioCapture` / `blockCaptureDetect`）。

---

## 五、交付前必须完成的验证

1. **Debug 编译**通过。
2. **Robolectric 单元测试**（`:app:testDebugUnitTest`）全部通过：移除旧 `GameDashboardRecordHook` 测试，补充/保留以下测试：
   - 旧版 JSON（含 `fixGameDashboardRecord` / `autoConfirmGameDashboardRecord`）反序列化兼容测试；
   - 高频热路径节流与无锁白名单命中测试；
   - `allowAudioCapture` 独立放行与 `AudioSystem.setAllowedCapturePolicy(int, int)` 清零测试。
3. **Release R8 打包与 APK 实包校验**（`:app:assembleRelease`）：
   - 验证 `META-INF/xposed/scope.list` 仅包含 `system`（无 `com.android.systemui`、无 BOM、LF）；
   - 验证 `META-INF/xposed/module.prop`（`minApiVersion=102`、`targetApiVersion=102`、`staticScope=true`）与 `java_init.list`（`PolicyModuleEntry`）完整无 BOM、LF；
   - 验证 `classes.dex` 包含未混淆的 `PolicyModuleEntry`，且不再包含 `GameDashboardRecordHook`。
