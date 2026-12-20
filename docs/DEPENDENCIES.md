# AI Playground 依赖与许可证清单

更新日期：2026-12-18。范围：Android 宿主应用 `app/` 与仓库内参考 Node 中转。新增第三方依赖前必须核对许可证与体积；未经评估不引入新的外部托管服务。

## 构建工具链

| 工具 | 版本 | 许可证 |
| --- | --- | --- |
| JDK | 21（构建用；字节码目标 Java 17） | GPLv2 with Classpath Exception |
| Gradle | 8.13 | Apache-2.0 |
| Android Gradle Plugin | 8.13.2 | Apache-2.0 |
| Kotlin | 2.2.21 | Apache-2.0 |
| Android SDK Platform / Build-Tools | 36 | Android SDK License |

## Android 直接依赖

| 依赖 | 版本 | 用途 | 许可证 |
| --- | --- | --- | --- |
| AndroidX Compose BOM | 2025.12.00 | Compose 版本对齐 | Apache-2.0 |
| androidx.compose.ui / ui-graphics / material3 / activity-compose | 随 BOM / 1.12.4 | 生产 UI 基座 | Apache-2.0 |
| androidx.core:core-ktx | 1.16.0 | Android 兼容辅助 | Apache-2.0 |
| androidx.webkit:webkit | 1.18.0 | 虚拟源、按应用 Profile、WebMessageListener | Apache-2.0 |
| kotlinx-coroutines-android | 1.10.2 | 协程与主线程调度 | Apache-2.0 |
| kotlinx-serialization-json | 1.9.0 | API JSON 序列化 | Apache-2.0 |
| io.ktor:ktor-server-core / ktor-server-cio | 3.3.3 | 本地 HTTP 服务 | Apache-2.0 |
| io.ktor:ktor-client-core / ktor-client-cio / ktor-client-websockets | 3.3.3 | 中转客户端 | Apache-2.0 |
| com.github.mwiede:jsch | 2.28.9 | 公网 SSH 隧道客户端 | Revised BSD（POM 声明）及捆绑第三方声明 |
| org.bouncycastle:bcprov-jdk18on | 1.87 | JSch Ed25519 主机密钥验签所需的 BouncyCastle 加密实现 | MIT 风格 Bouncy Castle Licence |

## 应用离线共享库（随 APK 打包）

| 共享库 | 版本 | 用途 | 许可证 | 打包路径 |
| --- | --- | --- | --- | --- |
| three.js | 0.187.0 | `physics-3d` 模板与 WebGL 应用基线渲染库 | MIT（`three/0.187.0/LICENSE`） | `app/src/main/assets/libraries/three/0.187.0/`（`three.module.js`、`three.core.js`、`LICENSE`，约 1.9 MiB） |
| Rapier3D（compat） | 0.21.0 | `physics-3d` 模板离线刚体物理（WASM 内嵌于 JS 模块） | Apache-2.0（`rapier3d-compat/0.21.0/LICENSE`） | `app/src/main/assets/libraries/rapier3d-compat/0.21.0/`（`rapier.mjs`、`LICENSE`，约 4.0 MiB） |

- 版本清单：`app/src/main/assets/libraries/manifest.json`（名称、版本、许可证、文件列表）。
- 应用通过虚拟源只读路径 `/__pg__/libs/<name>/<version>/<path>` 加载；不复制进应用工作区、不依赖 CDN。升级库版本须同步更新模板、手册与许可证清单。

## 仓库内参考工件（不进入 Android 发行包）

| 工件 | 版本 | 许可证 |
| --- | --- | --- |
| `relay-reference/node-relay` 参考中转代码 | 0.1.0（Node.js 18+） | 项目内文件 |
| `ws`（参考中转依赖） | 8.23.3 | MIT |

## 说明

- 传递依赖随上述直接依赖版本解析；发布前需再次核对其许可证/声明文件（尤其 BouncyCastle 的 MIT 风格声明与 JSch 的 Revised BSD）。许可证全文链接以各依赖 POM/上游仓库为准。
- 仅 debug 构建使用 Compose 预览与调试依赖；发布构建不得包含 debug 导出组件或明文网络例外（参见 `docs/BUILD_AND_RELEASE.md`）。
- JSch/BouncyCastle/中转客户端用于远程访问路径并随应用打包；升级依赖时请同步评估许可证与 APK 体积。
