import { request } from "node:http";
import { connectSpeechPeer, services } from "./speech-socket.js";

export async function localSpeechRequest(
  name: keyof typeof services, path: string, method: string, headers: Record<string, string>,
  body: Buffer | undefined, signal: AbortSignal, maxBytes: number,
): Promise<Response> {
  const socket = await connectSpeechPeer(name, signal);
  try {
    const result = await new Promise<Response>((resolve, reject) => {
      const req = request({ hostname: "127.0.0.1", port: services[name].port, path, method, headers, signal,
        createConnection: () => socket }, response => {
        let bytes = 0;
        const chunks: Buffer[] = [];
        response.on("error", reject);
        response.on("data", (chunk: Buffer) => {
          bytes += chunk.length;
          if (bytes > maxBytes) req.destroy(new Error("Local speech service returned an oversized response."));
          else chunks.push(chunk);
        });
        response.once("end", () => {
          const status = response.statusCode ?? 502;
          if (status < 200 || status > 599) { reject(new Error("Invalid local speech service response.")); return; }
          resolve(new Response([204, 205, 304].includes(status) ? null : Buffer.concat(chunks), { status }));
        });
      });
      req.once("upgrade", (_response, upgraded) => { upgraded.destroy(); reject(new Error("Unexpected protocol upgrade.")); });
      req.once("error", reject);
      req.end(body);
    });
    return result;
  } finally { socket.destroy(); }
}

export const ollamaRequest: typeof fetch = async (input, init) => {
  const url = new URL(typeof input === "string" ? input : input instanceof URL ? input.href : input.url);
  // chat: edits; tags: server start check; ps: whether the edit model is loaded (read-only).
  if (url.origin !== "http://127.0.0.1:11434" || !["/api/chat", "/api/tags", "/api/ps"].includes(url.pathname) ||
      (init?.body != null && typeof init.body !== "string")) throw new Error("Unsupported local editor request.");
  return localSpeechRequest("ollama", url.pathname, init?.method ?? "GET", Object.fromEntries(new Headers(init?.headers)),
    typeof init?.body === "string" ? Buffer.from(init.body) : undefined, init?.signal ?? AbortSignal.timeout(60_000), 1024 * 1024);
};
