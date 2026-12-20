# Antigravity Samsung

让 **Google Antigravity** 原生运行在三星手机（ARM64 Android）上的独立 Android APK，直接使用本机 CPU 执行代理循环，并通过 **内置 Streamable HTTP MCP Server + Shizuku** 把免 Root 的高权限 ADB Shell（`uid=2000`）交给 Antigravity 调用。

## 核心架构

1. **原生 Android ARM64 (Bionic) 版 `agy` 内置打包**
   - 直接使用 Google 官方发布的 `android_arm64` Bionic ELF 可执行文件（仅依赖 Android 原生 `/system/bin/linker64`、`libc.so`、`libm.so`、`libdl.so`、`liblog.so`，无需 Termux、无需 proot、无需 Root）。
   - 打包为 `app/src/main/jniLibs/arm64-v8a/libagy.so` 并在 Gradle 中开启 `packaging.jniLibs.useLegacyPackaging = true`，安装时由 Android 自动解压至可执行的 `nativeLibraryDir`，完全符合 Android 10–16 W^X 安全限制。
   - 通过 `libagy.so --input-format stream-json --output-format stream-json` 维持长连接温热会话，原生 UI 实时流式展示回复与可展开的工具调用卡片。

2. **Shizuku 免 Root ADB 权限 (`uid=2000`)**
   - 使用官方 `dev.rikka.shizuku:api` + `UserService` AIDL (`IShellUserService`) 在 Shizuku 特权进程中执行任意系统级 shell 命令（`pm`、`am`、`dumpsys`、`settings`、`cmd`、`input`、`screencap`、`uiautomator`、`logcat`、`ps`、`top` 等）。

3. **执行安全模式：Request Review vs Turbo Mode**
   - **Request Review（默认，推荐）**：每次调用高危或特权工具（如 `shizuku_shell`、`local_shell`、`manage_apps`、文件写入等）前，主界面底部都会弹出**待确认工具调用卡片**，完整展示工具名与命令参数，由用户点击「允许执行」或「拒绝」后才继续，防止来自屏幕内容或日志的提示词注入直接触发 `uid=2000` 命令。
   - **Turbo Mode（全自动放行）**：所有工具调用自动放行，不弹确认卡片，适合信任场景下的全自动批处理任务。
   - 可随时点击主界面顶部的模式状态胶囊（`🛡 Request Review` / `⚡ Turbo Mode`）或在 **权限 / 登录 → 3. 模型与运行参数** 中切换。

4. **内置本地 Streamable HTTP MCP Server 与隐私安全**
   - 仅监听 `127.0.0.1` 随机端口 + 每次启动随机生成的 Bearer Token，自动写入 App 私有目录中的 `~/.gemini/config/mcp_config.json`。
   - **默认私有安全工作目录**：默认将工作目录（及 `GEMINI.md` 上下文）隔离在 App 私有安全目录（`filesDir`）内，避免 `/sdcard` 上其他应用篡改指令或读取敏感输出；如需操作共享存储，可在设置中手动改为 `/sdcard/...` 并授予所有文件访问权限。
   - 配置了 `android:allowBackup="false"` 与 `data_extraction_rules.xml`，明确禁止 Android 云备份与 **Samsung Smart Switch（三星换机助手）** 导出 OAuth Token 与 API Key。
   - 暴露 8 个三星设备工具：`shizuku_shell`、`shizuku_status`、`device_info`、`local_shell`、`manage_apps`、`screen_inspect`、`read_logcat`、`workspace_files`。

5. **双认证模式**
   - **Google Antigravity 账号 OAuth**：内置 `agy login --no-browser` 向导，一键打开浏览器登录并回填授权码，支持随时取消进行中的登录流程。
   - **Gemini API Key**：自动同步 `~/.gemini/antigravity-cli/settings.json` (`"modelProvider": "gemini"`) 并注入 `GEMINI_API_KEY`。

## v2.1.0：`agy v1.6.1` 黑盒契约对齐与内置端到端自检

