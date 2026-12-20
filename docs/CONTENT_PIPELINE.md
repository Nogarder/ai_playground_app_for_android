# 内容流水线

更新日期：2026-12-18。Scope：Bootstrap、Manual/主题、文件指南与内容一致性检查。实现位于 `app/build.gradle.kts` 的 `GenerateHostContentTask` 与 `app/src/main/content/`。

## 单一事实来源

| 内容 | 源文件 | 生成资源 |
| --- | --- | --- |
| Bootstrap / 连接引导 | `app/src/main/content/bootstrap.md` | `content/bootstrap.md` |
| 文件 API / L1 编辑指南 | `app/src/main/content/file-guide.md` | `content/file-guide.md`、`content/topics/api-files.md` |
| Manual quickstart / userGuide / agentGuide | `quickstart.md`、`user-guide.md`、`agent-guide.md` | `content/manual.json` 内字段与同名 `.md` |
| 17 个主题 | `topics.tsv` + `topics/<id>.md`（`/` 换成 `-`） | `content/topics/*.md`、`content/manual.json.topics` |
| 版本/路径/工具数量 | `ApiContract.kt`（API/SDK/Manual/Contract/ToolSpec 版本）、`ApiRegistry.kt`（工具数量）、`assets/libraries/manifest.json`（Three.js/Rapier3D 版本） | 注入到 Markdown 占位符与 `manual.json`/`manifest.json` |
| Tool Spec | `ApiRegistry.tools` + `ToolSpec.build()` | `GET /api/v1/agent-tools`（动态前台注解） |
| 中转部署提示词 | `relay-reference/DEPLOY_PROMPT.md`（**仅给执行部署的 Agent**的任务说明，内含参考 `server.js` 源码；用户指南另见未打包的 `relay-reference/DEPLOY_GUIDE.md`） | `app/build/generated/pg-content/content/relay-deploy-prompt.md`（连接页“复制中转部署提示词”，不得夹带用户操作说明） |
| 连接口令 | `ConnectionPromptBuilder` | 剪贴板/界面复制文本 |

版本占位符仅在源文件与流水线中出现：`{{API_VERSION}}`、`{{SDK_VERSION}}`、`{{MANUAL_VERSION}}`、`{{CONTRACT_VERSION}}`、`{{TOOL_SPEC_VERSION}}`、`{{TOOL_COUNT}}`、`{{THREE_VERSION}}`、`{{RAPIER_VERSION}}`。修改版本只改 `ApiContract.kt` 或共享库清单，避免多处手动同步。

## 构建期行为

`generateHostContent` 任务在 `preBuild` 与 Java 资源处理前运行，执行：

1. 读取 `app/src/main/content/` 必需文件并解析 17 个主题（顺序固定，id 唯一）；
2. 从 `ApiContract.kt` 解析版本，从 `ApiRegistry.kt` 统计工具数（必须为 34），从共享库清单读取 Three.js/Rapier3D 版本；复制 `relay-reference/DEPLOY_PROMPT.md`（纯 Agent 部署任务）为 `content/relay-deploy-prompt.md`；用户说明在 `relay-reference/DEPLOY_GUIDE.md`，不进入复制内容；
3. 将 `{{...}}` 占位符替换为真实版本/数量/库版本；未知占位符使构建失败；
4. 为每个主题追加版本与有效内链页脚（指向 `/api/v1/manual`、`/api/v1/manual/topics`、`/api/v1/file-guide`）；
5. 校验 Markdown：代码围栏成对、表格分隔行合法且每行单元格数一致、链接目标有效（相对文件存在、API 路径在 `docs/API_CONTRACT.md` 中存在）、无残留占位符；
6. 校验敏感信息：拒绝真实长度形态的 `pgk_` 长 key、`PGT1.`/`PGR1.` 长票据、`ph_` 手机标识、私钥标记、SSH/AWS 密钥及 `password`/`secret` 赋值；
7. 生成 `content/manual.json` 与 `content/manifest.json`（版本、工具数、库版本、每个生成文件（含 `content/relay-deploy-prompt.md`）的字节数与 SHA-256）；
8. 输出到 `app/build/generated/pg-content/content/` 并作为主 Java 资源打入 APK（`content/...`，不进入 `assets` 公共静态目录）。

`DefaultContentProvider` 只从 classpath 读取生成资源，不内嵌文档正文；`/api/v1/manual`、`/api/v1/bootstrap`、`/api/v1/file-guide`、`/api/v1/manual/topics/{id}`、握手响应中的 `manual` 使用同一份生成内容。`manual.version` 必须等于 `ApiContract.MANUAL_VERSION`，否则加载失败。

## 离线生成与检查

```bash
# 只生成内容（不依赖网络）
./gradlew :app:generateHostContent
# 校验生成清单与 APK 内资源
./gradlew :app:assembleDebug
# 查看生成清单（版本、文件哈希）
cat app/build/generated/pg-content/content/manifest.json
# APK 中的 content/... 条目（Windows 可用 JDK jar）
jar tf app/build/outputs/apk/debug/app-debug.apk | grep '^content/'
```

构建产物中，`content/manifest.json` 记录内容版本、API/SDK/契约/ToolSpec 版本、工具数、库版本与文件 SHA-256；无需联网即可核对生成资源与版本一致性。

## 负向检查（构建必须失败）

可用临时源目录进行负向检查，不会改动正式内容：

```bash
./gradlew :app:generateHostContent \
  -PpgContentSourceDir=/tmp/bad-content \
  -PpgContentOutputDir=/tmp/bad-out
```

内容校验会拦截以下情形：未知占位符、真实长度形态的长 key、断链、表格单元格数不一致、不平衡代码围栏。

## 维护规则

- 新增/调整主题：更新 `topics.tsv` 与 `topics/<id>.md`；流水线会检查 17 项固定主题集合是否与主题索引一致。
- 修改 API 版本/SDK/Manual 版本或共享库版本：只改 `ApiContract.kt` 或 `assets/libraries/manifest.json`，由构建注入并校验。
- 修改 Tool Spec 工具/路径：同步 `ApiRegistry.kt` 与 `docs/API_CONTRACT.md`；修改后应核对注册表与路由一致，并确认 `agentGuide` 覆盖全部 canonical 工具名。
- 敏感信息、真实长 key、验证码/票据不得写入内容源；需要展示格式时使用 `pgk_`、`PGT1.<Base64URL>` 等占位写法。
