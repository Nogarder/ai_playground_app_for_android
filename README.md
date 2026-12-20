# AI Playground

**让任意具备 HTTP 能力的 AI Agent 通过连接 Android 手机，直接在手机上创建、运行和迭代简单应用。**

AI Playground 是一个本地优先的 Android 宿主应用（`com.aiplayground.host`）。手机提供应用工作区、隔离的 WebView 运行时和一套受控的 HTTP API；你的 AI Agent 只需要能访问手机地址并调用 API，就可以创建 HTML/CSS/JS 应用、读写文件、运行应用、检查日志和截图，而不需要把应用部署到云端。

- 当前版本：**2.10.0**（`versionCode 14`）
- Android：**8.0+**（`minSdk 28`，`target/compileSdk 36`）
- 正式签名 Release：**[v2.10.0](https://github.com/Nogarder/ai_playground_app_for_android/releases/tag/v2.10.0)**
- 许可证：[Apache License 2.0](LICENSE) · 第三方声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)

<p align="center">
  <img src="docs/screenshots/home.png" width="30%" alt="AI Playground 首页">
  <img src="docs/screenshots/prompt-library.png" width="30%" alt="提示词库">
  <img src="docs/screenshots/settings-font-size.png" width="30%" alt="主界面字号设置">
</p>

## 下载与安装

