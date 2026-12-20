package com.aiplayground.host.workspace

/**
 * Built-in MVP template pages (P1-10). They use only the standard Web APIs,
 * the injected window.playground SDK and the offline shared libraries mounted
 * at /__pg__/libs/... (Three.js 0.187.0, Rapier3D 0.21.0).
 */
internal object BuiltinTemplatePages {
    fun styleCss(): String = STYLE_CSS

    fun page(templateId: String): String = when (templateId) {
        "blank" -> blankHtml()
        "sensor" -> sensorHtml()
        "camera" -> cameraHtml()
        "physics-3d" -> physicsHtml()
        "audio" -> audioHtml()
        else -> throw IllegalArgumentException("unknown template $templateId")
    }

    private fun shell(title: String, body: String, script: String, bodyClass: String = ""): String = """
<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
  <meta name="color-scheme" content="light dark">
  <title>$title</title>
  <link rel="stylesheet" href="style.css">
</head>
<body${if (bodyClass.isEmpty()) "" else " class=\"$bodyClass\""}>
$body
<script>
$script
</script>
</body>
</html>
""".trimIndent()

    private fun blankHtml(): String = shell(
        title = "空白应用",
        body = """
<main class="app">
  <header class="app-header">
    <div>
      <p class="eyebrow">AI Playground</p>
      <h1>空白应用</h1>
    </div>
    <span class="pill" id="env-pill">环境读取中</span>
  </header>
  <section class="card">
    <h2>开始创作</h2>
    <p>这是一个空白应用。编辑 <code>index.html</code>、<code>style.css</code>，或让 Agent 通过文件 API 增量修改。</p>
    <p class="muted">页面已内置 <code>viewport</code>、深色/浅色样式和安全区变量；下面演示了 SDK 环境对象。</p>
  </section>
  <section class="card">
    <h2>运行环境</h2>
    <div class="kv" id="env">读取 playground.env…</div>
  </section>
</main>
        """.trimIndent(),
        script = BLANK_JS,
    )

    private fun sensorHtml(): String = shell(
        title = "传感器",
        body = """
<main class="app">
  <header class="app-header">
    <div>
      <p class="eyebrow">AI Playground</p>
      <h1>运动传感器</h1>
    </div>
    <span class="pill">motion</span>
  </header>
  <section class="grid">
    <div class="card metric">
      <span class="label">加速度 m/s²</span>
      <div class="value" id="accel">—</div>
    </div>
    <div class="card metric">
      <span class="label">角速度 rad/s</span>
      <div class="value" id="gyro">—</div>
    </div>
    <div class="card metric wide">
      <span class="label">姿态 roll / pitch / azimuth</span>
      <div class="value" id="orientation">—</div>
    </div>
  </section>
  <section class="card">
    <div class="row">
      <button class="primary" id="toggle" type="button">开始监听</button>
      <button class="secondary" id="vibrate" type="button">触觉反馈</button>
    </div>
    <p class="status" id="status">准备读取运动传感器…</p>
    <p class="muted">加速度包含重力；滚转/俯仰/方位角单位为弧度。应用切到后台时宿主会停止订阅，回到前台后需要重新开始。</p>
  </section>
</main>
        """.trimIndent(),
        script = SENSOR_JS,
    )

    private fun cameraHtml(): String = shell(
        title = "相机",
        body = """
<main class="app">
  <header class="app-header">
    <div>
      <p class="eyebrow">AI Playground</p>
      <h1>相机</h1>
    </div>
    <span class="pill">camera</span>
  </header>
  <section class="card">
    <div class="video-wrap">
      <video id="video" autoplay playsinline muted></video>
    </div>
    <div class="row">
      <button class="primary" id="toggle" type="button">打开相机</button>
      <button class="secondary" id="switch" type="button">切换镜头</button>
    </div>
    <p class="status" id="status">首次打开时，手机将询问是否允许本应用使用相机。</p>
    <p class="muted">权限由宿主按应用确认并请求系统相机权限；拒绝后页面会收到标准 NotAllowedError。</p>
  </section>
</main>
        """.trimIndent(),
        script = CAMERA_JS,
    )

