# 定位（`playground.location`）

`playground.location` 提供**单次当前位置查询**，使用 Android 平台 `LocationManager`（不依赖 Google Play Services）。

## 接口

```js
const pos = await playground.location.getCurrent({ accuracy: "fine", timeoutMs: 5000 });
// pos: { latitude, longitude, accuracyMeters, timestamp }
```

| 参数 | 类型 | 默认 | 约束 |
| --- | --- | --- | --- |
| `accuracy` | `"fine"` 或 `"coarse"` | `"fine"` | 期望精度；实际精度取决于系统授权（用户可能只给大致位置）与可用提供者 |
| `timeoutMs` | 整数 | `5000` | 1000–30000 毫秒 |

- 返回 Promise；成功时 resolve 一个冻结对象，字段固定为 `latitude`（度，WGS-84 数值）、`longitude`（度）、`accuracyMeters`（米，未知为 0）、`timestamp`（Unix 毫秒）。
- 只做单次查询，不提供 `watch`、后台定位、地理围栏或逆地理编码。
- 不把定位结果写入日志或自动上传网络；应用自行负责展示/使用与隐私说明。

## 前置条件与授权

- `app.json` 的 `permissions` 必须包含 `location`；未声明时调用会以 `PlaygroundError` 的 `capability_not_declared` 拒绝。
- 首次实际调用：按应用确认（“允许「应用名」获取位置？”）→ 必要时请求 Android 定位运行时权限（`ACCESS_FINE_LOCATION`/`ACCESS_COARSE_LOCATION`，用户选择大致位置也可用）→ 执行查询。等待用户操作期间 `GET /api/v1/info` 的 `runtime.pendingPermission` 为 `location`，日志记录 `Waiting for user location confirmation.` / `Requesting Android location permission.`。
- 用户可在应用信息页撤销定位授权；撤销会取消进行中的查询并使后续调用重新确认。“清空应用数据”也会重置定位授权。
- 同时只能有一个权限/定位请求进行中；期间再次调用会以 `permission_required` 拒绝，等待前一个结束再重试。
- 应用不可见（切后台/锁屏）、会话停止或权限被撤销时，进行中的查询被取消并返回错误；应用回到前台后重新调用。

## 错误（`PlaygroundError.code`）

| code | 场景 | 建议 |
| --- | --- | --- |
| `capability_not_declared` | 清单未声明 `location` | 在 `app.json` 添加 `location` 后重载 |
| `invalid_argument` | 参数类型/范围错误或未知字段 | 按上表修正参数 |
| `permission_denied` | 用户拒绝按应用确认、Android 定位权限未授予或授权被撤销 | 请用户在应用信息页重置授权/系统设置中授权后重试 |
| `sensor_unavailable` | 未开启定位服务或没有可用提供者/无法取得定位 | 请用户打开系统定位后重试（模拟器需设置位置） |
| `not_supported` | 设备不支持定位硬件 | 应用降级处理 |
| `timeout` | 在 `timeoutMs` 内未取得定位 | 提示用户开启定位/移到室外后重试或增大 `timeoutMs` |
| `lifecycle_inactive` | 应用不可见或会话已结束 | 切回应用后重试 |
| `permission_required` | 已有权限/定位请求尚未结束 | 等待其结束后重试，不要并发轮询 |

## 示例

```js
button.addEventListener('click', async () => {
  try {
    const pos = await playground.location.getCurrent({ accuracy: "fine", timeoutMs: 8000 });
    status.textContent = `${pos.latitude.toFixed(5)}, ${pos.longitude.toFixed(5)} (±${Math.round(pos.accuracyMeters)} m)`;
  } catch (error) {
    status.textContent = error.code === "permission_denied"
      ? "需要你允许定位后才能显示位置"
      : "暂时无法获取位置：" + (error.hint || error.message);
  }
});
```

不要用定位追踪用户行踪或后台采集；只在你明确需要位置时调用。
