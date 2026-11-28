/** Bounded, metadata-only native voice evidence. Never logs payloads, text,
 * credentials, tool arguments, raw protocol IDs or audio. Observation only.
 */
export class CloudVoiceDiagnostics {
  private emitted = 0;
  private finished = false;
  private readonly references = new Map<string, number>();
  private readonly counts: Record<string, number> = {};
  constructor(private readonly callId: string, private readonly now = Date.now,
    private readonly write: (value: Record<string, unknown>) => void = value => console.info(JSON.stringify(value))) {}
  observe(method: string, raw: unknown): void {
    if (this.finished || !raw || typeof raw !== "object") return;
    const p = raw as Record<string, unknown>;
    const obj = (v: unknown): Record<string, unknown> => v && typeof v === "object" ? v as Record<string, unknown> : {};
    let event: string;
    const detail: Record<string, unknown> = {};
    switch (method) {
      case "thread/realtime/transcript/done": {
        if (p.role !== "user" && p.role !== "assistant") return;
        event = `transcript.${p.role}.done`;
        const n = typeof p.text === "string" ? p.text.length : -1;
        detail.lengthBucket = n < 0 ? "missing" : n === 0 ? "empty" : n <= 16 ? "1-16" : n <= 80 ? "17-80" : "81+";
        detail.item = this.reference(p.itemId ?? p.item_id);
        break;
      }
      case "thread/realtime/itemAdded": {
        event = "native.item";
        const item = obj(p.item);
        const known = ["handoff_request", "message", "function_call", "function_call_output", "input_audio", "output_audio"];
        detail.itemType = known.includes(String(item.type)) ? item.type : "other";
        detail.item = this.reference(item.id ?? item.item_id);
        detail.handoff = this.reference(item.handoff_id);
        break;
      }
      case "turn/started": case "turn/completed":
        event = method.replace("/", "."); detail.turn = this.reference(obj(p.turn).id); break;
      case "mcpServer/elicitation/request":
        event = "permission.received"; detail.turn = this.reference(p.turnId); break;
      case "serverRequest/resolved": event = "permission.resolved"; break;
      case "thread/realtime/started": event = "native.started"; break;
      case "thread/realtime/closed": event = "native.closed"; break;
      case "thread/realtime/error": event = "native.error"; break;
      default: return;
    }
    this.counts[event] = (this.counts[event] ?? 0) + 1;
    if (this.emitted >= 96) return;
    this.emitted++;
    this.safeWrite({ message: "cloud.voice.native.diagnostic", callId: this.callId, event, seq: this.emitted, at: this.now(), ...detail });
  }
  finish(): void {
    if (this.finished) return;
    this.finished = true;
    const total = Object.values(this.counts).reduce((a, b) => a + b, 0);
    this.safeWrite({ message: "cloud.voice.native.diagnostic.summary", callId: this.callId, at: this.now(),
      counts: { ...this.counts }, emitted: this.emitted, suppressed: total - this.emitted });
    this.references.clear();
  }
  private reference(raw: unknown): number | undefined {
    if (typeof raw !== "string" || !raw || raw.length > 200) return undefined;
    const existing = this.references.get(raw);
    if (existing) return existing;
    if (this.references.size >= 128) return undefined;
    const ordinal = this.references.size + 1; this.references.set(raw, ordinal); return ordinal;
  }
  private safeWrite(value: Record<string, unknown>): void {
    try { this.write(value); } catch { /* Diagnostics must never alter call behavior. */ }
  }
}