    private fun physicsHtml(): String = shell(
        title = "3D 物理",
        body = """
<main class="app app-wide">
  <header class="app-header">
    <div>
      <p class="eyebrow">AI Playground</p>
      <h1>3D 物理沙盒</h1>
    </div>
    <span class="pill">Three.js + Rapier3D</span>
  </header>
  <section class="card physics-card">
    <canvas id="scene" class="canvas"></canvas>
    <div class="hud" id="hud">正在加载离线共享库…</div>
    <div class="row">
      <button class="secondary" id="reset" type="button">重新投放</button>
    </div>
    <p class="muted">全部资源来自离线共享库 <code>/__pg__/libs/</code>，无网络也可运行。窗口 <code>__pgDebug</code> 暴露 fps 与刚体数量供调试。</p>
  </section>
</main>
        """.trimIndent(),
        script = PHYSICS_JS,
        bodyClass = "physics-body",
    )

    private fun audioHtml(): String = shell(
        title = "音频",
        body = """
<main class="app">
  <header class="app-header">
    <div>
      <p class="eyebrow">AI Playground</p>
      <h1>Web Audio 音效</h1>
    </div>
    <span class="pill">audio</span>
  </header>
  <section class="card">
    <div class="meters" id="meters" aria-hidden="true">
      <span></span><span></span><span></span><span></span><span></span><span></span><span></span><span></span>
    </div>
    <div class="notes" id="notes">
      <button class="note" data-freq="261.63" type="button">C4</button>
      <button class="note" data-freq="329.63" type="button">E4</button>
      <button class="note" data-freq="392.00" type="button">G4</button>
      <button class="note" data-freq="523.25" type="button">C5</button>
      <button class="note" data-freq="659.25" type="button">E5</button>
      <button class="note" data-freq="783.99" type="button">G5</button>
    </div>
    <div class="row">
      <button class="primary" id="play-melody" type="button">播放旋律</button>
      <button class="secondary" id="stop" type="button">停止</button>
    </div>
    <p class="status" id="status">点击音符或“播放旋律”开始；首次真实交互会解锁音频。</p>
  </section>
</main>
        """.trimIndent(),
        script = AUDIO_JS,
    )

    private const val BLANK_JS = """
(function () {
  var env = window.playground && window.playground.env;
  var target = document.getElementById('env');
  var pill = document.getElementById('env-pill');
  function render(value) {
    if (!value) { return; }
    var viewport = value.viewport || { width: 0, height: 0 };
    var lines = [
      'viewport: ' + viewport.width + ' x ' + viewport.height + ' CSS px',
      'dpr: ' + value.dpr,
      'orientation: ' + value.orientation,
      'colorScheme: ' + value.colorScheme,
      'fontScale: ' + value.fontScale,
      'sdkVersion: ' + value.sdkVersion
    ];
    target.textContent = lines.join('\n');
    pill.textContent = value.orientation + ' · ' + viewport.width + '×' + viewport.height;
  }
  if (env) {
    render(env);
    if (typeof env.onChange === 'function') { env.onChange(render); }
  } else {
    target.textContent = 'window.playground.env 不可用';
  }
})();
"""

