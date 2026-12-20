# 文件 API 与 L1 编辑指南

本指南面向**没有 shell、curl 或本地文件编辑能力**的 L1 Agent，也适用于任何希望通过纯 HTTP 维护应用文件的客户端。所有路径都相对于 `GET /api/v1/apps/{appId}/files` 所管理的应用私有目录。

先决条件：按 [Bootstrap](/api/v1/bootstrap) 完成握手并持有当前连接的 `Authorization: Bearer <token>`。下面的示例都假设 `<base>` 是可达手机地址，`<appId>` 是应用 id。

## 0. 基本约定

- 请求头需要 `Authorization: Bearer <token>`；除 bootstrap/file-guide/handshake 外不要省略。
- 文件路径通过查询参数 `path=`、请求体字段 `path` 或 move/copy 的 `from`/`to` 传递；按 URL 规则百分号编码。查询参数里的 `+` 表示字面加号，空格使用 `%20`。
- 路径使用 POSIX 风格相对路径（如 `src/main.js`），不能以 `/` 开头，不能包含空段、`.`、`..`、反斜杠、控制字符或 NUL；单段 ≤255 UTF-8 字节，整条路径 ≤1024 UTF-8 字节。
- 写请求可带条件字段 `expectedRevision`（整数）和/或 `expectedSha256`（64 位十六进制）。条件不符返回 409，不会写入。**条件冲突时先重新读取/`stat` 获取最新 revision 与 sha256，再决定重试。**
- 每次成功修改都会让应用 `revision +1`（即使写入相同字节）；2xx 响应返回更新后的文件元数据。`mkdir` 已存在目录、`move/copy` 的 `from == to` 是无副作用 no-op，不增加 revision。
- `app.json` 受严格保护：不能删除、不能作为 move 的源；写入（PUT/write/patch/move/copy 目标）会严格校验清单，非法时返回 422 且旧文件不变。不要把 `app.json` 当普通 JSON 随意改。
- 所有错误返回 `error{code,message,hint,details}`；`details.path`/`details.reason` 能帮助定位。常见错误：`file_not_found`、`file_conflict`、`patch_conflict`、`file_exists`、`directory_not_empty`、`manifest_invalid`、`entry_missing`、`file_too_large`/`request_too_large`、`encoding_invalid`。

## 1. 发现应用与文件

| 工具名 | 方法与路径 | 说明 |
| --- | --- | --- |
| `list_apps` | `GET /api/v1/apps` | 返回应用摘要数组（按 `updatedAt` 降序、id 升序） |
| `create_app` | `POST /api/v1/apps` | 请求体 `{"name":"...","template":"blank"}`；返回 201 AppDetail |
| `get_app` | `GET /api/v1/apps/{appId}` | 返回清单、修订号、容量、时间；损坏清单返回 422 |
| `list_files` | `GET /api/v1/apps/{appId}/files?path=&recursive=` | 列出目录条目；`recursive=true` 返回全部后代 |
| `stat_file` | `GET /api/v1/apps/{appId}/files/stat?path=` | 获取类型、大小、修改时间、revision、sha256 |

L1 做法：`GET /api/v1/templates` 确认模板，`POST /api/v1/apps` 创建应用（或 `list_apps` 选择已有应用），然后 `list_files?recursive=true` 看全貌。新应用的默认入口是 `index.html`（模板 `blank`/`sensor`/`camera`/`physics-3d`/`audio`）。

## 2. 读取内容

```http
GET <base>/api/v1/apps/<appId>/files/content?path=index.html
Authorization: Bearer <token>
```

成功返回原始字节，`Content-Type` 按扩展名设置（HTML/CSS/JS/JSON/SVG/PNG/JPEG/WebP/GIF/WASM/文本/音频/字体等），并带 `ETag: "<sha256>"` 与 `X-PG-Revision: <revision>`。大文件读取可用 `offset`（≥0）和 `limit`（≥1）分段；返回的 ETag 仍对应完整文件 sha256，`stat` 中的 sha256 可用于后续条件写入。二进制文件（图片/音频/WASM）也能直接通过该接口读取字节；若工具只显示文本，请依赖 `stat` 与字节长度，不要臆测内容。