从 **[GitHub Releases v2.10.0](https://github.com/Nogarder/ai_playground_app_for_android/releases/tag/v2.10.0)** 下载 `ai-playground-2.10.0-release.apk`；仓库归档副本位于 [`dist/ai-playground-2.10.0-release.apk`](dist/ai-playground-2.10.0-release.apk)。

| 项目 | 值 |
| --- | --- |
| 包名 / 版本 | `com.aiplayground.host` / `2.10.0 (14)` |
| 大小 | 15,228,359 字节 |
| SHA-256 | `785b67cfbba8f4d15af2e35af0a877ee9fcf28a1bbb8705063d81d6ec15e7fda` |
| 签名证书 SHA-256 | `A7:AC:0F:87:02:6C:CD:3F:0D:82:D1:4D:89:83:BB:F9:B3:F7:CE:73:C9:FA:10:E1:90:B2:8A:BA:C8:AD:E0:D5` |
| 变体 | 正式签名 `release`（R8 代码优化/收缩 + 资源收缩；APK Signature Scheme v2；非调试） |

Windows PowerShell 校验示例：

```powershell
Get-FileHash .\ai-playground-2.10.0-release.apk -Algorithm SHA256
# 应为 785B67CFBBA8F4D15AF2E35AF0A877EE9FCF28A1BBB8705063D81D6EC15E7FDA
```

也可使用 `apksigner verify --print-certs ai-playground-2.10.0-release.apk` 校验签名。

> 这是通过 GitHub Releases 分发的侧载 APK，不是应用商店安装包。正式 release 使用专用签名密钥（不随仓库公开）。请勿将 debug 或自行重签的 APK 直接覆盖安装到正式 release 上（签名不同，需要先卸载，且卸载会清空应用数据）。

## 能做什么

- **连接 Agent**：在手机首页开启连接，把页面给出的地址与 **6 位一次性口令**发给 Agent；Agent 访问该地址即可读到握手说明，并用口令完成一次性握手。默认本地（WLAN）连接，也可在连接页启用可选的远程路径（HTTPS/WSS 443 的公网隧道或自托管/Agent 托管的中转）。
- **受控的 HTTP API**：覆盖应用与模板、文件读写/搜索、运行、停止、日志、截图、eval、快照、清空数据、回收站、运行时观测与 Agent 操作范围等；当前契约 **2.10.0**，Tool Spec **4**，共 **34 个工具**。
- **应用工作区**：从 Agent 或模板创建应用，支持分类、标签、收藏、重命名、ZIP 导入/导出、按网址导入 ZIP/静态站点、5 分钟自动快照与手动恢复、7 天回收站、清空单个应用数据等。
- **隔离的 WebView 运行时**：每个应用在独立的虚拟源与 WebView profile 中运行，支持 HTML/CSS/JS、WebGL2、Canvas、音频与本地离线库；内置 [three.js](https://threejs.org/) 0.187.0 与 [Rapier3D](https://rapier.rs/) 0.21.0，可用于 2D/3D 小游戏和交互式应用。
- **能力边界与观测**：按应用声明和系统授权使用摄像头、麦克风、单次定位；支持应用生命周期、前台等待、权限提示、控制台/事件日志、截图与运行时诊断。
- **提示词与易用性**：提示词库（新建、编辑、复制、重命名、删除、批量操作、握手后自动提供提示词）、应用创建提示词记录与保存、可调主界面字号（85%–140%，步进 5%，仅宿主界面，不影响内部 Web 应用）、新手教程与设置。
- **可配置的远程访问**：默认关闭。连接页可选本地 WLAN、自动选择路径或指定公网隧道/中转；配对采用手动转述手机屏幕上的 6 位验证码。
- **自部署参考中转**：仓库内 `relay-reference/node-relay/` 是 Node.js 参考中转（协议 v1.0.4），不是本项目运营的公共服务。

## 快速开始

1. 在 Android 8.0+ 手机上安装上方的正式签名 APK，并允许从当前来源安装未知应用。
2. 让手机与运行 Agent 的设备处于同一 Wi-Fi（使用本地连接时），打开 AI Playground，点首页 **“开启连接”**。
3. 选择连接方式。使用本地连接时，复制页面给出的提示语/地址与 **6 位口令**发给 Agent；如需跨网络，在连接页按需开启远程访问并配置中转或隧道。
4. 你的 Agent 需要能够访问该地址（例如使用 HTTP 请求工具、浏览器或命令行），先读取根路径说明，再以 `POST /api/v1/handshake` 提交 6 位口令和客户端名称。成功握手后手机给出仅当次有效的长 key。
5. 让 Agent 创建或运行应用，例如“帮我做一个番茄钟”“做一个 3D 太空射击小游戏”。之后可在手机首页启动、管理或删除应用。

应用内“新手教程”和“提示词库”提供可直接复制的引导。技术文档：

- [HTTP API 契约 2.10.0](docs/API_CONTRACT.md) · [JSON Schema](docs/schemas/phase1-api.schema.json)
- [中转协议 v1](docs/RELAY_PROTOCOL_V1.md) · [参考中转 README](relay-reference/node-relay/README.md) · [中转部署与使用指南](relay-reference/DEPLOY_GUIDE.md)
- [构建与发布](docs/BUILD_AND_RELEASE.md) · [内容管线](docs/CONTENT_PIPELINE.md) · [依赖与许可证清单](docs/DEPENDENCIES.md)
- [安全说明](SECURITY.md) · [第三方声明](THIRD_PARTY_NOTICES.md)

### 安全提醒

- 验证码、长 key、中转票据（`PGR1.…`）、`agentKey`、`phoneKey` 都是敏感凭据。不要把验证码、票据、token 或真实凭据截图发到公开 Issue/Discussion 或第三方。
- 本地（WLAN）连接是同一局域网内的明文 HTTP，仅建议在自己信任的 Wi-Fi 上开启；不用时请关闭连接。
- 远程访问默认关闭，且要求公网入口为 HTTPS/WSS 443。托管隧道或中转的运营方/部署环境可能看到经其转发的 API 流量，请只使用你信任的服务；参考中转的 TLS 在部署平台/反向代理终止。
- 正式 APK 的签名私钥与密码不在此仓库中。**不要**在 Issue 中提交任何 keystore、签名属性、密码、token 或含它们的日志/截图。

## 从源码构建

### 环境

- Android SDK Platform 36 与 Build-Tools（`compileSdk`/`targetSdk` 36，`minSdk` 28）。
- JDK 21（项目字节码目标 Java 17）；Gradle 使用仓库自带的 Wrapper `8.13`。
- 配置 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 指向 Android SDK；Windows 使用 `gradlew.bat` 或在 Git Bash 中执行。

```bash
./gradlew --no-daemon :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（**仅用于本地开发**；debug 清单包含本地明文调试、大堆与调试探针等开发配置，不要作为正式发布包分发）。

### 构建自己的签名 Release

仓库不包含正式签名密钥。`app/build.gradle.kts` 从**仓库外**的 properties 文件读取签名配置；缺少时 release 任务会提前失败，不会静默产出未签名包：

```properties
# /absolute/path/outside/repo/release-signing.properties
storeFile=/absolute/path/outside/repo/your-release.p12
storePassword=<your-store-password>
keyAlias=<your-key-alias>
keyPassword=<your-key-password>
```

```bash
./gradlew --no-daemon :app:assembleRelease \
  -PpgReleaseSigningProperties=/absolute/path/outside/repo/release-signing.properties
# 或设置环境变量 PG_RELEASE_SIGNING_PROPERTIES
```

release 启用 R8 与资源收缩（规则见 `app/proguard-rules.pro`），产物位于 `app/build/outputs/apk/release/app-release.apk`。请自行安全备份密钥；使用自己的密钥签出的包与上方正式 Release 签名不同，不能覆盖安装。详见 [docs/BUILD_AND_RELEASE.md](docs/BUILD_AND_RELEASE.md)。

### 参考中转

需要 Node.js 18+：

```bash
cd relay-reference/node-relay
npm ci --omit=dev
# 配置 PUBLIC_BASE_URL 等环境变量后启动：npm start
```

部署与安全说明见 [relay-reference/DEPLOY_GUIDE.md](relay-reference/DEPLOY_GUIDE.md) 与 [relay-reference/node-relay/README.md](relay-reference/node-relay/README.md)。

## 仓库内容

| 路径 | 内容 |
| --- | --- |
| `app/src/main/java/com/aiplayground/host/` | Android 宿主：API、运行时会话、WebView 隔离与 JS Bridge、工作区、提示词、设置、连接与中转、调试探针 |
| `app/src/main/assets/` | 打包的内容、离线共享库与随 APK 提供的手册/指南 |
| `docs/` | API 契约、协议、构建与发布、内容管线、依赖、JSON Schema 与截图 |
| `relay-reference/` | 可自部署的参考中转与部署指南 |
| `dist/` | 正式签名 APK（与 GitHub Release 资产相同） |
| `gradle/` | Gradle Wrapper 与版本目录 |

公开仓库仅包含应用源码、技术文档、参考中转与最终发布文件。

## 许可证与第三方声明

- 本项目原创代码与文档以 **Apache License 2.0** 发布，见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。
- 第三方依赖、离线共享库（three.js、Rapier3D 等）与参考中转依赖的许可证/用途见 [docs/DEPENDENCIES.md](docs/DEPENDENCIES.md) 与 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)；资产目录中的 `LICENSE` 文件随对应库保留。
- 项目名称与第三方产品名称、商标归各自所有者所有；AI Playground 与 WorkBuddy、腾讯、Google 等第三方无隶属或背书关系。
- 欢迎通过 Issue 反馈问题或建议。提交 Issue 前请移除验证码、长 key、票据、公网地址中的敏感查询参数、设备标识与个人路径；安全问题请避免公开披露可利用细节和真实凭据（见 [SECURITY.md](SECURITY.md)）。
