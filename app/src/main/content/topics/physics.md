# 物理

推荐使用离线预置的 **Rapier3D compat**（当前版本 `{{RAPIER_VERSION}}`，Apache-2.0）处理刚体物理；也可使用自选的离线 2D/3D 物理库。库通过虚拟源只读路径 `/__pg__/libs/rapier3d-compat/{{RAPIER_VERSION}}/rapier.mjs` 提供，不要复制到工作区或依赖 CDN。

## 加载与初始化

```js
const THREE = await import("/__pg__/libs/three/{{THREE_VERSION}}/three.module.js");
const rapierModule = await import("/__pg__/libs/rapier3d-compat/{{RAPIER_VERSION}}/rapier.mjs");
const RAPIER = rapierModule.default;
await RAPIER.init();

const world = new RAPIER.World({ x: 0, y: -9.81, z: 0 });
const groundBody = world.createRigidBody(RAPIER.RigidBodyDesc.fixed().setTranslation(0, -0.5, 0));
world.createCollider(RAPIER.ColliderDesc.cuboid(6, 0.5, 6), groundBody);
```

## 固定时间步长

```js
let accumulator = 0;
let last = performance.now();
const STEP = 1 / 60;

function frame(now) {
  requestAnimationFrame(frame);
  const dt = Math.min((now - last) / 1000, 0.1);
  last = now;
  if (!document.hidden) {
    accumulator += dt;
    let steps = 0;
    while (accumulator >= STEP && steps < 4) {
      world.step();
      accumulator -= STEP;
      steps += 1;
    }
  }
  // 把刚体位姿写入 THREE.InstancedMesh 并渲染
}
```

- 不要直接把未限制的帧间隔传给 `world.step()`；限制最大子步数（例如 4）避免卡顿后的“追帧爆炸”。
- 页面不可见时跳过物理步进与渲染；恢复可见时重置 `last`/累加器。
- 用 `InstancedMesh` 同步刚体位置/四元数，避免每帧为每个刚体创建 Mesh。
- 模板 `physics-3d` 使用 48 个实例化刚体演示，并在 `window.__pgDebug` 暴露 `fps`、`bodies` 供 `eval_js` 读取。

## 性能建议

- 用简单碰撞体（cuboid/ball/capsule）代替复杂 trimesh；静态地面/墙体设为 fixed。
- 对象池化、限制活动刚体数量；爆炸性场景先在桌面用同一库调参。
- 用 `perf_sample` 观察帧时间；在低端设备上降低实例数量与渲染分辨率，而不是跳过固定步长。
- 物理与渲染线程可分离时把重计算放入 Worker，但 Worker 不是必需条件；离线 CSP 允许同源/blob Worker。
- 不要声称物理结果已优化而未实际测量；记录对比数据。