- **精准模型与按模型推理深度校验**：基于真实 `agy models` 输出对齐可用模型列表与各模型支持的 `effort` 档位，防止向 CLI 传递不支持的模型名或推理深度导致冷启动失败。
- **全量历史会话拉取（`conversations list --limit 0`）**：修复历史对话列表截断问题，稳定同步全部本机/已接入会话记录。
- **Android 私有文件 Token 存储适配**：针对 Android 无桌面 D-Bus Keyring 的环境，强制配置安全的文件型凭证存储路径，避免 OAuth 凭据写入失败或丢失。
- **内置「端到端自检」**：在 **设置 → 6. 本机运行自检与实时日志** 点击 **端到端自检** 即可一键执行实机全链路冒烟测试（`libagy.so`、MCP、认证、模型契约与存储健康状态）。

## v2.0.0：极简现代对话界面与按会话级模型/推理控制

- **极简无干扰主界面**：移除顶部密集的状态胶囊与常驻授权按钮，改为 52dp 清爽顶栏（`☰` 历史抽屉、`Antigravity` 标题、非默认项目角标、`＋` 新对话与右上角**圆形用户头像**入口，点击头像进入全部账号、Shizuku 与诊断设置）。
- **按会话独立控制栏（输入框上方）**：在聊天输入框正上方新增单行紧凑控制栏，随时为当前对话切换 **模型（`✦ 自动默认 ▾`）**、**推理深度（`推理: 默认 ▾`）** 与 **执行模式（`🛡 Review` / `⚡ Turbo`）**，不再需要进入全局设置反复修改。
- **按需触发 Shizuku 授权**：主界面不再打扰式弹窗或堆砌 Shizuku 按钮；仅在切换到 **Turbo Mode** 或实际调用特权工具时按需引导 Shizuku 授权，日常对话零阻力。
- **清爽左侧抽屉 + 云端 Remote Hub**：左侧抽屉聚焦本机历史对话搜索、项目切换、底部固定入口「🧩 扩展面板」与「🌐 云端 Remote Hub」（查看与管理账号下全部云端会话与 Projects）。

## v1.4.0：实时健康监控、本机诊断工具与私有 GitHub 遥测上报

- **`AgyCli` `stdout` / `stderr` 分离修复**：严格拆分 CLI 子进程标准输出与标准错误流，避免警告或进度日志混入 JSON 解析结果，保障会话列表、认证检测与 `remote-control` 状态查询稳定可靠。
- **实时 `HealthMonitor` 与主界面健康告警横幅**：持续监测本机运行时崩溃、认证失效、MCP / Shizuku 异常与关键错误；发现问题时在主界面顶部自动弹出紧凑的告警横幅，支持一键 **让本机诊断**、**上报私有仓** 或 **忽略**。
- **内置诊断 MCP 工具**：新增 `read_app_diagnostics` 与 `report_app_diagnostics`，让手机上的 Antigravity 直接读取脱敏后的实时运行健康快照与诊断日志，并在用户授权下生成结构化故障报告。
- **私有 GitHub 诊断遥测仓（Private-Only）**：默认指向私有仓库 `jimone1/antigravity-samsung-telemetry`（强制校验目标仓库为 **Private**，拒绝向任何公开仓库上报），支持脱敏日志、按小时去重的自动严重异常上报与手动「立即上报脱敏诊断」，可在 **设置 → 6. 本机运行自检与实时日志** 中配置。

## 双层自进化架构（Layer 1 热加载 + Layer 2 云端自迭代）

### Layer 1：热加载动态插件与沙箱 Mini-App 面板
- **无需重新编译 APK 即可即时扩展**：Antigravity 可在运行时动态注册自定义 MCP 工具、快捷指令与交互式 **Mini-App HTML/JS 面板**，立即生效并显示在主界面顶部 `🧩 面板 (N)` 状态胶囊中。
- **沙箱 WebView 隔离**：Mini-App 运行在独立的 `MiniAppActivity` 沙箱 WebView 中（`file://` 隔离、无危险通用文件访问），支持一键刷新、删除，并可在 **权限 / 登录 → 5. 自迭代升级与热加载扩展** 中随时查看扩展数量或「清空全部自定义扩展」。

