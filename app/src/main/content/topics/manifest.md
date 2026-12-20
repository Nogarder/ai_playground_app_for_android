# 应用清单 `app.json`

`app.json` 位于每个应用目录根部，是严格 JSON 对象。只能在应用根目录修改入口等元数据，不能删除或通过 move 移走 `app.json`。

## 字段

| 字段 | 类型 | 必填 | 默认 | 规则 |
| --- | --- | --- | --- | --- |
| `schema` | integer | 是 | 无 | 必须为 `1`，不接受字符串 `"1"` |
| `id` | string | 是 | 无 | 必须等于宿主分配的 `appId`，应用创建后不可修改 |
| `name` | string | 是 | 无 | 1–32 个 Unicode 码点，不允许首尾空白或控制字符 |
| `description` | string | 否 | 无 | 默认应用说明，去除首尾空白后最多 160 个 Unicode 码点；空值视为未设置；不得含控制字符。启动器卡片和详情页显示；模板创建时自动写入模板说明，Agent 应改为应用专属的 1–2 句中文说明 |
| `category` | string 或 null | 否 | 无 | 默认分类，去除首尾空白后最多 24 个 Unicode 码点；空值视为未设置；不得含控制字符。启动器按分类筛选；模板创建时写入模板默认分类，Agent 应按实际应用改写 |
| `tags` | array<string> | 否 | `[]` | 默认标签，最多 8 个；每个去除首尾空白后 1–24 个 Unicode 码点；不得为空、不得重复、不得含控制字符。启动器卡片展示并可按标签筛选；Agent 建议写 1–4 个简短中文标签 |
| `icon` | string | 否 | 无 | 应用内相对路径；仅 `.svg`/`.png` 生效；无效或未知类型回退为占位图标 |
| `entry` | string | 是 | 无 | 非空、合法的应用内相对路径；`run`/`reload` 时才检查文件存在 |
| `permissions` | array | 否 | `[]` | 仅允许 `motion`、`haptics`、`network`、`camera`、`microphone`、`location`，不得重复 |
| `orientation` | string | 否 | `any` | `any` / `portrait` / `landscape` |
| `keepAwake` | boolean | 否 | `false` | 应用在前台时保持屏幕常亮 |

未知字段、错误类型、非法名称、重复或未知能力、非法入口路径都会返回 422 `manifest_invalid`（或 `manifest_id_immutable`），旧文件保持不变。错误 `details` 包含 `appId`、`path: "app.json"`、具体 `field`/`reason`。

## 示例

```json
{
  "schema": 1,
  "id": "gravity-7k2m",
  "name": "重力沙盒",
  "description": "拖拽方块体验重力与碰撞的 3D 物理小应用",
  "category": "游戏",
  "tags": ["3D", "物理"],
  "icon": "icon.png",
  "entry": "index.html",
  "permissions": ["motion", "haptics"],
  "orientation": "any",
  "keepAwake": true
}
```

## 修复规范

- 读取 `GET /api/v1/apps/{appId}` 返回 422 时，先读取文件列表或 `stat` 确认 `app.json` 存在，再用 `write`/`patch` 重写完整合法 JSON。
- 不要修改 `id`；如果应用目录已损坏且无法确定原 ID，请读取 `GET /api/v1/apps` 或使用 `GET /api/v1/info` 核对当前应用。
- 应用信息页遇到损坏清单会显示“需要修复”，不会展示虚假的入口或能力。
- 写入合法 `app.json` 后，列表、详情、启动器名称与能力授权展示会同步更新。

## 默认说明与缩略图

- 每个模板自带 `icon.png`（96×96 PNG）和模板说明；创建应用时宿主自动写入 `description` 与 `"icon":"icon.png"`。
- 请为实际应用提供具体的 1–2 句中文 `description` 和方形 PNG 缩略图，建议 96×96–256×256、≤512 KiB；可替换模板的 `icon.png` 或使用其他应用内 PNG 路径。
- 启动器和应用信息页优先显示 PNG 缩略图；非 PNG（含 SVG）或无法解码时回退为首字占位图，因此缩略图请使用 PNG。图标文件不存在不会使清单非法，但启动器不会显示图片。
- 应用删除由用户在手机端完成；API 不提供删除应用接口。删除会移除文件与本地数据，Agent 之后访问会得到 `app_not_found`。
- 分类/标签：模板自带默认 `category`/`tags`；Agent 应在创建和迭代应用时写入与用途相符的 `category` 和 1–4 个 `tags`。用户在手机详情页可编辑分类/标签（覆盖清单值）并设置“喜好”；这些用户偏好保存在宿主本地元数据中，不改变 `app.json`，不通过 API 返回，也不会被 Agent 写清单覆盖。