    private const val SENSOR_JS = """
(function () {
  var status = document.getElementById('status');
  var toggle = document.getElementById('toggle');
  var accelEl = document.getElementById('accel');
  var gyroEl = document.getElementById('gyro');
  var orientationEl = document.getElementById('orientation');
  var subscription = null;

  function fmtArray(values) {
    if (!values || !values.length) { return '—'; }
    return Array.prototype.map.call(values, function (value) { return Number(value).toFixed(2); }).join(', ');
  }
  function fmtOrientation(value) {
    if (!value) { return '—'; }
    return 'roll ' + Number(value.roll).toFixed(2) + ' / pitch ' + Number(value.pitch).toFixed(2) + ' / azimuth ' + Number(value.azimuth).toFixed(2);
  }
  function setStatus(text) { status.textContent = text; }

  async function start() {
    if (!window.playground || !window.playground.motion) {
      setStatus('window.playground.motion 不可用');
      return;
    }
    toggle.disabled = true;
    try {
      subscription = await window.playground.motion.watch(function (sample) {
        if (sample.accel) { accelEl.textContent = fmtArray(sample.accel); }
        if (sample.gyro) { gyroEl.textContent = fmtArray(sample.gyro); }
        if (sample.orientation) { orientationEl.textContent = fmtOrientation(sample.orientation); }
      }, { rate: 30, fields: ['accel', 'gyro', 'orientation'] });
      toggle.textContent = '停止监听';
      setStatus('正在监听运动传感器（约 30 Hz，宿主已按最新值聚合）');
      if (window.playground.haptics) { window.playground.haptics.impact('light').catch(function () {}); }
    } catch (error) {
      subscription = null;
      setStatus('无法开始监听：' + (error && error.code ? error.code : 'error') + ' — ' + (error && error.message ? error.message : error));
    } finally {
      toggle.disabled = false;
    }
  }

  function stop() {
    if (subscription) { subscription.stop(); subscription = null; }
    toggle.textContent = '开始监听';
    setStatus('已停止监听');
  }

  toggle.addEventListener('click', function () { if (subscription) { stop(); } else { start(); } });
  document.getElementById('vibrate').addEventListener('click', function () {
    if (window.playground && window.playground.haptics) {
      window.playground.haptics.impact('medium').catch(function (error) {
        setStatus('触觉反馈不可用：' + (error && error.code ? error.code : 'error') + ' — ' + (error && error.message ? error.message : error));
      });
    }
  });
  document.addEventListener('visibilitychange', function () { if (document.hidden) { stop(); } });
  start();
})();
"""

    private const val CAMERA_JS = """
(function () {
  var video = document.getElementById('video');
  var status = document.getElementById('status');
  var toggle = document.getElementById('toggle');
  var switchButton = document.getElementById('switch');
  var stream = null;
  var facing = 'environment';
  var busy = false;

  function setStatus(text) { status.textContent = text; }

  async function start() {
    if (busy || stream) { return; }
    busy = true;
    toggle.disabled = true;
    setStatus('正在请求相机权限，请在手机上确认…');
    try {
      stream = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: { ideal: facing } },
        audio: false
      });
      video.srcObject = stream;
      await video.play().catch(function () {});
      toggle.textContent = '关闭相机';
      setStatus('相机已打开（' + (facing === 'environment' ? '后置' : '前置') + '）');
    } catch (error) {
      stream = null;
      toggle.textContent = '打开相机';
      setStatus('相机不可用：' + (error && error.name ? error.name : 'Error') + (error && error.message ? ' — ' + error.message : ''));
    } finally {
      busy = false;
      toggle.disabled = false;
    }
  }

  function stop(message) {
    if (stream) {
      stream.getTracks().forEach(function (track) { track.stop(); });
      stream = null;
    }
    video.srcObject = null;
    toggle.textContent = '打开相机';
    if (message) { setStatus(message); }
  }

  toggle.addEventListener('click', function () {
    if (stream) { stop('相机已关闭'); } else { start(); }
  });
  switchButton.addEventListener('click', function () {
    facing = facing === 'environment' ? 'user' : 'environment';
    if (stream) { stop(); start(); } else { setStatus('已选择' + (facing === 'environment' ? '后置' : '前置') + '镜头，点击“打开相机”'); }
  });
  document.addEventListener('visibilitychange', function () {
    if (document.hidden) { stop('应用不可见，相机已停止；回到前台后可重新打开'); }
  });
  start();
})();
"""

