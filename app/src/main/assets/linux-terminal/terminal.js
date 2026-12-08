(() => {
  "use strict";

  const host = window.CordiActTerminal;
  const viewport = document.getElementById("terminal");
  const terminal = new Terminal({
    cursorBlink: false,
    fontFamily: "monospace",
    fontSize: 14,
    linkHandler: { activate: () => {} },
    scrollback: 2000,
    theme: { background: "#1d1d24", foreground: "#ededf2", cursor: "#aaa7ff" },
  });
  const fit = new FitAddon.FitAddon();
  terminal.loadAddon(fit);
  terminal.open(viewport);
  terminal.onData((text) => {
    if (text.length > 8192) {
      host.postMessage(JSON.stringify({ type: "input-limit" }));
      return;
    }
    host.postMessage(JSON.stringify({ type: "input", text }));
  });
  terminal.onBinary((text) => host.postMessage(JSON.stringify({ type: "binary", text: btoa(text) })));

  let lastSize = "";
  function measure() {
    fit.fit();
    const key = terminal.cols + "x" + terminal.rows;
    if (key === lastSize) return;
    lastSize = key;
    host.postMessage(JSON.stringify({ type: "size", columns: terminal.cols, rows: terminal.rows }));
  }

  host.onmessage = ({ data }) => {
    const message = JSON.parse(data);
    if (message.type === "font") {
      terminal.options.fontSize = message.size;
      measure();
    } else if (message.type === "output") {
      const bytes = Uint8Array.from(atob(message.bytes), (value) => value.charCodeAt(0));
      terminal.write(bytes, () => host.postMessage(JSON.stringify({ type: "ack", id: message.id })));
    }
  };
  new ResizeObserver(measure).observe(viewport);
  measure();
})();
