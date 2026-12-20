# 构建与发布

本文说明 AI Playground 的 Android 构建、签名 Release 构建与产物校验方法。当前版本为 `2.10.0`（`versionCode 14`）。

## 构建身份

- `applicationId` / `namespace`：`com.aiplayground.host`
- `versionName`：`2.10.0`；`versionCode`：`14`
- `minSdk` 28（Android 8.0+）；`compileSdk` / `targetSdk` 36
- Java/Kotlin 字节码目标：17

## 环境要求

- JDK 21（构建用；字节码目标 17）
- Android SDK Platform 36 与 Build-Tools
- Gradle 使用仓库自带的 Wrapper `8.13`，无需单独安装 Gradle
- 设置 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 指向 Android SDK。Linux/macOS 使用 `./gradlew`；Windows 使用 `gradlew.bat` 或在 Git Bash 中执行。

## Debug 构建

```bash
./gradlew --no-daemon :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

Debug 构建包含仅用于本地开发的清单覆盖（本地明文调试、`largeHeap` 与调试探针入口），**不可作为正式发布包分发**。Debug 与 Release 使用不同签名，不能互相覆盖；卸载会清除应用数据。

## 凭据与安全边界

- 不要提交签名密钥、签名属性、`local.properties`、token、验证码、长 key 或中转票据；`.gitignore` 已排除常见密钥与本地配置。
- 生产代码不应记录验证码、长 key、票据、明文凭据或完整请求体。
- Release 必须保持非调试和最小导出面：`usesCleartextTraffic=false`、`allowBackup=false`、无 `debuggable=true`/`largeHeap=true`；仅启动 Activity 对外导出，探针、运行时 Activity、服务、FileProvider 与初始化 Provider 不导出。AndroidX 自带的 `ProfileInstallReceiver` 由 `android.permission.DUMP` 保护。
- 对外远程入口必须使用 HTTPS/WSS 443；本地 WLAN 连接使用明文 HTTP，仅应存在于可信局域网。

## 构建自己的签名 Release

本仓库不包含正式发布签名密钥或签名属性。Release 构建从**仓库外的本地文件**读取签名配置；未提供时 release 任务会提前失败，不会静默产出未签名包。

签名属性文件示例（请保存到仓库目录之外，并设置仅本机账户可读权限）：

```properties
storeFile=/absolute/path/outside/repo/your-release.p12
storePassword=<your-store-password>
keyAlias=<your-key-alias>
keyPassword=<your-key-password>
```

生成密钥库可使用 JDK 自带 `keytool`（会交互式提示密码；密钥库与密码需离线备份）：

```bash
keytool -genkeypair -v -storetype PKCS12 -keystore /absolute/path/outside/repo/your-release.p12 \
  -alias your-key-alias -keyalg RSA -keysize 4096 -validity 10000
```

构建：

```bash
./gradlew --no-daemon :app:assembleRelease \
  -PpgReleaseSigningProperties=/absolute/path/outside/repo/release-signing.properties
# 也可设置环境变量 PG_RELEASE_SIGNING_PROPERTIES 指向同一文件
```

产物：`app/build/outputs/apk/release/app-release.apk`。

- 属性键：`storeFile`、`storePassword`、`keyAlias`、`keyPassword`。
- 如果丢失自己的签名密钥，已安装用户无法通过相同签名的覆盖升级；不要将密码/密钥提交到 Git、Issue 或 Release。
- 使用自己的密钥签出的 APK 与官方 Release 签名不同，包名相同也不能直接覆盖安装。

## R8 代码收缩与资源收缩

Release 构建启用：

- `isMinifyEnabled = true`（R8 代码收缩与优化）
- `isShrinkResources = true`（资源收缩）
- `getDefaultProguardFile("proguard-android-optimize.txt")` + `app/proguard-rules.pro`

`app/proguard-rules.pro` 保留 JSch/JZlib 与 BouncyCastle 中按类名或反射解析的实现、Kotlin 序列化器/Companion 形状，并仅抑制 Android 上未打包的已知可选依赖（JNA/Pageant、Log4j2、Kerberos GSS、junixsocket、Ktor IDE 检测、LDAP `javax.naming`）。不要用全应用 `-keep` 关闭收缩来掩盖缺失规则。

R8 映射输出位于 `app/build/outputs/mapping/release/mapping.txt`。发布后如需还原混淆堆栈，请妥善保管该版本映射文件（不要与签名密钥混淆，也无需提交到 Git）。

## 产物校验

```bash
# 校验签名方案与证书
apksigner verify --verbose --print-certs app/build/outputs/apk/release/app-release.apk

# 检查包名、版本与清单边界
aapt2 dump badging app/build/outputs/apk/release/app-release.apk
aapt2 dump xmltree --file AndroidManifest.xml app/build/outputs/apk/release/app-release.apk

# 记录发布文件哈希
sha256sum app/build/outputs/apk/release/app-release.apk
```

发布文件与校验：

- 为交付文件生成 SHA-256 校验文件，并核对 Release 下载资产的哈希与签名证书。
- 不把 debug APK、签名材料或内部记录随正式 Release 分发。
- 更新版本时先升级 `versionName`/`versionCode` 与相关文档版本，并保持签名密钥不变以支持覆盖升级。

当前公开的 `2.10.0` 正式 APK（`dist/ai-playground-2.10.0-release.apk` 与 GitHub Release 资产）：

- 大小：15,228,359 字节
- SHA-256：`785b67cfbba8f4d15af2e35af0a877ee9fcf28a1bbb8705063d81d6ec15e7fda`
- APK Signature Scheme v2；RSA 4096；证书 SHA-256：`A7:AC:0F:87:02:6C:CD:3F:0D:82:D1:4D:89:83:BB:F9:B3:F7:CE:73:C9:FA:10:E1:90:B2:8A:BA:C8:AD:E0:D5`

## 相关文档

- [HTTP API 契约](API_CONTRACT.md) · [JSON Schema](schemas/phase1-api.schema.json)
- [中转协议](RELAY_PROTOCOL_V1.md) · [内容管线](CONTENT_PIPELINE.md) · [依赖与许可证清单](DEPENDENCIES.md)
- 仓库根目录 `README.md`、`SECURITY.md`、`NOTICE`、`THIRD_PARTY_NOTICES.md`
