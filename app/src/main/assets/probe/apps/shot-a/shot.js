(function () {
    "use strict";

    const results = [];
    const metrics = {
        origin: location.origin,
        startedAt: performance.now(),
    };
    let cameraStream = null;

    const record = (name, ok, detail) => {
        results.push({
            name,
            ok: !!ok,
            detail: String(detail == null ? "" : detail).slice(0, 300),
        });
    };

    const describeError = (error) => ({
        name: error && error.name ? String(error.name) : "Error",
        message: error && error.message ? String(error.message) : String(error),
    });

    const waitForFrame = () => new Promise((resolve) => {
        requestAnimationFrame(() => requestAnimationFrame(resolve));
    });

    const rectInfo = (element) => {
        const rect = element.getBoundingClientRect();
        return {
            left: rect.left,
            top: rect.top,
            width: rect.width,
            height: rect.height,
            normLeft: rect.left / window.innerWidth,
            normTop: rect.top / window.innerHeight,
            normWidth: rect.width / window.innerWidth,
            normHeight: rect.height / window.innerHeight,
        };
    };

    const paintQuadrants = async () => {
        const THREE = await import("/__pg__/libs/three/0.187.0/three.module.js");
        if (THREE.ColorManagement) THREE.ColorManagement.enabled = false;
        const canvas = document.getElementById("gl");
        const renderer = new THREE.WebGLRenderer({
            canvas,
            antialias: false,
            preserveDrawingBuffer: true,
        });
        const gl = renderer.getContext();
        const isWebGL2 = typeof WebGL2RenderingContext !== "undefined" && gl instanceof WebGL2RenderingContext;
        const width = Math.max(1, window.innerWidth);
        const height = Math.max(1, window.innerHeight);
        renderer.setPixelRatio(1);
        renderer.setSize(width, height, false);

        const halfWidth = Math.floor(width / 2);
        const halfHeight = Math.floor(height / 2);
        const quadrants = [
            { x: 0, y: halfHeight, width: halfWidth, height: height - halfHeight, color: 0xe53935 },
            { x: halfWidth, y: halfHeight, width: width - halfWidth, height: height - halfHeight, color: 0x1e88e5 },
            { x: 0, y: 0, width: halfWidth, height: halfHeight, color: 0x43a047 },
            { x: halfWidth, y: 0, width: width - halfWidth, height: halfHeight, color: 0xfdd835 },
        ];
        renderer.setScissorTest(true);
        for (const quadrant of quadrants) {
            renderer.setViewport(quadrant.x, quadrant.y, quadrant.width, quadrant.height);
            renderer.setScissor(quadrant.x, quadrant.y, quadrant.width, quadrant.height);
            renderer.setClearColor(quadrant.color, 1);
            renderer.clear(true, true, true);
        }
        renderer.setScissorTest(false);

        metrics.threeRevision = THREE.REVISION;
        metrics.gl = {
            webgl2: isWebGL2,
            drawingBufferWidth: gl.drawingBufferWidth,
            drawingBufferHeight: gl.drawingBufferHeight,
            maxTextureSize: gl.getParameter(gl.MAX_TEXTURE_SIZE),
        };
        record("gl-painted", isWebGL2, "three=" + THREE.REVISION + "; buffer=" + gl.drawingBufferWidth + "x" + gl.drawingBufferHeight);
    };

    const startCamera = async () => {
        const video = document.getElementById("camera");
        try {
            if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
                throw new Error("getUserMedia unavailable");
            }
            cameraStream = await navigator.mediaDevices.getUserMedia({
                video: { facingMode: "environment" },
                audio: false,
            });
            video.srcObject = cameraStream;
            try {
                await video.play();
            } catch (error) {
                metrics.playError = describeError(error);
            }
            if (video.readyState < 2) {
                await new Promise((resolve, reject) => {
                    const timer = setTimeout(() => reject(new Error("camera frame timeout, readyState=" + video.readyState)), 6000);
                    video.addEventListener("loadeddata", () => {
                        clearTimeout(timer);
                        resolve();
                    }, { once: true });
                    video.addEventListener("error", () => {
                        clearTimeout(timer);
                        reject(video.error || new Error("video element error"));
                    }, { once: true });
                });
            }
            if (typeof video.requestVideoFrameCallback === "function") {
                await Promise.race([
                    new Promise((resolve) => video.requestVideoFrameCallback(() => resolve())),
                    new Promise((resolve) => setTimeout(resolve, 600)),
                ]);
            } else {
                await new Promise((resolve) => setTimeout(resolve, 300));
            }
            metrics.camera = {
                ok: video.videoWidth > 0 && video.videoHeight > 0,
                width: video.videoWidth,
                height: video.videoHeight,
                readyState: video.readyState,
                trackLabel: cameraStream.getVideoTracks()[0] ? cameraStream.getVideoTracks()[0].label : null,
            };
            record("camera-pip-live", metrics.camera.ok, "video=" + video.videoWidth + "x" + video.videoHeight + "; readyState=" + video.readyState);
        } catch (error) {
            metrics.camera = { ok: false, error: describeError(error) };
            record("camera-pip-live", false, metrics.camera.error.name + ": " + metrics.camera.error.message);
        }
    };

    window.__shotProbeStopCamera = function () {
        if (!cameraStream) return false;
        cameraStream.getTracks().forEach((track) => track.stop());
        cameraStream = null;
        try {
            document.getElementById("camera").srcObject = null;
        } catch (_) {
            // ignore
        }
        return true;
    };

    const run = async () => {
        try {
            await paintQuadrants();
        } catch (error) {
            metrics.glError = describeError(error);
            record("gl-painted", false, metrics.glError.name + ": " + metrics.glError.message);
        }
        await startCamera();
        await waitForFrame();
        await waitForFrame();

        const tag = rectInfo(document.getElementById("tag"));
        const camera = rectInfo(document.getElementById("camera-wrap"));
        metrics.viewport = {
            width: window.innerWidth,
            height: window.innerHeight,
            dpr: window.devicePixelRatio || 1,
        };
        metrics.tagRect = tag;
        metrics.cameraRect = camera;
        record("layout-geometry", tag.width > 0 && camera.width > 0, "tag=" + tag.width + "x" + tag.height + "; camera=" + camera.width + "x" + camera.height);
        metrics.readyAt = performance.now();
        window.__shotProbeReady = true;
        try {
            window.pgProbe.postMessage(JSON.stringify({
                type: "shot-ready",
                origin: location.origin,
                results,
                metrics,
            }));
        } catch (_) {
            // Host times out if the bridge is missing.
        }
    };

    window.__shotProbeReady = false;
    run();
})();
