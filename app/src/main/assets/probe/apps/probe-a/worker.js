self.onmessage = async (event) => {
    try {
        if (!event.data || event.data.type !== "ping") {
            return;
        }
        const response = await fetch("/add.wasm");
        const instance = await WebAssembly.instantiateStreaming(response, {});
        self.postMessage({
            type: "pong",
            sum: instance.instance.exports.add(2, 3),
            origin: self.location.origin,
        });
    } catch (error) {
        self.postMessage({ type: "error", error: String(error) });
    }
};
