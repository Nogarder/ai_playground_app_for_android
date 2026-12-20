# 能力与权限

能力采用三层校验：**清单声明**、**按应用用户确认**（敏感能力）与 **Android 运行时权限**。声明能力不等于获得敏感权限，Agent 不能代替用户点“允许”。

## 能力目录

| 能力 | 用途 | 清单声明 | 按应用确认 | Android 权限 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `motion` | 加速度计、陀螺仪、姿态 | 必需 | 不需要 | 不需要 | 通过 `playground.motion.watch` 使用 |
| `haptics` | 振动/冲击反馈 | 必需 | 不需要 | 宿主已声明普通 `VIBRATE` | 通过 `playground.haptics` 使用 |
| `network` | 访问外部网络 | 必需 | 不需要 | 宿主已有网络权限 | 未声明时外部请求被 CSP 与请求拦截阻断 |
| `camera` | 标准 `getUserMedia` 相机画面 | 必需 | 首次使用询问并记忆 | 首次需要时请求 `CAMERA` | 可在应用信息页撤销；不可用时返回标准 `NotAllowedError` |
| `microphone` | 标准 `getUserMedia` 麦克风采集 | 必需 | 首次使用询问并记忆 | 首次需要时请求 `RECORD_AUDIO` | 可在应用信息页撤销；不可用时返回标准 `NotAllowedError` |
| `location` | `playground.location.getCurrent()` 单次当前位置 | 必需 | 首次使用询问并记忆 | 首次需要时请求 `ACCESS_FINE_LOCATION`/`ACCESS_COARSE_LOCATION` | 可在应用信息页撤销；不提供后台持续定位或地理围栏 |

## 相机授权流程

1. 页面调用 `navigator.mediaDevices.getUserMedia({video: true, audio: false})`（相机）或 `getUserMedia({video: false, audio: true})`（麦克风）。宿主只处理来自当前应用虚拟 origin 的 `video`/`audio` 请求，并要求对应能力在 `app.json` 的 `permissions` 中声明；未声明 `camera`/`microphone` 会拒绝并记录 `permission_denied: capability_not_declared (<能力>)`。同时请求音频+视频时需同时声明两个能力，宿主依次完成两者的确认与系统权限后一次性 `grant`；任一被拒绝则整个请求失败。其它资源会被拒绝。
2. 若该应用尚未决定是否允许相机/麦克风，宿主显示“允许「应用名」使用相机/麦克风？”确认框；等待期间 `GET /api/v1/info` 的 `runtime.pendingPermission` 为当前能力名（`camera` 或 `microphone`），并产生 `permission` 日志（`Waiting for user camera confirmation.` / `Waiting for user microphone confirmation.`）。
3. 用户允许后，宿主保存按应用授权并检查 Android `CAMERA`/`RECORD_AUDIO` 权限；未授予时请求系统权限。全部通过后宿主 `grant` 对应请求并记录 `<Camera/Microphone> permission granted.`。
4. 任一环节拒绝都会拒绝 WebView 请求并记录 `permission_denied`；页面按标准 `NotAllowedError` 失败。拒绝结果会被记忆，下次直接拒绝；可在应用信息页重置授权。
5. 应用不可见、会话停止或权限被撤销时，宿主停止所有活动音视频轨道（相机与麦克风共用生命周期）；回到前台后由页面重新申请。首次拒绝按应用记忆，再次使用直接失败；可撤销或重置授权。

## 定位授权流程

1. 页面调用 `await playground.location.getCurrent({ accuracy: "fine", timeoutMs: 5000 })`。仅支持单次查询，不提供持续定位或后台定位；结果 `{ latitude, longitude, accuracyMeters, timestamp }`。
2. 清单必须声明 `location`，否则以 `capability_not_declared` 拒绝；应用不可见/会话结束以 `lifecycle_inactive` 拒绝；参数错误以 `invalid_argument` 拒绝。
3. 首次使用按应用确认“允许「应用名」获取位置？”，等待期间 `runtime.pendingPermission` 为 `location` 并产生 `permission` 日志；随后按需请求 Android 定位权限（精准或大致位置任一获准即可；`accuracy` 只影响期望精度）。
4. 使用平台 `LocationManager`（不依赖 GMS）获取单次位置；设备不支持返回 `not_supported`，没有启用的定位服务/提供者或无法取得定位返回 `sensor_unavailable`，超时返回 `timeout`，拒绝返回 `permission_denied`。用户拒绝按应用记忆；可在应用信息页撤销/重置授权。
5. 应用不可见、会话停止或权限被撤销时，进行中的定位查询被取消并返回错误；需要时重新申请。宿主日志不记录坐标，只记录状态与精度级别。

`permission` 日志和 `pendingPermission` 的目的就是让 Agent 在截图看不到系统对话框时知道“用户正在处理权限”。截图不包含系统权限对话框。

## 网络门控

- 未声明 `network`：HTML 响应带离线 CSP，只允许自身虚拟源、`data:`、`blob:`；请求拦截层拒绝任何外部 HTTP(S) 请求，SDK 同时禁用 `WebSocket` 与 `RTCPeerConnection`。外部资源失败会以 `resource` 日志出现。
- 声明 `network`：允许标准 `fetch`/XHR/WebSocket/外部资源，仍受浏览器同源/CORS 规则约束；始终禁止远程 iframe、`object` 嵌入与顶层跳转到外部站点。
- 门控是能力透明度与基本隔离，不是网络内容审计；敏感能力与网络同时使用时请谨慎。

## 应用信息页

应用信息页列出清单声明的能力与相机/麦克风/定位授权状态（尚未询问/已允许/已拒绝）；对应授权可撤销或重置。清空应用数据也会重置这三种敏感能力的按应用授权。