    private const val PHYSICS_JS = """
(function () {
  var canvas = document.getElementById('scene');
  var hud = document.getElementById('hud');
  var resetButton = document.getElementById('reset');
  var debug = { fps: 0, bodies: 0, three: '', rapier: '' };
  window.__pgDebug = debug;

  if (!window.playground) { hud.textContent = 'SDK 不可用'; return; }
  var env = window.playground.env;
  var renderScale = Math.min(1, Math.max(0.5, 1 / Math.max(1, env.dpr / 2)));

  var THREE, RAPIER, renderer, scene, camera, world, instanced, bodyList, tmpObject, accumulator = 0, lastTime = 0, frames = 0, lastFpsTime = 0;

  function setHud(text) { hud.textContent = text; }

  async function boot() {
    try {
      setHud('正在加载 Three.js 与 Rapier3D…');
      THREE = await import('/__pg__/libs/three/0.187.0/three.module.js');
      var rapierModule = await import('/__pg__/libs/rapier3d-compat/0.21.0/rapier.mjs');
      RAPIER = rapierModule.default;
      await RAPIER.init();
      debug.three = THREE.REVISION;
      debug.rapier = RAPIER.version();
      build();
    } catch (error) {
      setHud('离线库加载失败：' + (error && error.message ? error.message : error));
      console.error(error);
    }
  }

  function addWall(x, y, z, hx, hy, hz) {
    var body = world.createRigidBody(RAPIER.RigidBodyDesc.fixed().setTranslation(x, y, z));
    world.createCollider(RAPIER.ColliderDesc.cuboid(hx, hy, hz), body);
    var mesh = new THREE.Mesh(
      new THREE.BoxGeometry(hx * 2, hy * 2, hz * 2),
      new THREE.MeshStandardMaterial({ color: 0x27415b, roughness: 0.9 })
    );
    mesh.position.set(x, y, z);
    scene.add(mesh);
  }

  function resetBoxes() {
    for (var i = 0; i < bodyList.length; i++) {
      var angle = (i / bodyList.length) * Math.PI * 2;
      var radius = 0.6 + (i % 5) * 0.7;
      var x = Math.cos(angle) * radius;
      var z = Math.sin(angle) * radius;
      var y = 1.5 + (i % 7) * 0.55;
      var body = bodyList[i];
      body.setTranslation({ x: x, y: y, z: z }, true);
      body.setLinvel({ x: 0, y: 0, z: 0 }, true);
      body.setAngvel({ x: 0, y: 0, z: 0 }, true);
    }
  }

  function build() {
    renderer = new THREE.WebGLRenderer({ canvas: canvas, antialias: true, powerPreference: 'high-performance' });
    renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2) * renderScale);
    scene = new THREE.Scene();
    scene.background = new THREE.Color(0x0f172a);
    camera = new THREE.PerspectiveCamera(45, 1, 0.1, 100);
    camera.position.set(0, 7.5, 12);
    camera.lookAt(0, 2.2, 0);
    scene.add(new THREE.HemisphereLight(0xffffff, 0x223344, 1.2));
    var sun = new THREE.DirectionalLight(0xffffff, 1.5);
    sun.position.set(6, 12, 8);
    scene.add(sun);

    world = new RAPIER.World({ x: 0, y: -9.81, z: 0 });
    var ground = world.createRigidBody(RAPIER.RigidBodyDesc.fixed().setTranslation(0, -0.5, 0));
    world.createCollider(RAPIER.ColliderDesc.cuboid(6, 0.5, 6), ground);
    var groundMesh = new THREE.Mesh(
      new THREE.BoxGeometry(12, 1, 12),
      new THREE.MeshStandardMaterial({ color: 0x1f3347, roughness: 0.9 })
    );
    groundMesh.position.set(0, -0.5, 0);
    scene.add(groundMesh);
    addWall(6, 1.5, 0, 0.2, 1.5, 6);
    addWall(-6, 1.5, 0, 0.2, 1.5, 6);
    addWall(0, 1.5, 6, 6, 1.5, 0.2);
    addWall(0, 1.5, -6, 6, 1.5, 0.2);

    var count = 48;
    instanced = new THREE.InstancedMesh(
      new THREE.BoxGeometry(0.65, 0.65, 0.65),
      new THREE.MeshStandardMaterial({ color: 0x76d7a8, roughness: 0.4, metalness: 0.15 }),
      count
    );
    instanced.instanceMatrix.setUsage(THREE.DynamicDrawUsage);
    scene.add(instanced);
    tmpObject = new THREE.Object3D();
    bodyList = [];
    for (var i = 0; i < count; i++) {
      var angle = (i / count) * Math.PI * 2;
      var radius = 0.6 + (i % 5) * 0.7;
      var body = world.createRigidBody(
        RAPIER.RigidBodyDesc.dynamic()
          .setTranslation(Math.cos(angle) * radius, 1.5 + (i % 7) * 0.55, Math.sin(angle) * radius)
          .setLinearDamping(0.05)
          .setAngularDamping(0.1)
      );
      world.createCollider(
        RAPIER.ColliderDesc.cuboid(0.325, 0.325, 0.325).setRestitution(0.25).setFriction(0.8),
        body
      );
      bodyList.push(body);
    }
    debug.bodies = count;
    resetButton.addEventListener('click', resetBoxes);
    window.addEventListener('resize', resize);
    document.addEventListener('visibilitychange', function () {
      lastTime = performance.now();
      accumulator = 0;
    });
    resize();
    lastTime = performance.now();
    lastFpsTime = lastTime;
    requestAnimationFrame(frame);
  }

  function resize() {
    var width = canvas.clientWidth || window.innerWidth;
    var height = canvas.clientHeight || window.innerHeight;
    if (width <= 0 || height <= 0) { return; }
    renderer.setSize(width, height, false);
    camera.aspect = width / height;
    camera.updateProjectionMatrix();
  }

  function frame(now) {
    requestAnimationFrame(frame);
    var dt = Math.min((now - lastTime) / 1000, 0.1);
    lastTime = now;
    if (!document.hidden) {
      accumulator += dt;
      var step = 1 / 60;
      var steps = 0;
      while (accumulator >= step && steps < 4) {
        world.step();
        accumulator -= step;
        steps += 1;
      }
    }
    for (var i = 0; i < bodyList.length; i++) {
      var body = bodyList[i];
      var translation = body.translation();
      var rotation = body.rotation();
      tmpObject.position.set(translation.x, translation.y, translation.z);
      tmpObject.quaternion.set(rotation.x, rotation.y, rotation.z, rotation.w);
      tmpObject.updateMatrix();
      instanced.setMatrixAt(i, tmpObject.matrix);
    }
    instanced.instanceMatrix.needsUpdate = true;
    renderer.render(scene, camera);
    frames += 1;
    if (now - lastFpsTime > 1000) {
      debug.fps = Math.round(frames * 1000 / (now - lastFpsTime));
      frames = 0;
      lastFpsTime = now;
      setHud('Three r' + debug.three + ' · Rapier ' + debug.rapier + ' · ' + debug.bodies + ' 刚体 · ' + debug.fps + ' fps');
    }
  }

  boot();
})();
"""

