# 模板

`POST /api/v1/apps` 的 `template` 字段默认 `blank`；也可用 `GET /api/v1/templates` 查看全部模板与默认能力。模板创建 `index.html`、`style.css`、默认缩略图 `icon.png`（以及宿主写入的 `app.json`；模板说明、默认分类和标签会写入 `description`/`category`/`tags`），之后可自由修改。

## Agent 专属只读模板/演示

- 模板/演示资源只对 Agent 可见（`GET /api/v1/templates` 返回 `kind=template`、`readOnly=true`、`userVisible=false`），不会作为应用出现在用户启动器，也不是普通用户应用。
- 模板/演示不能通过任何 API 修改、运行或删除：把模板 id 用在应用/文件/运行路由会返回 403 `template_read_only`；不存在模板文件写入接口。
- 要修改或交付应用，必须先用 `create_app` 带 `template` 字段复制成新的 appId，再对副本执行文件 API；副本可自由修改，并受用户的“Agent 操作范围”许可约束。
- 模板资源没有用户级分类/标签覆盖或喜好状态；`GET /templates` 中的 `category`/`tags` 只是复制时写入新应用清单的默认值。

| 模板 id | 默认能力 | 演示内容 |
| --- | --- | --- |
| `blank` | 无 | 响应式布局、`playground.env` 读取与 `onChange` |
| `sensor` | `motion`、`haptics` | `playground.motion.watch`（30 Hz，accel/gyro/orientation）、`haptics.impact`、后台停止订阅 |
| `camera` | `camera` | 标准 `getUserMedia`、按应用确认/系统权限、拒绝提示、前后台停止视频轨道 |
| `physics-3d` | 无 | 离线 Three.js + Rapier3D：48 个实例化刚体、固定 1/60 步长、累加器、`__pgDebug` |
| `audio` | 无 | Web Audio 音符与琶音旋律、首次交互解锁、可见性挂起/恢复 |

## 选择建议

- 需要快速验证连接与文件 API：用 `blank`，修改 `index.html` 后 `run_app`。
- 需要运动或触觉交互：选 `sensor`；先在 `/info.features.sensors` 确认传感器可用性，处理 `sensor_unavailable`。
- 需要相机：选 `camera`；首次打开时用户会看到按应用确认与可能的系统权限弹窗，Agent 用 `pendingPermission` 和 `permission` 日志判断等待状态，不要反复重启应用。
- 需要 3D/物理：选 `physics-3d`；使用离线共享库与 `InstancedMesh`，修改物理或渲染后用 `perf_sample` 对比。
- 需要音频：选 `audio`；模板提供首次手势解锁与停止逻辑，不要新增自动播放。

## 离线共享库

宿主随 APK 预置以下库，通过每个应用虚拟 origin 的只读路径 `/__pg__/libs/<name>/<version>/...` 提供，不需要复制到工作区，也不依赖 CDN：

| 库 | 版本 | 许可证 | 应用内路径 |
| --- | --- | --- | --- |
| Three.js | {{THREE_VERSION}} | MIT | `/__pg__/libs/three/{{THREE_VERSION}}/three.module.js`（同目录 `three.core.js` 自动加载） |
| Rapier3D compat | {{RAPIER_VERSION}} | Apache-2.0 | `/__pg__/libs/rapier3d-compat/{{RAPIER_VERSION}}/rapier.mjs` |

- 版本清单在宿主资源 `assets/libraries/manifest.json`；升级库版本属于 SDK 兼容性变更，模板与手册需同步更新。
- 隐藏文件（`.pg-tmp-*`）、越界路径、跨虚拟源请求与不存在的库路径返回 404/403。
- 应用可以把自选小型库放进工作区并用相对路径导入；优先离线可审计的本地依赖。

## 模板文档一致性

模板说明、共享库版本与示例路径由内容流水线随构建校验（`templates` 主题会检查版本占位符、模板 id 与库版本一致性）。
