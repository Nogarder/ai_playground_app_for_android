# 性能

使用 `perf_sample` 建立基线，再用相同的采样时长与页面状态对比修改。不要编造或只报告单次最佳值。

## 采样方法

`perf_sample` 注入临时 `requestAnimationFrame` 采样脚本（不修改应用文件、不常驻），要求活动会话属于目标应用且 `state=loaded`、`visible=true`。`seconds` 范围 1–5，默认 2。

返回字段：

| 字段 | 含义 |
| --- | --- |
| `sessionId` | 采样所属会话 |
| `seconds` | 实际请求的采样秒数 |
| `frames` | 采样到的 rAF 帧数量 |
| `fps` | 平均帧率，约等于 `frames / seconds` |
| `frameMs.avg` / `p50` / `p95` / `max` | 帧间隔统计（毫秒） |
| `longFrames` | 帧间隔超过 34 ms 的帧数 |
| `longFrameThresholdMs` | 长帧阈值，固定 34 ms |

1. 首次 `run_app` 后等待页面稳定 1–2 秒；必要时用 `eval_js` 确认加载完成、没有阻塞弹窗。
2. 调用 `GET /api/v1/apps/{appId}/perf?seconds=2` 记录基线。
3. 每次只改一个因素（几何体数量、分辨率、绘制调用、物理子步等），重新 `reload_app` 后再采样。
4. 至少采样 2–3 次，关注 p95 与长帧变化，而不是只看平均 FPS。

## 优化清单

- **分辨率**：按 `env.dpr` 与设备性能限制 `renderer.setPixelRatio` 上限；不要在 3x 屏上无条件按物理像素渲染。
- **对象与分配**：复用几何体/材质/向量对象；避免在 `requestAnimationFrame` 回调中创建数组、闭包或字符串；不要在每帧做同步跨桥调用。
- **draw call**：合并静态网格、使用 `InstancedMesh`、共享材质；减少材质切换与透明叠加。
- **物理**：固定时间步长 + 累加器，限制子步；简单碰撞体；控制刚体数量；按需暂停。
- **合成**：避免大面积 `backdrop-filter`、模糊、复杂半透明动画；谨慎使用昂贵后处理。
- **后台**：`visibilitychange` 时暂停渲染循环/物理/音频/传感器消费；恢复后再启动。
- **传感器/桥**：`motion.watch` 使用 30 Hz 或更低并按需字段；不要在回调里堆积工作。
- **模板**：`physics-3d` 的 `renderScale` 与 `__pgDebug` 可用于快速对比。

性能采样不是 GPU 剖析器；需要 draw call、三角面数、纹理占用时，通过 `eval_js` 读取应用自己的统计对象或模板的 `__pgDebug`。