JSON 封装写法（L1 只支持 JSON 工具时，可用 `read_file` 工具或对 content 发 GET 后解析文本；如果工具只能发 JSON，请优先使用 `write_file_base64`/`patch_file`，它们接受 JSON 请求体。`write_file` 对应原始字节 `PUT /files/content`，仅在能发送原始请求体时使用，不要把 JSON 发给 PUT）：

```http
POST <base>/api/v1/apps/<appId>/files/patch
Content-Type: application/json
Authorization: Bearer <token>

{"path":"src/app.js","oldText":"const value = 1;","newText":"const value = 2;","replaceAll":false,"expectedSha256":"<64位十六进制>"}
```

## 3. 写入与编辑

### 3.1 JSON+Base64 整文件写入（最通用）

`POST /api/v1/apps/{appId}/files/write`（工具名 `write_file_base64`；L1 通常没有原始字节请求体能力，用本接口）：

```json
{"path":"src/app.js","contentBase64":"Y29uc29sZS5sb2coImhpIik7","createParents":true,"expectedSha256":"<可选>","expectedRevision":123}
```

- `contentBase64` 是**标准 Base64**（带 `=` 填充；不接受 URL-safe 变体或空白）。空文件可用空字符串。
- 字段：`path` 必填；`contentBase64` 必填；`createParents` 默认 `true`（缺失的父目录会自动创建，除非设为 `false`，此时父目录缺失返回 404 `file_not_found`）；`expectedRevision`/`expectedSha256` 可选条件。
- 普通 JSON 请求体上限 1 MiB；`write` 的 JSON+Base64 上限约 43 MiB（对应 32 MiB 原始文件）。超过单文件/配额限制返回 413/409，不会留下部分文件。
- 原始字节 PUT 形式（工具名 `write_file`，需要能发送原始请求体）：`PUT /api/v1/apps/{appId}/files/content?path=src/app.js`，请求体就是文件字节，可带 `createParents`、`expectedSha256`、`expectedRevision` 查询参数；不要把它误发成 JSON。

### 3.2 patch：小改动优先

`POST /api/v1/apps/{appId}/files/patch`（工具名 `patch_file`）：

```json
{"path":"src/app.js","oldText":"const value = 1;","newText":"const value = 2;","replaceAll":false,"expectedSha256":"<可选>","expectedRevision":123}
```

- `oldText` 必须非空；默认必须**恰好出现一次**；`replaceAll=true` 时替换所有非重叠匹配。
- 0 次匹配返回 409 `patch_conflict`（`details.reason="old_text_not_found"`）；多处匹配且未开启 `replaceAll` 返回 `old_text_multiple_matches`；条件不符返回 `revision_mismatch`/`sha256_mismatch`；`details.matches` 给出匹配次数。
- 文件不是合法 UTF-8 时返回 422 `encoding_invalid`；patch 只适合文本文件，二进制请用整文件写入。
- 响应为更新后的元数据加上 `replacedCount`。成功修改后 revision 加 1；即使替换后文本长度不变也会增加。

### 3.3 目录与其他操作

| 工具名 | 方法与路径 | JSON 请求体 |
| --- | --- | --- |
| `make_directory` | `POST /api/v1/apps/{appId}/files/mkdir` | `{"path":"assets/icons","expectedRevision":123}`（可选条件） |
| `move_file` | `POST /api/v1/apps/{appId}/files/move` | `{"from":"src/a.js","to":"src/b.js","overwrite":false,"expectedRevision":123,"expectedSha256":"<可选>"}` |
| `copy_file` | `POST /api/v1/apps/{appId}/files/copy` | `{"from":"src","to":"src-copy","recursive":true,"overwrite":false}` |
| `delete_file`（工具名 `delete_file`） | `DELETE /api/v1/apps/{appId}/files?path=...&recursive=...` | 无请求体；工具名 `delete_file` |

