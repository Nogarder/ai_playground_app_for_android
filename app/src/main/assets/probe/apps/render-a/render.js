const results = [];
const metrics = {
    origin: location.origin,
    userAgent: navigator.userAgent,
    devicePixelRatio: window.devicePixelRatio || 1,
};
const gate = document.getElementById("gate");
const canvas = document.getElementById("view");
const summary = document.getElementById("summary");

const record = (name, ok, detail) => {
    results.push({
        name,
        ok: !!ok,
        detail: String(detail == null ? "" : detail).slice(0, 300),
    });
};

let THREE = null;
let RAPIER = null;
let audioContext = null;
let preGestureState = "not-created";
let started = false;

const AudioContextCtor = window.AudioContext || window.webkitAudioContext;
if (AudioContextCtor) {
    try {
        audioContext = new AudioContextCtor({ latencyHint: "interactive" });
        preGestureState = audioContext.state;
    } catch (error) {
        preGestureState = "constructor-error";
        metrics.audioConstructorError = String(error);
    }
}

async function initModules() {
    try {
        THREE = await import("/__pg__/libs/three/0.187.0/three.module.js");
        const rapierModule = await import("/__pg__/libs/rapier3d-compat/0.21.0/rapier.mjs");
        RAPIER = rapierModule.default;
        await RAPIER.init();
        record("module-imports", true, "three=" + THREE.REVISION + "; rapier=" + RAPIER.version());
    } catch (error) {
        const message = String(error && (error.stack || error.message) || error);
        metrics.moduleError = message;
        record("module-imports", false, message);
    } finally {
        window.__renderProbeReady = true;
    }
}

const initPromise = initModules();

async function runAudio() {
    try {
        record("audio-context-exists", !!AudioContextCtor, AudioContextCtor ? "available" : "missing");
        record(
            "audio-pre-gesture-observed",
            preGestureState === "suspended" || preGestureState === "running",
            "preGestureState=" + preGestureState +
                (preGestureState === "running" ? " (WebView allowed AudioContext before gesture)" : ""),
        );
        if (!audioContext) throw new Error("AudioContext unavailable");

        if (audioContext.state !== "running") {
            await audioContext.resume();
        }
        const runningState = audioContext.state;
        record("audio-post-gesture-running", runningState === "running", "state=" + runningState);

        const t0 = audioContext.currentTime;
        const sampleRate = audioContext.sampleRate;
        const buffer = audioContext.createBuffer(1, Math.max(1, Math.floor(sampleRate * 0.15)), sampleRate);
        const channel = buffer.getChannelData(0);
        for (let i = 0; i < channel.length; i++) {
            channel[i] = Math.sin((2 * Math.PI * 440 * i) / sampleRate) * 0.02;
        }
        const source = audioContext.createBufferSource();
        source.buffer = buffer;
        source.connect(audioContext.destination);
        source.start();
        await new Promise((resolve) => setTimeout(resolve, 300));
        const advanced = audioContext.currentTime - t0;
        record(
            "audio-buffer-playback",
            advanced > 0.05,
            "currentTimeAdvanced=" + advanced.toFixed(4) + "s; sampleRate=" + sampleRate,
        );
        try {
            source.stop();
            source.disconnect();
        } catch (_) {
            // Source may already have ended.
        }

        await audioContext.suspend();
        const suspendedState = audioContext.state;
        const tSuspend = audioContext.currentTime;
        await new Promise((resolve) => setTimeout(resolve, 180));
        const suspendedAdvance = audioContext.currentTime - tSuspend;
        record("audio-suspend-state", suspendedState === "suspended", "state=" + suspendedState);
        record(
            "audio-suspend-stops-clock",
            suspendedAdvance < 0.05,
            "advanceWhileSuspended=" + suspendedAdvance.toFixed(4) + "s",
        );

        await audioContext.resume();
        const resumedState = audioContext.state;
        const tResume = audioContext.currentTime;
        await new Promise((resolve) => setTimeout(resolve, 120));
        const resumedAdvance = audioContext.currentTime - tResume;
        record(
            "audio-resume-state",
            resumedState === "running" && resumedAdvance > 0.01,
            "state=" + resumedState + "; advanceAfterResume=" + resumedAdvance.toFixed(4) + "s",
        );
        metrics.audio = {
            preGestureState,
            runningState,
            sampleRate,
            bufferSeconds: 0.15,
            currentTimeAdvanced: Number(advanced.toFixed(4)),
            suspendedState,
            suspendedAdvance: Number(suspendedAdvance.toFixed(4)),
            resumedState,
            resumedAdvance: Number(resumedAdvance.toFixed(4)),
        };
    } catch (error) {
        const message = String(error && (error.stack || error.message) || error);
        metrics.audioError = message;
        record("audio-exception", false, message);
    }
}

