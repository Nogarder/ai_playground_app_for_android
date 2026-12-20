# 限额

所有限额以宿主当前构建与 `GET /api/v1/info.limits` 为准；超限返回对应错误且不产生部分修改。

## 请求与文件

| 项目 | 限制 | 超限错误 |
| --- | --- | --- |
| 普通 JSON 请求体 | 1,048,576 字节（1 MiB） | 413 `request_too_large` |
| `POST /files/write` JSON+Base64 请求体 | 45,088,768 字节（约 43 MiB） | 413 `request_too_large` |
| 原始文件上传 / 解码后单文件 | 33,554,432 字节（32 MiB） | 413 `file_too_large` |
| 单个应用总容量 | 209,715,200 字节（200 MiB） | 409 `quota_exceeded` |
| 整个工作区总容量 | 1,073,741,824 字节（1 GiB） | 409 `quota_exceeded` |
| 文件路径 | 最长 1024 UTF-8 字节；单段最长 255 字节 | 400 `path_invalid` |
| 应用名称 | 去除首尾空白后 1–32 个 Unicode 码点 | 400 `bad_request` |
| 应用 ID | 小写 DNS 标签风格，2–32 字符 | 400/404 相关错误 |

## 查询与请求参数

| 接口/参数 | 范围 | 默认 |
| --- | --- | --- |
| `waitForForegroundMs`（查询参数） | 0–30000 整数；实际值取请求与设置上限的较小值；run/reload/screenshot/eval/perf 均通过查询参数传入，不在 JSON 体 | 设置值（默认 15000） |
| `GET .../files/content` 的 `offset` | ≥ 0 | 0 |
| `GET .../files/content` 的 `limit` | ≥ 1；空文件返回空字节 | 到文件末尾 |
| `GET .../logs` 的 `after` | ≥ 0 | 0 |
| `GET .../logs` 的 `limit` | 1–500 | 200 |
| `GET .../screenshot` 的 `format` | `jpeg` / `png` | `jpeg` |
| `GET .../screenshot` 的 `quality` | 60–95 整数（PNG 忽略） | 80 |
| `GET .../screenshot` 的 `maxSide` | 320–4096 整数；只缩小不放大 | 1280 |
| `POST .../eval` 的 `timeoutMs` | 200–10000 整数 | 2000 |
| `GET .../perf` 的 `seconds` | 1–5 整数 | 2 |

未知查询参数、重复查询参数、非法百分号编码、未知 JSON 字段、字段类型错误均返回 400 `bad_request`（`details.parameter` 或 `details.field` 指出位置）。

## 运行时与日志

| 项目 | 限制 |
| --- | --- |
| 活动应用会话 | 同一时刻仅 1 个 |
| 会话日志缓冲 | 每会话最多 1000 条；单条文本/参数序列化上限 8 KiB；约 200 条/秒，超出丢弃并汇总 `dropped` |
| `eval_js` 结果 | 超大结果截断并标记 `truncated`；不可 JSON 序列化时返回字符串预览并标记 `unserializable` |
| 截图 | 输出最长边不超过 `maxSide`；只抓当前可见 WebView，不返回旧会话截图 |
| 备注 | 日志不是审计/凭据通道；不要用日志保存长 key、验证码或票据 |

## 连接与握手

| 项目 | 默认/范围 |
| --- | --- |
| 本地端口 | 默认 8765；1024–65535 |
| 验证码 | 6 位数字，在 10 分钟握手窗口内有效（相对窗口打开时间计算；重新生成会换新码） |
| 握手窗口 | 10 分钟；最多 5 次校验失败；成功率先后窗口关闭 |
| 握手限速 | 约 20 次/10 秒，超限 429 `too_many_requests`（附 `Retry-After`） |
| 单客户端 | 同一时刻仅 1 个长 key |
| 空闲自动关闭 | 默认关闭；开启后阈值 30–1440 分钟 |
