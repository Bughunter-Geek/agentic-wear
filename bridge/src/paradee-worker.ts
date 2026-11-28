import { childEnvironment } from "./child-environment.js";
import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";

const MAX_RESPONSE_BYTES = 257_024;
export type ParadeeWorkerConfig = { python: string; worker: string; model: string; config: string; voice: string };
type Reply = { request: number; ready?: boolean; stopped?: boolean; done?: boolean; pcm?: string; error?: string };
type Pending = { id: number; resolve: (value: Reply) => void; reject: (error: Error) => void; timer: NodeJS.Timeout };

/** Serial RPC with one bounded response. Cancellation drains an in-flight response before reuse. */
export class ParadeeWorker {
  private child?: ChildProcessWithoutNullStreams;
  private pending?: Pending;
  private buffer = Buffer.alloc(0);
  private sequence = 0;
  private tail: Promise<unknown> = Promise.resolve();
  private closed = false;
  private queued = 0;
  constructor(private readonly config: ParadeeWorkerConfig, private readonly timeoutMs = 15_000) {}

  private ensureProcess(): void {
    if (this.closed) throw new Error("Speech worker closed");
    if (this.child) return;
    const child = spawn(this.config.python, ["-I", this.config.worker, this.config.model, this.config.config, this.config.voice],
      { env: childEnvironment(), stdio: ["pipe", "pipe", "pipe"] });
    this.child = child;
    child.stderr.resume(); // Never log user text, PCM or interpreter diagnostics.
    child.stdin.on("error", () => { if (this.child === child) this.fail(new Error("Speech worker input failed")); });
    child.on("error", () => { if (this.child === child) this.fail(new Error("Speech worker unavailable")); });
    child.on("close", () => { if (this.child === child) this.fail(new Error("Speech worker exited")); });
    child.stdout.on("data", (bytes: Buffer) => {
      if (this.child !== child) return;
      if (this.buffer.length + bytes.length > MAX_RESPONSE_BYTES) { this.fail(new Error("Speech response exceeded limit")); return; }
      this.buffer = Buffer.concat([this.buffer, bytes]);
      const end = this.buffer.indexOf(10);
      if (end < 0) return;
      const pending = this.pending;
      try {
        if (!pending || end !== this.buffer.length - 1) throw new Error("Unexpected speech response");
        const reply = JSON.parse(this.buffer.subarray(0, end).toString("utf8")) as Reply;
        if (reply.request !== pending.id) throw new Error("Speech response identity changed");
        this.buffer = Buffer.alloc(0); this.pending = undefined; clearTimeout(pending.timer);
        if (reply.error) pending.reject(new Error("Speech synthesis failed")); else pending.resolve(reply);
      } catch { this.fail(new Error("Invalid speech response")); }
    });
  }

  request(op: "ping" | "start" | "next" | "stop", token?: string, text?: string, signal?: AbortSignal): Promise<Reply> {
    if (this.closed || this.queued >= 8) return Promise.reject(new Error("Speech worker is closed or busy"));
    this.queued++;
    const run = this.tail.catch(() => undefined).then(async () => {
      signal?.throwIfAborted(); this.ensureProcess();
      const id = ++this.sequence;
      const response = new Promise<Reply>((resolve, reject) => {
        const timer = setTimeout(() => this.fail(new Error("Speech worker timed out")), this.timeoutMs);
        this.pending = { id, resolve, reject, timer };
        this.child!.stdin.write(JSON.stringify({ request: id, op, token, text }) + "\n");
      });
      // Do not release the serial queue on abort: a late old response must be consumed first.
      const reply = await response;
      signal?.throwIfAborted();
      return reply;
    });
    const counted = run.finally(() => { this.queued--; });
    this.tail = counted;
    return counted;
  }

  async prepare(): Promise<void> {
    if (!(await this.request("ping")).ready) { this.close(); throw new Error("Speech worker not ready"); }
  }

  private fail(error: Error): void {
    const pending = this.pending; this.pending = undefined;
    if (pending) { clearTimeout(pending.timer); pending.reject(error); }
    const child = this.child; this.child = undefined; this.buffer = Buffer.alloc(0);
    if (child && child.exitCode === null && child.signalCode === null) {
      child.stdin.destroy(); child.kill("SIGTERM");
      const kill = setTimeout(() => { if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL"); }, 1000);
      kill.unref();
    }
  }

  close(): void { this.closed = true; this.fail(new Error("Speech worker closed")); }
}
