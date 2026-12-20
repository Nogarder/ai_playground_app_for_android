# 相机、麦克风与 `getUserMedia`

相机与麦克风都使用标准 Web API，不新增专用 JS 对象。应用虚拟源是安全上下文（HTTPS），因此 `navigator.mediaDevices.getUserMedia` 可用。

## 示例

```js
const stream = await navigator.mediaDevices.getUserMedia({
  video: { facingMode: { ideal: "environment" } },
  audio: false
});
video.srcObject = stream;
await video.play().catch(() => {});

// 离开页面或应用不可见时停止全部轨道
function stopCamera() {
  if (!stream) return;
  stream.getTracks().forEach((track) => track.stop());
  stream = null;
  video.srcObject = null;
}
document.addEventListener("visibilitychange", () => {
  if (document.hidden) stopCamera();
});
```

## 前置条件

- 相机需要清单 `permissions` 包含 `camera`；麦克风需要 `microphone`。`getUserMedia({video:true, audio:true})` 需要同时声明两者，宿主依次完成确认与系统权限后一次性 `grant`；任一拒绝则整个请求失败。
- 宿主只接受来自当前应用虚拟 origin 且资源为 `RESOURCE_VIDEO_CAPTURE` / `RESOURCE_AUDIO_CAPTURE` 的请求；未声明的能力记录 `permission_denied: capability_not_declared (<能力>)` 并以标准 `NotAllowedError` 拒绝。
- 首次使用流程：按应用确认（记忆结果）→ 必要时请求 Android `CAMERA` / `RECORD_AUDIO` 运行时权限 → 成功后 `grant`。
- 等待用户操作期间 `GET /api/v1/info` 的 `runtime.pendingPermission` 为 `camera`，日志出现 `Waiting for user camera confirmation.` / `Requesting Android camera permission.`。
- 用户在任一环节拒绝后，页面得到标准 `NotAllowedError`，宿主记录 `permission_denied`；截图不包含系统权限对话框，必须结合 `pendingPermission` 与日志判断。

## 约束与建议

- 支持 `facingMode`、`width`/`height` 的 `ideal` 值；实际分辨率由 Chromium/设备选择，不保证固定值。
- 手电筒、变焦、专业对焦、高帧率逐帧回调不在 MVP 标准 API 内；不要依赖未公开的桥方法。
- 用户可在应用信息页撤销相机授权；撤销后宿主会停止活动视频轨道、清除按应用授权，下次使用会重新确认。
- 应用不可见、锁屏、会话停止或宿主切到后台时，宿主停止所有视频轨道；页面应在重新可见后重新申请。
- `getUserMedia` 失败时保持浏览器标准 `DOMException` 形态（如 `NotAllowedError`、`NotFoundError`），同时用日志与 `pendingPermission` 辅助排障。
- 不要偷偷录制、上传或保留相机画面；需要保存图像时使用用户明确触发的 canvas 抓帧。

## 麦克风

```js
const stream = await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
const audio = new Audio();
audio.srcObject = stream;
await audio.play().catch(() => {});
function stopMic() {
  if (!stream) return;
  stream.getTracks().forEach((t) => t.stop());
  stream = null;
  audio.srcObject = null;
}
document.addEventListener('visibilitychange', () => { if (document.hidden) stopMic(); });
```

- 需要清单 `permissions` 包含 `microphone`，并满足按应用确认 + Android `RECORD_AUDIO` 运行时权限；等待期间 `pendingPermission` 为 `microphone`，日志记录 `Waiting for user microphone confirmation.` / `Requesting Android microphone permission.`。
- 应用不可见、会话停止或撤销麦克风授权时，宿主停止所有活动音视频轨道（包括未挂到 DOM 的 `MediaStream`）；重新可见后由页面重新申请。撤销可在应用信息页进行。
- 不提供后台录音、持续采集或音频路由/编解码专用接口；不要在用户不知情时录制或上传麦克风内容。
