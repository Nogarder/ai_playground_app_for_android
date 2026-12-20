(() => {
    "use strict";

    const EXPECTED_ORIGIN = "https://probe-a.pg.local";
    const results = [];
    const running = document.getElementById("running");
    const list = document.getElementById("results");

    const record = (name, ok, detail) => {
        results.push({
            name,
            ok: !!ok,
            detail: String(detail == null ? "" : detail).slice(0, 240),
        });
    };

    const check = async (name, fn) => {
        try {
            const detail = await fn();
            record(name, true, detail == null ? "" : detail);
        } catch (error) {
            record(name, false, (error && (error.message || error)) || String(error));
        }
    };

    const assert = (condition, message) => {
        if (!condition) {
            throw new Error(message || "assertion failed");
        }
    };

    const bridgePresent = typeof window.pgProbe === "object" && window.pgProbe !== null;
    const sdkPresent = typeof window.__pgProbeSdk === "object" && window.__pgProbeSdk !== null;
    const nonce = "p0-v4-" + Math.random().toString(36).slice(2);
    let echoResolve;
    const echoPromise = new Promise((resolve) => {
        echoResolve = resolve;
    });

    if (bridgePresent) {
        window.pgProbe.onmessage = (event) => {
            try {
                const message = typeof event.data === "string" ? JSON.parse(event.data) : event.data;
                if (message && message.type === "bridge-echo" && message.nonce === nonce) {
                    echoResolve(message);
                }
            } catch (_) {
                // Ignore non-probe messages.
            }
        };
        try {
            window.pgProbe.postMessage(JSON.stringify({ type: "probe-echo", nonce }));
        } catch (_) {
            // The bridge-origin-object and bridge-echo checks will report this.
        }
    }

    const render = () => {
        const passed = results.filter((item) => item.ok).length;
        const allPassed = results.every((item) => item.ok);
        if (running) {
            running.textContent = "完成: " + passed + "/" + results.length + " 通过";
        }
        if (list) {
            list.textContent = "";
            results.forEach((item) => {
                const entry = document.createElement("li");
                entry.textContent = (item.ok ? "PASS " : "FAIL ") + item.name +
                    (item.detail ? " — " + item.detail : "");
                entry.style.color = item.ok ? "#1b5e20" : "#b71c1c";
                list.appendChild(entry);
            });
        }
        document.title = allPassed ? "P0-V4-PASS" : "P0-V4-FAIL";
    };

    const sendReport = () => {
        window.__p0v4Report = { origin: location.origin, results };
        if (bridgePresent) {
            try {
                window.pgProbe.postMessage(JSON.stringify({
                    type: "probe-report",
                    origin: location.origin,
                    results,
                }));
            } catch (_) {
                // No bridge means the host times out and records the failure.
            }
        }
    };

    const run = async () => {
        await check("sdk-injected-origin", () => {
            assert(sdkPresent, "window.__pgProbeSdk missing");
            assert(window.__pgProbeSdk.marker === "p0-v4-sdk", "bad sdk marker");
            assert(window.__pgProbeSdk.origin === EXPECTED_ORIGIN, "bad sdk origin");
            return window.__pgProbeSdk.origin;
        });

        await check("bridge-origin-object", () => {
            assert(bridgePresent, "window.pgProbe missing");
            return "window.pgProbe";
        });

        await check("inline-script-allowed", () => {
            assert(window.__pgProbeInline === true, "inline script did not run");
            return "window.__pgProbeInline=true";
        });

        await check("shared-lib-path", () => {
            assert(window.__pgLibLoaded === "probe-lib-1.0.0", "shared lib missing");
            return window.__pgLibLoaded;
        });

        await check("same-origin-fetch-json", async () => {
            const response = await fetch("/probe.json", { cache: "no-store" });
            assert(response.ok, "status=" + response.status);
            const body = await response.json();
            assert(body.ok === true && body.probe === "p0-v4", "bad json body");
            return JSON.stringify(body);
        });

        await check("css-mime-and-style", () => {
            const value = getComputedStyle(document.documentElement)
                .getPropertyValue("--pg-probe-color")
                .trim();
            assert(value === "rgb(10, 20, 30)", "style=" + value);
            return value;
        });

        await check("svg-image-load", () => new Promise((resolve, reject) => {
            const image = new Image();
            const timer = setTimeout(() => reject(new Error("image timeout")), 2000);
            image.onload = () => {
                clearTimeout(timer);
                resolve("naturalWidth=" + image.naturalWidth);
            };
            image.onerror = () => {
                clearTimeout(timer);
                reject(new Error("image load failed"));
            };
            image.src = "/probe-icon.svg";
        }));

        await check("wasm-streaming", async () => {
            assert(typeof WebAssembly === "object", "WebAssembly missing");
            const instantiated = await WebAssembly.instantiateStreaming(fetch("/add.wasm"), {});
            const sum = instantiated.instance.exports.add(20, 22);
            assert(sum === 42, "bad add result " + sum);
            return "add(20,22)=" + sum;
        });

        await check("module-worker", () => new Promise((resolve, reject) => {
            const worker = new Worker("/worker.js", { type: "module" });
            const timer = setTimeout(() => {
                worker.terminate();
                reject(new Error("worker timeout"));
            }, 3000);
            worker.onerror = (event) => {
                clearTimeout(timer);
                worker.terminate();
                reject(new Error("worker error: " + (event.message || "unknown")));
            };
            worker.onmessage = (event) => {
                clearTimeout(timer);
                worker.terminate();
                const message = event.data || {};
                try {
                    assert(message.type === "pong", "bad worker message " + JSON.stringify(message));
                    assert(message.sum === 5, "bad worker sum " + message.sum);
                    assert(String(message.origin).includes("probe-a.pg.local"), "bad worker origin");
                    resolve("sum=" + message.sum + ";origin=" + message.origin);
                } catch (error) {
                    reject(error);
                }
            };
            worker.postMessage({ type: "ping" });
        }));

        await check("offline-disables-websocket", () => {
            assert(typeof WebSocket === "undefined", "WebSocket=" + typeof WebSocket);
            return "typeof WebSocket=undefined";
        });

        await check("offline-disables-rtc", () => {
            assert(typeof RTCPeerConnection === "undefined", "RTCPeerConnection=" + typeof RTCPeerConnection);
            return "typeof RTCPeerConnection=undefined";
        });

        await check("external-fetch-blocked", async () => {
            let rejected = false;
            try {
                await fetch("https://probe-b.pg.local/probe.json?from=a", {
                    mode: "no-cors",
                    cache: "no-store",
                });
            } catch (_) {
                rejected = true;
            }
            assert(rejected, "external fetch unexpectedly succeeded");
            return "rejected";
        });

        await check("remote-iframe-csp-blocked", async () => {
            const violations = [];
            const listener = (event) => {
                violations.push(event.effectiveDirective || event.violatedDirective || "unknown");
            };
            document.addEventListener("securitypolicyviolation", listener);
            const frame = document.createElement("iframe");
            frame.hidden = true;
            frame.src = "https://probe-b.pg.local/storage.html";
            document.body.appendChild(frame);
            await new Promise((resolve) => setTimeout(resolve, 400));
            document.removeEventListener("securitypolicyviolation", listener);
            frame.remove();
            assert(
                violations.some((directive) => String(directive).includes("frame-src")),
                "no frame-src violation: " + JSON.stringify(violations),
            );
            return JSON.stringify(violations);
        });

        await check("bridge-echo", async () => {
            assert(bridgePresent, "bridge missing");
            const echo = await Promise.race([
                echoPromise,
                new Promise((_, reject) => setTimeout(() => reject(new Error("echo timeout")), 2500)),
            ]);
            assert(echo && echo.type === "bridge-echo" && echo.nonce === nonce, "bad echo");
            return "echo-ok";
        });

        record("self-test-complete", true, results.length + " checks");
        render();
        sendReport();
    };

    run().catch((error) => {
        record("runner-fatal", false, (error && error.message) || String(error));
        render();
        sendReport();
    });
})();
