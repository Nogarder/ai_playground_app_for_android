(function () {
    "use strict";

    const results = [];
    const metrics = {
        origin: location.origin,
        secureContext: window.isSecureContext === true,
        mediaDevices: !!(navigator.mediaDevices && navigator.mediaDevices.getUserMedia),
    };
    const statusElement = document.getElementById("status");
    let activeStream = null;

    const record = (name, ok, detail) => {
        results.push({
            name,
            ok: !!ok,
            detail: String(detail == null ? "" : detail).slice(0, 300),
        });
    };

    const showStatus = (text) => {
        if (statusElement) statusElement.textContent = text;
    };

    const send = (type, phaseResults) => {
        const payload = {
            type,
            origin: location.origin,
            results: phaseResults,
            metrics,
        };
        try {
            window.pgProbe.postMessage(JSON.stringify(payload));
        } catch (_) {
            // Host times out if the bridge is missing.
        }
    };

    const stopActiveStream = () => {
        if (!activeStream) return [];
        const tracks = activeStream.getVideoTracks();
        tracks.forEach((track) => track.stop());
        activeStream = null;
        return tracks;
    };

    const waitForVideoFrame = async (video) => {
        if (video.readyState < 2) {
            await new Promise((resolve, reject) => {
                const timer = setTimeout(() => {
                    reject(new Error("video frame timeout, readyState=" + video.readyState));
                }, 6000);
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
            await new Promise((resolve) => setTimeout(resolve, 350));
        }
    };

    const sampleVideoFrame = async (video) => {
        await waitForVideoFrame(video);
        const canvas = document.getElementById("snapshot");
        canvas.width = 160;
        canvas.height = 120;
        const context = canvas.getContext("2d", { willReadFrequently: true });
        context.drawImage(video, 0, 0, canvas.width, canvas.height);
        const pixels = context.getImageData(0, 0, canvas.width, canvas.height).data;
        let sum = 0;
        let minimum = 255;
        let maximum = 0;
        let samples = 0;
        for (let i = 0; i < pixels.length; i += 4) {
            const luminance = (pixels[i] + pixels[i + 1] + pixels[i + 2]) / 3;
            sum += luminance;
            if (luminance < minimum) minimum = luminance;
            if (luminance > maximum) maximum = luminance;
            samples++;
        }
        return {
            average: Number((sum / Math.max(1, samples)).toFixed(2)),
            minimum,
            maximum,
            width: canvas.width,
            height: canvas.height,
        };
    };

    const describeError = (error) => ({
        name: error && error.name ? String(error.name) : "Error",
        message: error && error.message ? String(error.message) : String(error),
        stack: error && error.stack ? String(error.stack).slice(0, 500) : "",
    });

    const runInitial = async () => {
        try {
            record("secure-context", window.isSecureContext === true, "isSecureContext=" + window.isSecureContext + "; origin=" + location.origin);
            record(
                "media-devices-supported",
                !!(navigator.mediaDevices && navigator.mediaDevices.getUserMedia),
                "getUserMedia=" + typeof (navigator.mediaDevices && navigator.mediaDevices.getUserMedia),
            );
            if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
                throw new Error("navigator.mediaDevices.getUserMedia unavailable");
            }

            showStatus("Requesting camera…");
            const stream = await navigator.mediaDevices.getUserMedia({
                video: { facingMode: "environment" },
                audio: false,
            });
            activeStream = stream;
            const video = document.getElementById("preview");
            video.srcObject = stream;
            try {
                await video.play();
            } catch (error) {
                metrics.playError = describeError(error);
            }

            const tracks = stream.getVideoTracks();
            const track = tracks[0] || null;
            metrics.videoTrackCount = tracks.length;
            metrics.streamActive = stream.active;
            metrics.videoWidth = video.videoWidth;
            metrics.videoHeight = video.videoHeight;
            metrics.readyState = video.readyState;
            metrics.track = track ? {
                label: track.label,
                enabled: track.enabled,
                muted: track.muted,
                readyState: track.readyState,
                settings: typeof track.getSettings === "function" ? track.getSettings() : {},
            } : null;

            record("camera-stream", tracks.length === 1 && stream.active === true, "tracks=" + tracks.length + "; active=" + stream.active);
            record(
                "camera-track-live",
                !!track && track.readyState === "live" && track.enabled === true,
                "label=" + (track ? track.label : "none") + "; readyState=" + (track ? track.readyState : "none"),
            );
            record(
                "camera-video-dimensions",
                video.videoWidth > 0 && video.videoHeight > 0,
                "video=" + video.videoWidth + "x" + video.videoHeight + "; readyState=" + video.readyState,
            );

            const sample = await sampleVideoFrame(video);
            metrics.frameSample = sample;
            metrics.videoWidthAfterFrame = video.videoWidth;
            metrics.videoHeightAfterFrame = video.videoHeight;
            metrics.readyStateAfterFrame = video.readyState;
            record(
                "camera-frame-nonblank",
                sample.maximum > 5 && sample.maximum - sample.minimum > 1,
                "avg=" + sample.average + "; min=" + sample.minimum + "; max=" + sample.maximum,
            );

            const stoppedTracks = stopActiveStream();
            const allEnded = stoppedTracks.length > 0 && stoppedTracks.every((item) => item.readyState === "ended");
            record("camera-stream-stopped", allEnded, "trackStates=" + stoppedTracks.map((item) => item.readyState).join(","));
            showStatus("Camera success: " + video.videoWidth + "x" + video.videoHeight + " / frame avg=" + sample.average);
            send("camera-success-report", results.slice());
        } catch (error) {
            metrics.error = describeError(error);
            record("camera-success", false, metrics.error.name + ": " + metrics.error.message);
            showStatus("Camera error: " + metrics.error.name + " " + metrics.error.message);
            send("camera-success-report", results.slice());
        }
    };

    window.__cameraProbeRunDenied = async function () {
        const phaseStart = results.length;
        stopActiveStream();
        try {
            if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
                throw new Error("navigator.mediaDevices.getUserMedia unavailable");
            }
            const stream = await navigator.mediaDevices.getUserMedia({ video: true, audio: false });
            activeStream = stream;
            const tracks = stream.getTracks();
            stopActiveStream();
            metrics.denialResult = { resolved: true, trackCount: tracks.length };
            record("camera-denial", false, "getUserMedia unexpectedly resolved; tracks=" + tracks.length);
            showStatus("Camera denial phase unexpectedly succeeded");
        } catch (error) {
            const described = describeError(error);
            metrics.denialResult = described;
            record("camera-denial", described.name === "NotAllowedError", "name=" + described.name + "; message=" + described.message);
            showStatus("Camera denied: " + described.name + " " + described.message);
        }
        send("camera-denial-report", results.slice(phaseStart));
    };

    window.__cameraProbeReady = true;
    runInitial();
})();
