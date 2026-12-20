# 触觉反馈 `playground.haptics`

`playground.haptics` 需要清单 `permissions` 包含 `haptics`。宿主应用已声明普通 `VIBRATE` 权限，不会触发运行时权限弹窗。

## API

```js
await playground.haptics.impact("light"); // light | medium | heavy | success | warning | error
await playground.haptics.vibrate(80);      // 毫秒，允许 1–2000
```

| 方法 | 参数 | 成功结果 | 说明 |
| --- | --- | --- | --- |
| `impact(kind)` | `kind` 为六种字符串之一 | Promise 解决为 `undefined` | 使用预定义的短促振动模式；`light`/`medium`/`heavy`/`success`/`warning`/`error` |
| `vibrate(ms)` | 整数毫秒，1–2000 | Promise 解决为 `undefined` | 单次振动；不要用于持续或高频震动 |

## 错误

| code | 触发条件 |
| --- | --- |
| `capability_not_declared` | 清单没有 `haptics` |
| `invalid_argument` | `kind` 不在允许集合内，`ms` 不是 1–2000 整数，或请求包含额外字段 |
| `not_supported` | 设备没有振动硬件 |
| `lifecycle_inactive` | 会话不在活动状态或应用不可见 |
| `internal_error` | 平台拒绝振动或宿主内部错误 |

## 使用建议

- 作为按钮点击、操作完成、警告等短反馈；不要在高频动画中持续调用，避免耗电和干扰。
- 设备不支持时按 `not_supported` 跳过触觉增强，不要静默伪装成功。
- 回调 Promise 失败时不要阻止核心功能；可将失败写入日志或显示非阻塞提示。
- 页面不可见时宿主不会执行新的触觉调用。
