# 运动传感器 `playground.motion`

`window.playground` 由宿主在文档开始时仅向应用虚拟 origin 注入。`playground.motion` 需要清单 `permissions` 包含 `motion`；无需 Android 运行时权限。

## 订阅

```js
const sub = await playground.motion.watch(
  (sample) => {
    // sample.t：单调递增毫秒时间戳
    // sample.accel：[x, y, z]，单位 m/s²（包含重力）
    // sample.gyro：[x, y, z]，单位 rad/s
    // sample.orientation：{ roll, pitch, azimuth }，单位弧度
  },
  { rate: 30, fields: ["accel", "gyro", "orientation"] }
);

// 结束时停止并释放传感器监听
sub.stop();
```

| 参数 | 类型 | 默认 | 规则 |
| --- | --- | --- | --- |
| `callback` | function | 必填 | 接收 `sample` 对象；不是函数时 Promise 以 `invalid_argument` 拒绝 |
| `rate` | integer | `60` | 每秒回调上限，范围 1–60；宿主按最新值聚合发送，不保证逐样本无损 |
| `fields` | string[] | 全部三项 | 仅允许 `accel`、`gyro`、`orientation`，不得为空 |

## 样本字段与坐标系

- `accel`：Android 加速度计原始轴（含重力），单位 m/s²；静止平放时通常有一个轴约为 9.8。
- `gyro`：Android 陀螺仪角速度，单位 rad/s。
- `orientation`：由旋转向量传感器融合得到的 `roll`、`pitch`、`azimuth`（弧度）；`azimuth` 为方位角。设备缺少旋转向量传感器时请求 `orientation` 会以 `sensor_unavailable` 拒绝。
- `t` 为页面可见期间的单调毫秒时间戳，仅用于采样间隔与动画插值，不用于跨会话比较。

## 错误

| code | 触发条件 |
| --- | --- |
| `capability_not_declared` | 清单没有 `motion` |
| `invalid_argument` | `rate` 非 1–60 整数、`fields` 为空/含未知项、额外字段或回调无效 |
| `sensor_unavailable` | 设备缺少所请求字段对应的传感器或注册失败 |
| `lifecycle_inactive` | 会话不在活动状态或应用不可见 |
| `internal_error` | 宿主内部错误；查看日志并重试 |

## 生命周期

- 页面不可见（退到后台/锁屏）、宿主停止会话、切换应用或能力被撤销时，宿主自动停止全部订阅并释放监听。
- 重新可见后原订阅不会自动恢复；页面需在 `visibilitychange` / `pageshow` 后重新调用 `watch`（模板已演示）。
- 不要在渲染循环里每帧调用 `watch`，也不要持续高频等待；按 `sample` 更新最新值，动画循环只消费最新数据。
- 高频事件由宿主批量/限速处理；避免在回调中执行长任务或同步跨桥调用。
