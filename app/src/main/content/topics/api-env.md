# 环境：`playground.env`

`window.playground.env` 是同步只读对象。SDK 在文档开始注入 `window.playground`，并在视口、方向、深浅色、字体缩放或安全区变化时通过事件更新，触发 `onChange` 回调。

## 字段

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `viewport` | `{ width, height }` | 当前 WebView 内容区域的 CSS 像素尺寸；与 `/info.runtime.viewportCssPx` 一致 |
| `dpr` | number | `devicePixelRatio`，用于 canvas 分辨率与媒体查询 |
| `safeArea` | `{ top, right, bottom, left }` | 安全区 CSS 像素；当前通常为 0，保留给刘海/挖孔与系统栏 |
| `orientation` | `"portrait"` 或 `"landscape"` | 当前方向；系统旋转锁定时遵循系统行为 |
| `colorScheme` | `"light"` 或 `"dark"` | 当前系统深浅色 |
| `fontScale` | number | 系统字体缩放倍数 |
| `features` | object | `webgl2`、`webgpu`、`wasm`、`worker`、`audioWorklet`、`sensors` 可用性；用于能力回退 |
| `sdkVersion` | string | SDK 版本（当前 `{{SDK_VERSION}}`） |

## 使用

```js
const env = window.playground.env;
document.documentElement.style.setProperty("--app-width", env.viewport.width + "px");

const unsubscribe = env.onChange((latest) => {
  // latest 是新的完整环境快照
  console.log("viewport changed", latest.viewport, latest.orientation);
});
// 不再需要时取消订阅
unsubscribe();
```

宿主同时写入 CSS 自定义属性 `--pg-safe-top/right/bottom/left`，模板 CSS 可直接使用：

```css
body {
  padding-top: calc(14px + var(--pg-safe-top, env(safe-area-inset-top, 0px)));
  padding-bottom: calc(20px + var(--pg-safe-bottom, env(safe-area-inset-bottom, 0px)));
}
```

## 注意

- 布局以 CSS 像素与响应式 CSS 为准；不要把物理像素直接当成 CSS 像素。
- 视口变化后不要硬编码旋转前的尺寸；监听 `onChange` 或使用 CSS 媒体查询。
- 声明了 `network` 的应用在 `/info` 中可看到网络能力；`env.features.webgpu` 若为 `false`，必须回退 WebGL2，不要只检查 `'gpu' in navigator`。
- `sensors` 只表示设备/系统能力；订阅仍受清单 `motion` 声明与传感器实际可用性约束。