### Layer 2：GitHub Actions 云端自编译 + Shizuku 一键升级与回滚
- **云端 CI/CD 流水线（`.github/workflows/self-upgrade.yml`）**：分为零密钥的 `test` 任务（`main` / `self-improve/**` / PR）与受 `production-release` 环境保护的 `release` 任务（仅 `v*` 标签或 `workflow_dispatch`），拉取固定版本与 SHA-512 的 `libagy.so`、运行单元测试、强制正式签名构建 `app-release.apk`、生成 `latest.json` 与 `SHA-256` 校验和并发布不可变 GitHub Release。
- **手机端校验与安装**：在 **权限 / 登录 → 5. 自迭代升级与热加载扩展** 中配置 GitHub 仓库（默认 `jimone1/antigravity-samsung`）与可选 Token 后，可一键 **检查更新**、校验 SHA-256 后 **下载并升级**（优先通过 Shizuku `pm install` 静默覆盖安装，无 Shizuku 时通过受限 `FileProvider` 仅暴露 `files/updates/` 目录拉起系统安装器）。
- **一键回滚（Rollback）**：升级前自动备份当前 APK 到安全目录，若新版本异常，可在设置页或安全模式横幅点击 **回滚上一版** 恢复。

### 安全模式（Safe Mode）
- 应用启动时若检测到**连续启动异常 / 崩溃**，将自动进入**安全模式**：暂停加载全部用户自定义插件，并在主界面顶部展示红色恢复横幅，提供 **重置插件**、**回滚上一版** 与 **恢复正常** 三个紧急入口，防止坏插件或失败的自迭代导致应用无法打开。

## 在三星手机上的使用步骤

1. 将编译生成的 APK（`app/build/outputs/apk/release/app-release.apk`）安装到三星手机（arm64-v8a）。
2. 在手机上安装并启动 **Shizuku**（开发者选项 → 开启「无线调试」→ 在 Shizuku 中配对并启动）。
3. 打开 **Antigravity Samsung**：
   - 点击顶部 **权限 / 登录** → 选择 **Google 账号 (OAuth)**（点「生成 Google 登录链接」→ 浏览器授权 → 粘贴授权码提交）或填入 **Gemini API Key**。
   - 点击 **授权 Shizuku** 并点击 **测试 `id` 命令** 验证输出 `uid=2000(shell)`。
   - 按需确认工具执行模式（默认 **Request Review**，可在顶部胶囊一键切换）。
4. 返回主界面即可直接对话，或点击快捷指令让 Antigravity 用本机 CPU 与 Shizuku 权限操作手机！

### 三星 One UI 特别提示

- **自动拦截程序（Samsung Auto Blocker）**：One UI 6+ 默认开启的「自动拦截程序」会拦截侧载 APK 安装并禁用部分 ADB / USB 调试命令（可能导致 Shizuku 无法配对或执行）。如遇安装或调试受阻，请前往 **设置 → 安全和隐私 → 自动拦截程序** 暂时关闭后再安装/授权。
- **从不休眠的应用（Never sleeping apps）**：除在应用内点击「取消三星电池限制」外，强烈建议前往三星 **设置 → 电池 → 后台使用限制 → 从不休眠的应用**，将 **Antigravity Samsung** 与 **Shizuku** 加入白名单，防止 One UI 后台冻结代理进程或触发 Android 12+ 幻影进程查杀（Phantom Process Killer）。
- **无线调试保活提示**：通过无线调试启动的 Shizuku 在手机重启或切换 Wi-Fi 后会停止，重新打开 Shizuku 点一次启动即可恢复连接。

## 更新内置 `agy` 版本、配置正式签名 & 重新编译

`scripts/fetch-agy-binary.sh` 会自动下载官方 `android_arm64` Bionic 二进制、校验 SHA-512，并同步写入 `app/agy-version.txt`（Gradle 构建时自动读取为 `BuildConfig.AGY_BUNDLED_VERSION`，也可用 `-PAGY_BUNDLED_VERSION=...` 覆盖）：

```bash
chmod +x scripts/fetch-agy-binary.sh scripts/generate-release-keystore.sh

# 1. 拉取最新版 agy 并同步 app/agy-version.txt（或使用 --version / --sha512 固定版本）
./scripts/fetch-agy-binary.sh

# 2. （推荐，用于云端自升级持续覆盖安装）生成独立 PKCS12 正式签名证书并配置 GitHub Secrets
./scripts/generate-release-keystore.sh

# 3. 本地运行单元测试并打包 APK
#    - 设置 RELEASE_KEYSTORE_PATH / RELEASE_KEYSTORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD 时自动使用正式签名
#    - 未设置时自动回退到 debug 密钥，便于本地快速侧载测试
gradle testDebugUnitTest assembleRelease
```