    private const val AUDIO_JS = """
(function () {
  var AudioCtx = window.AudioContext || window.webkitAudioContext;
  var ctx = null;
  var master = null;
  var melodyTimer = null;
  var activeSources = [];
  var status = document.getElementById('status');
  var meters = document.getElementById('meters');
  var meterBars = meters ? Array.prototype.slice.call(meters.children) : [];

  function setStatus(text) { status.textContent = text; }

  function ensureContext() {
    if (!AudioCtx) { throw new Error('Web Audio API unavailable'); }
    if (!ctx) {
      ctx = new AudioCtx();
      master = ctx.createGain();
      master.gain.value = 0.22;
      master.connect(ctx.destination);
    }
    if (ctx.state === 'suspended') { ctx.resume().catch(function () {}); }
    return ctx;
  }

  function animateMeter() {
    var active = false;
    for (var i = 0; i < meterBars.length; i++) {
      var height = 12 + Math.round(Math.random() * 44);
      meterBars[i].style.height = height + 'px';
    }
    if (ctx && ctx.state === 'running') {
      var time = ctx.currentTime;
      for (var j = 0; j < activeMelodySources.length; j++) {
        var item = activeMelodySources[j];
        if (item && item.endTime > time) { active = true; break; }
      }
    }
    if (active) { requestAnimationFrame(animateMeter); }
    else { for (var k = 0; k < meterBars.length; k++) { meterBars[k].style.height = '12px'; } }
  }

  var activeMelodySources = [];

  function playTone(freq, duration, when) {
    var context = ensureContext();
    var start = when === undefined ? context.currentTime : when;
    var osc = context.createOscillator();
    var gain = context.createGain();
    osc.type = 'sine';
    osc.frequency.setValueAtTime(freq, start);
    gain.gain.setValueAtTime(0.0001, start);
    gain.gain.exponentialRampToValueAtTime(0.9, start + 0.015);
    gain.gain.exponentialRampToValueAtTime(0.0001, start + duration);
    osc.connect(gain);
    gain.connect(master);
    osc.start(start);
    osc.stop(start + duration + 0.03);
    activeSources.push(osc);
    activeMelodySources.push({ endTime: start + duration });
    osc.onended = function () {
      var index = activeSources.indexOf(osc);
      if (index >= 0) { activeSources.splice(index, 1); }
    };
  }

  function playMelody() {
    try {
      ensureContext();
    } catch (error) { setStatus('音频不可用：' + error.message); return; }
    stopMelody(false);
    var notes = [261.63, 329.63, 392.00, 523.25, 659.25, 523.25, 392.00, 329.63, 261.63];
    var now = ctx.currentTime + 0.05;
    for (var i = 0; i < notes.length; i++) {
      playTone(notes[i], 0.22, now + i * 0.26);
    }
    setStatus('正在播放 C 大调琶音旋律');
    requestAnimationFrame(animateMeter);
    melodyTimer = setTimeout(function () {
      melodyTimer = null;
      setStatus('旋律播放完毕；点击音符或“播放旋律”继续');
    }, notes.length * 260 + 400);
  }

  function stopMelody(updateStatus) {
    if (melodyTimer) { clearTimeout(melodyTimer); melodyTimer = null; }
    activeMelodySources = [];
    for (var i = 0; i < activeSources.length; i++) {
      try { activeSources[i].stop(); } catch (error) {}
    }
    activeSources = [];
    if (ctx && ctx.state === 'suspended') { ctx.resume().catch(function () {}); }
    if (updateStatus !== false) { setStatus('已停止播放'); }
  }

  Array.prototype.forEach.call(document.querySelectorAll('.note'), function (button) {
    button.addEventListener('click', function () {
      try {
        ensureContext();
        playTone(parseFloat(button.getAttribute('data-freq')), 0.45);
        setStatus('播放音符 ' + button.textContent);
        requestAnimationFrame(animateMeter);
      } catch (error) { setStatus('音频不可用：' + error.message); }
    });
  });
  document.getElementById('play-melody').addEventListener('click', playMelody);
  document.getElementById('stop').addEventListener('click', function () { stopMelody(true); });
  document.addEventListener('pointerdown', function () {
    if (ctx && ctx.state === 'suspended') { ctx.resume().catch(function () {}); }
  });
  document.addEventListener('visibilitychange', function () {
    if (!ctx) { return; }
    if (document.hidden) {
      if (ctx.state === 'running') { ctx.suspend().catch(function () {}); }
      stopMelody(false);
      setStatus('应用不可见，音频已挂起；回到前台后可继续');
    } else { ctx.resume().catch(function () {}); }
  });
})();
"""

