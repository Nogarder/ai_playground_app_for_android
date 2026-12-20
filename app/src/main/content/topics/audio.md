# 音频

仅支持应用在前台时播放音频；不提供后台播放或 MediaSession。使用标准 Web Audio API；麦克风采集需按权限规则在前台使用。

## 首次手势解锁

首次真实用户手势（`pointerdown` / `click`）中调用 `AudioContext.resume()`；即使某些 WebView 在加载时已是 `running`，也不能依赖该行为。

```js
let ctx = null;
function ensureAudio() {
  if (!ctx) ctx = new AudioContext();
  if (ctx.state === "suspended") ctx.resume();
  return ctx;
}
```

- 不要在页面加载时自动播放长音频；等待用户手势。
- 应用切到后台或被锁屏时，页面 `visibilitychange` 应挂起/停止 `AudioContext` 与定时器；回到前台后恢复。
- 宿主在应用不可见或会话结束时暂停 WebView 并释放相关音频；应用不应假设后台仍在出声。

## 音效与音乐

- 短音效：预解码为 `AudioBuffer`，用 `AudioBufferSourceNode` 播放，复用 buffer。
- 简单合成：`OscillatorNode` + `GainNode` 包络；必须用 `gain.gain.exponentialRampToValueAtTime` 时保证目标值非 0，避免异常。
- 音乐/长音频：`<audio>` 或 `MediaElementAudioSourceNode`，播放列表用 `AudioContext.currentTime` 调度；结束时停止节点并断开连接。
- 混音通过 `GainNode` 控制；空间效果使用 `PannerNode`；避免在每帧创建节点。
- 音频资源属于应用普通文件，不占用额外能力；受单文件/应用配额限制。

## 清理与错误

- 停止播放时停止所有 `AudioBufferSourceNode`/`OscillatorNode`，关闭自定义定时器；离开页面时关闭 `AudioContext`。
- 音频失败可能是自动播放策略、设备静音模式、编解码或路由问题；捕获 `AudioContext` 与 `play()` 的 rejection 并在 UI/日志中说明。
- 格式支持由设备 Chromium WebView 决定；模板建议短音效 WAV/OGG，音乐 OGG/Opus 或 M4A/AAC，并在目标设备验证。
- 资源体积要受控，长音乐流式播放；不要预加载大量未使用音频。