- `move`/`copy` 的 `from` 缺失返回 404；`app.json` 不能作为 move 的源；`to` 为 `app.json` 必须通过清单校验且是普通文件。
- 目标已存在且未设 `overwrite=true` 返回 409 `file_exists`；`overwrite=true` 只允许普通文件覆盖普通文件，目录覆盖不支持。目标类型不匹配返回 `file_conflict`。
- 移动/复制目录到自身内部返回 400 `path_invalid`；复制非空目录必须 `recursive=true`，否则 400 `bad_request`；删除非空目录未设 `recursive=true` 返回 409 `directory_not_empty`。
- 删除目录若设 `recursive=true`，`details` 的响应包含 `deletedEntries`；`app.json` 受保护不可删除。

## 4. 条件写入与冲突重试

1. 写前通过 `stat` 或读取响应头取得 `revision` 与 `sha256`。
2. 下一次写入带 `expectedRevision`（推荐）或 `expectedSha256`。若返回 409 `file_conflict`，`details.reason` 为 `revision_mismatch` 或 `sha256_mismatch`，并返回当前 `revision`/`sha256`。
3. 重新读取文件确认没有覆盖他人的修改，再基于最新内容重试；不要盲目把条件去掉后直接覆盖。
4. `patch_conflict` 时重新读取文件，保证 `oldText` 唯一且精确匹配；必要时缩小上下文或使用 `replaceAll`。
5. HTTP 4xx/5xx 都不代表写入成功；只有 2xx 才更新你的本地 revision 认知。

## 5. 清单与入口

- `GET /api/v1/apps/{appId}` 返回 422 `manifest_invalid` 时，先 `list_files` 确认 `app.json` 状态；重写时保持 `id` 不变，只允许字段 `schema`、`id`、`name`、`description`、`category`、`tags`、`icon`、`entry`、`permissions`、`orientation`、`keepAwake`。
- 创建应用时请在 `app.json` 中提供默认说明 `description`（1–2 句中文，≤160 码点）、分类 `category`（≤24 码点）、标签 `tags`（1–4 个中文短标签，每个 ≤24 码点，最多 8 个，不重复）和 PNG 缩略图 `icon.png`（方形，建议 96×96–256×256，≤512 KiB）；模板会自带默认说明/分类/标签和 `icon.png`，可直接替换图标文件或改写 `icon` 路径。启动器卡片与详情页显示说明/缩略图/分类/标签并支持用户筛选。
- `run_app`/`reload_app` 前入口文件必须存在，否则 422 `entry_missing`；入口缺失不会进入 loading 状态。创建或修复入口后重新运行。
- `app.json` 更新成功会同步反映到 `GET /api/v1/apps` 的摘要、启动器和能力授权页面（名称、说明、缩略图路径/能力图标）。

## 5.1 文件名搜索（契约 2.0.0 起）

`GET /api/v1/apps/{appId}/files/search?query=notes`（`search_files`）按文件名做不区分大小写子串搜索，只返回普通文件、最多 100 项，按相对路径排序；不搜索目录名或文件内容。`query` 必须为非空（去除首尾空白后 1–128 字符），结果 `matches[]` 与文件列表的 `FileEntry` 形状一致（包含 `path`、`sha256` 等）。找不到时返回 `matches=[]`，不会修改文件。文件被修改/删除前后仍可用快照和 `restore_snapshot` 恢复代码；回收站用于删除应用后的 7 天恢复，不适用于单个文件。

## 6. 限额速查

| 项目 | 限制 |
| --- | --- |
| 普通 JSON 请求体 | 1 MiB |
| write JSON+Base64 请求体 | 约 43 MiB |
| 原始文件 / 解码后单文件 | 32 MiB |
| 单应用容量 | 200 MiB |
| 工作区总容量 | 1 GiB |
| 路径 | 总长 1024 UTF-8 字节；单段 255 字节 |
| 文本 patch | UTF-8 文件；`oldText` 非空且默认唯一匹配 |

更完整字段与示例见 `limits`、`errors` 主题和 `/api/v1/agent-tools`。写完后按 [Bootstrap](/api/v1/bootstrap) 流程 `run_app`，用日志与截图确认结果。