    private const val STYLE_CSS = """
:root {
  color-scheme: light dark;
  --pg-safe-top: env(safe-area-inset-top, 0px);
  --pg-safe-right: env(safe-area-inset-right, 0px);
  --pg-safe-bottom: env(safe-area-inset-bottom, 0px);
  --pg-safe-left: env(safe-area-inset-left, 0px);
  --bg: #f4f6f3;
  --surface: #ffffff;
  --surface-2: #eef3ef;
  --text: #14201a;
  --muted: #5d6f64;
  --primary: #1d6a4c;
  --on-primary: #ffffff;
  --secondary-bg: #e4ece6;
  --secondary-text: #1d3528;
  --border: #d9e3dc;
  --radius: 16px;
  --shadow: 0 2px 10px rgba(12, 30, 20, 0.06);
}
@media (prefers-color-scheme: dark) {
  :root {
    --bg: #0d1310;
    --surface: #15201a;
    --surface-2: #1d2b23;
    --text: #eef5ef;
    --muted: #9fb4a5;
    --primary: #8bd5ae;
    --on-primary: #003825;
    --secondary-bg: #24352b;
    --secondary-text: #d7eadc;
    --border: #283a2f;
    --shadow: none;
  }
}
* { box-sizing: border-box; }
html, body { margin: 0; min-height: 100%; }
body {
  font-family: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
  background: var(--bg);
  color: var(--text);
  padding-top: calc(14px + var(--pg-safe-top, 0px));
  padding-right: calc(14px + var(--pg-safe-right, 0px));
  padding-bottom: calc(20px + var(--pg-safe-bottom, 0px));
  padding-left: calc(14px + var(--pg-safe-left, 0px));
  -webkit-tap-highlight-color: transparent;
}
.app { width: min(100%, 760px); margin: 0 auto; display: flex; flex-direction: column; gap: 14px; }
.app-wide { width: min(100%, 980px); }
.app-header { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; padding-top: 4px; }
.eyebrow { margin: 0 0 4px; font-size: 12px; font-weight: 700; letter-spacing: 0.08em; text-transform: uppercase; color: var(--primary); }
h1 { margin: 0; font-size: 28px; line-height: 1.15; letter-spacing: -0.01em; }
h2 { margin: 0 0 8px; font-size: 17px; }
p { margin: 0; line-height: 1.55; }
code { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 0.92em; background: var(--surface-2); padding: 1px 5px; border-radius: 6px; }
.muted { color: var(--muted); font-size: 13px; margin-top: 8px; }
.pill { display: inline-flex; align-items: center; border-radius: 999px; padding: 5px 10px; font-size: 12px; font-weight: 650; background: var(--secondary-bg); color: var(--secondary-text); white-space: nowrap; }
.card { background: var(--surface); border: 1px solid var(--border); border-radius: var(--radius); padding: 16px; box-shadow: var(--shadow); }
.grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.grid .wide { grid-column: 1 / -1; }
.metric { display: flex; flex-direction: column; gap: 8px; min-height: 96px; }
.label { font-size: 12px; font-weight: 650; color: var(--muted); }
.value { font-variant-numeric: tabular-nums; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 15px; line-height: 1.45; word-break: break-word; }
.kv { white-space: pre-wrap; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 13px; line-height: 1.6; color: var(--text); background: var(--surface-2); border-radius: 10px; padding: 12px; }
.row { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; margin-top: 12px; }
button { font: inherit; cursor: pointer; border: 0; border-radius: 12px; padding: 11px 16px; font-weight: 650; min-height: 44px; transition: transform 0.08s ease, opacity 0.15s ease; }
button:active { transform: scale(0.97); }
button:disabled { opacity: 0.55; }
.primary { background: var(--primary); color: var(--on-primary); }
.secondary { background: var(--secondary-bg); color: var(--secondary-text); }
.status { margin-top: 12px; font-size: 14px; line-height: 1.5; }
.video-wrap { width: 100%; aspect-ratio: 3 / 4; border-radius: 12px; overflow: hidden; background: #0b1017; margin-bottom: 4px; }
video { width: 100%; height: 100%; object-fit: cover; display: block; background: #0b1017; }
.physics-body { overflow: hidden; padding: 0; }
.physics-body .app { width: 100%; margin: 0; padding-top: calc(10px + var(--pg-safe-top, 0px)); padding-right: calc(10px + var(--pg-safe-right, 0px)); padding-bottom: calc(10px + var(--pg-safe-bottom, 0px)); padding-left: calc(10px + var(--pg-safe-left, 0px)); gap: 8px; }
.physics-body .app-header { padding: 0 4px; }
.physics-body h1 { font-size: 22px; }
.physics-body .eyebrow { display: none; }
.physics-card { padding: 10px; }
.physics-card .canvas { width: 100%; height: min(62vh, 560px); min-height: 300px; display: block; border-radius: 12px; background: #0f172a; touch-action: none; }
.hud { position: relative; margin-top: -34px; margin-left: 10px; margin-bottom: 10px; width: fit-content; max-width: calc(100% - 20px); padding: 5px 9px; border-radius: 8px; font-size: 12px; font-variant-numeric: tabular-nums; background: rgba(8, 15, 25, 0.72); color: #e7f2ec; pointer-events: none; }
.meters { display: flex; align-items: flex-end; gap: 8px; height: 70px; padding: 12px; border-radius: 12px; background: var(--surface-2); margin-bottom: 12px; }
.meters span { flex: 1; min-width: 8px; height: 12px; border-radius: 999px; background: linear-gradient(180deg, var(--primary), var(--secondary-text)); transition: height 0.12s ease; opacity: 0.85; }
.notes { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
.note { background: var(--secondary-bg); color: var(--secondary-text); font-size: 16px; padding: 16px 8px; }
@media (max-width: 420px) {
  h1 { font-size: 24px; }
  .grid { grid-template-columns: 1fr; }
  .grid .wide { grid-column: auto; }
  .video-wrap { aspect-ratio: 4 / 3; }
}
"""
}
