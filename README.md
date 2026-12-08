<p align="center">
  <img src="docs/icon/icon.png" alt="CoCode" width="112">
</p>

# CoCode

[English](README.en.md)

**CoCode 在 Android 手机上本地运行 Cox。** CoCode 负责安装和更新 Cox 及其 Alpine 环境。请通过 Cox 提供商设置安装、更新、卸载并登录编码代理。

CoCode 由 AndChamber（MIT）派生而来，在 Alpine Linux（PRoot，无 root）环境中专门运行 **Cox**。本机安装、更新、页面认证和模型配置都围绕 Cox；不再安装或连接 OpenChamber。Cox 沿用 T3 Code 协议，已有兼容服务器记录仍可使用。

- **代理任选**：可安装 OMO Native、Oh My Pi、Codex、Claude Code、OpenCode、Grok、Pi；Cursor 使用 Cox 内置 SDK。追加安装保留已有代理；卸载需要确认，项目与主目录配置保留。
- **提供商设置**：在 Cox 中管理编码代理的安装、更新、卸载和登录；模型中心用于配置服务地址、API 密钥、协议、模型及绑定。
- **App 更新提示**：打开 App 时检查本项目的 GitHub Releases（包括 0.x 预发布版），有新版时提示前往下载；不会自动安装或中断任务。
- **独立图标**：手机与终端提示符，不再使用 AndChamber 的立方体。
- 不包含手机操控或浏览器操控工具。

运行时错误会通过系统通知提醒；网页里的代理通知暂未实现。

Android 版提供[无障碍桥](docs/android-accessibility-bridge.md)：在系统中开启服务后，本机 Cox 的 Agent 可以读屏、截图、点击、输入和打开应用，MCP 服务自动注册。Agent 操作时屏幕上会出现状态胶囊，显示正在操作、思考、等你处理还是已结束，并可一键停止。每次操作都会直接带回操作后的屏幕，也可以一次执行多步，减少来回等待。

### 运行时组成

| 组件 | 版本 / 来源 |
|---|---|
| Alpine Linux | 3.24.1（每个 ABI 固定 URL 与 SHA-256） |
| Node.js | Alpine 24.x |
| Cox 服务器 | npm `@doublepi123/cox`，安装时解析 latest，内置回退版本 0.1.96（兼容 T3 Code 协议）；在 Alpine 内重编译 node-pty |
| Cox 更新 | npm 包 `@doublepi123/cox`；更新由 CoCode 管理 |
| PRoot | 本地编译的 5.1.107.98 |
| 端口 | Cox 3773（仅回环） |

### 共享项目（可选）

开启**共享项目**并授予 Android 存储访问权限后，`/sdcard/CoCode/projects/` 会映射到 `~/projects`。重启 Cox 后生效。共享开启时，私有工作区位于 `~/projects-private`，需要符号链接或可执行权限的项目可以放在那里。关闭共享后，`~/projects` 会打开私有工作区，公共目录中的项目文件会保留。

Agent 设置、登录凭据和会话使用应用私有目录。升级后，CoCode 会恢复此前暂存的 Codex 私有配置，并处理旧版单独挂载的 OpenCode 私有文件。原公共目录中的 `opencode/`、`codex/` 和 `claude/` 会保留在原处。在公共目录中单独做的改动也留在那里，其中可能仍有登录凭据或会话历史。

## 构建

需要 JDK 17、Android SDK（platform 35、build-tools 35、NDK 29.0.14206865）与 Python 3.12+。

```bash
export ANDROID_HOME=$HOME/Android/Sdk
python3 scripts/prepare_android_runtime_sources.py --output-dir build/runtime-sources
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

版本号在 `gradle.properties` 的 `cocode.versionName` / `cocode.versionCode` 中维护。

## 致谢与许可

- 派生自 AndChamber，其 PRoot 运行时管线等代码移植自 [AndCode](https://github.com/yuga-hashimoto/and-code)（MIT）。
- 运行时下载的组件遵循各自的许可证，详见 [NOTICE](NOTICE)。

本项目以 [MIT 许可证](LICENSE) 发布。

验证范围见 [Cox 设置验证](docs/testing-cox-settings.md)，其中说明 CoCode 的 Cox 生命周期与 Cox 提供商管理的边界。
