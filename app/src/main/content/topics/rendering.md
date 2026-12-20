# 渲染

应用页面运行在 `https://<appId>.pg.local/` 虚拟源中，由宿主拦截请求并只读映射到该应用的工作区文件。所有外部网络与导航受能力门控约束。

## 基线能力

- **WebGL2** 是基线图形 API；应用直接使用标准 WebGL2 或 Three.js 等离线库。`/info.features.webgl2` 与 `playground.env.features.webgl2` 可用于选择渲染路径。
- **WebGPU** 为可选增强。只有 `features.webgpu` 为 `true` 并实际成功获取 adapter/device 时才走 WebGPU，否则必须回退 WebGL2；不要只根据 `'gpu' in navigator` 判断。
- 虚拟 HTTPS 源保证安全上下文，可使用 `getUserMedia`、Web Crypto 与 Canvas。
- `.wasm` 由虚拟源以正确 MIME 提供；离线 CSP 允许 `'wasm-unsafe-eval'` 与 `'unsafe-eval'`（后者用于宿主 `eval_js`），允许内联脚本/样式。

## 网络与资源

- 未声明 `network`：页面只能加载自身虚拟源、`data:`、`blob:` 资源；请求拦截层拒绝外部 HTTP(S)，SDK 禁用 `WebSocket` 与 `RTCPeerConnection`。外部请求失败会以 `resource` 日志出现。
- 声明 `network`：允许标准 `fetch`/XHR/资源/WebSocket，但远程 iframe、`object` 与顶层跳转外部站点始终被禁止。
- 离线库推荐通过 `/__pg__/libs/` 加载，不要使用 CDN。把自选小型库作为工作区普通文件以相对路径导入。
- 顶层导航只允许应用自身虚拟 origin；不要尝试跳出应用容器。

## 性能与画质

- 使用 `playground.env.dpr` 与 `viewport` 计算 canvas 分辨率，避免无上限地按物理像素渲染。
- 减少 draw call：静态物体合并、重复刚体/网格用 `InstancedMesh`，材质/几何体复用，避免每帧创建对象与闭包。
- 避免在 WebGL canvas 上大面积叠加 `backdrop-filter`、模糊、复杂半透明动画；移动端合成器开销高。
- 只在需要时使用高成本后处理；按设备能力与 `perf_sample` 结果调节分辨率、粒子数量和更新频率。
- 应用不可见时暂停渲染循环与昂贵计算（宿主也会暂停 WebView），恢复可见后再继续。
- 截图抓取当前可见 WebView 的真实合成画面，不包含系统栏、权限对话框或 AI 浮标。

## 调试

- 用 `eval_js` 读取 `gl.getParameter(gl.RENDERER)`、模板暴露的 `__pgDebug` 等统计。
- 修改渲染代码后调用 `reload_app`，用 `perf_sample` 比较平均 FPS、p95 帧时间与长帧数。
- 详见 `performance` 与 `debugging` 主题。