async function runRender() {
    let renderer = null;
    try {
        if (!THREE || !RAPIER) {
            throw new Error("modules unavailable: " + (metrics.moduleError || "not initialized"));
        }
        metrics.threeRevision = THREE.REVISION;
        metrics.rapierVersion = RAPIER.version();

        renderer = new THREE.WebGLRenderer({
            canvas,
            antialias: false,
            powerPreference: "high-performance",
        });
        const gl = renderer.getContext();
        const isWebGL2 = typeof WebGL2RenderingContext !== "undefined" && gl instanceof WebGL2RenderingContext;
        const debugInfo = gl.getExtension("WEBGL_debug_renderer_info");
        const rendererName = debugInfo
            ? gl.getParameter(debugInfo.UNMASKED_RENDERER_WEBGL)
            : gl.getParameter(gl.RENDERER);
        const maxTextureSize = gl.getParameter(gl.MAX_TEXTURE_SIZE);

        const cssWidth = Math.max(1, window.innerWidth);
        const cssHeight = Math.max(1, window.innerHeight);
        const renderPixelRatio = Math.min(window.devicePixelRatio || 1, 1.5);
        renderer.setPixelRatio(renderPixelRatio);
        renderer.setSize(cssWidth, cssHeight, false);

        metrics.viewport = {
            cssWidth,
            cssHeight,
            dpr: window.devicePixelRatio || 1,
            renderPixelRatio,
            drawingBufferWidth: gl.drawingBufferWidth,
            drawingBufferHeight: gl.drawingBufferHeight,
        };
        record(
            "webgl2-context",
            isWebGL2,
            "renderer=" + rendererName + "; maxTextureSize=" + maxTextureSize,
        );

        const scene = new THREE.Scene();
        scene.background = new THREE.Color(0x0f1720);
        const camera = new THREE.PerspectiveCamera(55, cssWidth / cssHeight, 0.1, 100);
        camera.position.set(0, 6, 15);
        camera.lookAt(0, 2, 0);

        scene.add(new THREE.HemisphereLight(0xffffff, 0x334455, 2.0));
        const directional = new THREE.DirectionalLight(0xffffff, 2.2);
        directional.position.set(6, 10, 8);
        scene.add(directional);

        const ground = new THREE.Mesh(
            new THREE.PlaneGeometry(30, 30),
            new THREE.MeshStandardMaterial({ color: 0x22313f, roughness: 0.95 }),
        );
        ground.rotation.x = -Math.PI / 2;
        scene.add(ground);

        const bodyCount = 48;
        const bodyGeometry = new THREE.BoxGeometry(0.7, 0.7, 0.7);
        const bodyMaterial = new THREE.MeshStandardMaterial({
            color: 0x58c27d,
            roughness: 0.45,
            metalness: 0.05,
        });
        const instanced = new THREE.InstancedMesh(bodyGeometry, bodyMaterial, bodyCount);
        instanced.instanceMatrix.setUsage(THREE.DynamicDrawUsage);
        scene.add(instanced);

        const world = new RAPIER.World({ x: 0, y: -9.81, z: 0 });
        world.timestep = 1 / 60;
        const groundBody = world.createRigidBody(
            RAPIER.RigidBodyDesc.fixed().setTranslation(0, -0.5, 0),
        );
        world.createCollider(
            RAPIER.ColliderDesc.cuboid(15, 0.5, 15).setFriction(0.9),
            groundBody,
        );

        const bodies = [];
        const dummy = new THREE.Object3D();
        for (let i = 0; i < bodyCount; i++) {
            const row = Math.floor(i / 8);
            const column = i % 8;
            const x = (column - 3.5) * 1.25 + (row % 2) * 0.3;
            const y = 1.2 + row * 1.25;
            const z = (row - 2.5) * 0.9;
            const body = world.createRigidBody(
                RAPIER.RigidBodyDesc.dynamic()
                    .setTranslation(x, y, z)
                    .setLinvel((Math.random() - 0.5) * 0.4, 0, (Math.random() - 0.5) * 0.4),
            );
            world.createCollider(
                RAPIER.ColliderDesc.cuboid(0.35, 0.35, 0.35)
                    .setRestitution(0.35)
                    .setFriction(0.8)
                    .setDensity(1.0),
                body,
            );
            bodies.push(body);
        }
        record("physics-world", bodies.length === bodyCount, "bodies=" + bodies.length + "; timestep=1/60");

        const syncInstances = () => {
            for (let i = 0; i < bodies.length; i++) {
                const body = bodies[i];
                const translation = body.translation();
                const rotation = body.rotation();
                dummy.position.set(translation.x, translation.y, translation.z);
                dummy.quaternion.set(rotation.x, rotation.y, rotation.z, rotation.w);
                dummy.updateMatrix();
                instanced.setMatrixAt(i, dummy.matrix);
            }
            instanced.instanceMatrix.needsUpdate = true;
        };
        syncInstances();

        const durationMs = 3000;
        const intervals = [];
        let frames = 0;
        let physicsSteps = 0;
        let maxFrameMs = 0;
        let accumulator = 0;
        let benchStart = null;
        let last = 0;

        await new Promise((resolve) => {
            function frame(now) {
                if (benchStart === null) {
                    benchStart = now;
                    last = now;
                }
                const deltaMs = Math.max(0, now - last);
                last = now;
                if (frames > 0) {
                    intervals.push(deltaMs);
                    if (deltaMs > maxFrameMs) maxFrameMs = deltaMs;
                }
                accumulator += Math.min(deltaMs, 100) / 1000;
                let stepsThisFrame = 0;
                while (accumulator >= 1 / 60 && stepsThisFrame < 4) {
                    world.step();
                    accumulator -= 1 / 60;
                    physicsSteps++;
                    stepsThisFrame++;
                }
                if (stepsThisFrame === 4 && accumulator > 1 / 60) accumulator = 0;
                syncInstances();
                renderer.render(scene, camera);
                frames++;
                if (now - benchStart >= durationMs) {
                    resolve();
                    return;
                }
                requestAnimationFrame(frame);
            }
            requestAnimationFrame(frame);
        });

        intervals.sort((a, b) => a - b);
        const durationSec = Math.max(0.001, (performance.now() - benchStart) / 1000);
        const avgFps = frames / durationSec;
        const p95FrameMs = intervals.length
            ? intervals[Math.min(intervals.length - 1, Math.floor(intervals.length * 0.95))]
            : 0;
        metrics.render = {
            threeRevision: THREE.REVISION,
            rapierVersion: RAPIER.version(),
            webgl2: isWebGL2,
            renderer: rendererName,
            maxTextureSize,
            bodyCount: bodies.length,
            frames,
            physicsSteps,
            durationSec: Number(durationSec.toFixed(3)),
            avgFps: Number(avgFps.toFixed(2)),
            p95FrameMs: Number(p95FrameMs.toFixed(2)),
            maxFrameMs: Number(maxFrameMs.toFixed(1)),
            drawCalls: renderer.info.render.calls,
            triangles: renderer.info.render.triangles,
        };
        record("raf-benchmark", frames >= 10 && Number.isFinite(avgFps), "frames=" + frames + "; avgFps=" + avgFps.toFixed(2) + "; p95FrameMs=" + p95FrameMs.toFixed(2));
        record("physics-simulation", physicsSteps >= 1, "physicsSteps=" + physicsSteps + "; bodies=" + bodies.length);
    } catch (error) {
        const message = String(error && (error.stack || error.message) || error);
        metrics.renderError = message;
        record("render-exception", false, message);
    }
}

function sendReport() {
    const allPassed = results.length > 0 && results.every((item) => item.ok);
    document.title = allPassed ? "P0-V1V6-PASS" : "P0-V1V6-FAIL";
    if (summary) {
        summary.hidden = false;
        summary.textContent = JSON.stringify({ metrics, results }, null, 2);
    }
    if (typeof window.pgProbe === "object" && window.pgProbe !== null) {
        try {
            window.pgProbe.postMessage(JSON.stringify({
                type: "render-report",
                origin: location.origin,
                results,
                metrics,
            }));
        } catch (_) {
            // Host reports a missing report if the bridge is unavailable.
        }
    }
}

async function beginOnce() {
    if (started) return;
    started = true;
    gate.disabled = true;
    gate.style.display = "none";
    await initPromise;
    await runAudio();
    await runRender();
    sendReport();
}

gate.addEventListener("pointerup", beginOnce);
gate.addEventListener("click", beginOnce);
