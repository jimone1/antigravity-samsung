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

## 更新内置 `agy` 版本 & 重新编译

`scripts/fetch-agy-binary.sh` 会自动下载官方 `android_arm64` Bionic 二进制、校验 SHA-512，并同步写入 `app/agy-version.txt`（Gradle 构建时自动读取为 `BuildConfig.AGY_BUNDLED_VERSION`，也可用 `-PAGY_BUNDLED_VERSION=...` 覆盖）：

```bash
chmod +x scripts/fetch-agy-binary.sh

# 拉取最新版并同步 app/agy-version.txt
./scripts/fetch-agy-binary.sh

# 或固定指定版本与 SHA-512（用于可复现构建）
./scripts/fetch-agy-binary.sh --version 1.6.1 --sha512 <expected_sha512>

# 运行单元测试并打包 APK（默认 release 使用 debug 密钥便于本机侧载，正式分发请替换为自有 keystore）
gradle testDebugUnitTest assembleRelease
```
