const scale = Number(process.env.AW_TEST_CLOCK_SCALE ?? "");
const base = Number(process.env.AW_TEST_CLOCK_BASE ?? "");
const offset = Number(process.env.AW_TEST_CLOCK_OFFSET ?? "0");
if (Number.isFinite(scale) && scale > 1 && Number.isFinite(base) && Number.isFinite(offset)) {
  const realNow = Date.now.bind(Date);
  const realSetTimeout = globalThis.setTimeout.bind(globalThis);
  const realSetInterval = globalThis.setInterval.bind(globalThis);
  Date.now = () => base + offset + Math.floor((realNow() - base) * scale);
  const scaled = (ms) => (typeof ms === "number" && Number.isFinite(ms) && ms > 0 ? Math.max(5, Math.ceil(ms / scale)) : ms);
  globalThis.setTimeout = (fn, ms, ...args) => realSetTimeout(fn, scaled(ms), ...args);
  globalThis.setInterval = (fn, ms, ...args) => realSetInterval(fn, scaled(ms), ...args);
}
