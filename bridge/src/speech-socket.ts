import { execFile } from "node:child_process";
import { once } from "node:events";
import { createConnection } from "node:net";
import { promisify } from "node:util";
import { childEnvironment } from "./child-environment.js";

const run = promisify(execFile);
export const services = {
  fluidvoice: { port: 47733, id: "com.FluidApp.app", team: "V4J43B279J" },
  ollama: { port: 11434, id: "ai.ollama.ollama", team: "3MU9H2V9Y9" },
} as const;

export function connectedPeerPid(output: string, serverPort: number, clientPort: number): string {
  const normalize = (line: string) => line.replaceAll("[::ffff:127.0.0.1]", "127.0.0.1");
  const endpoint = `n127.0.0.1:${serverPort}->127.0.0.1:${clientPort}`;
  let pid: string | undefined;
  const matches = new Set<string>();
  for (const line of output.split("\n")) {
    if (line.startsWith("p")) pid = /^p[1-9][0-9]*$/u.test(line) ? line.slice(1) : undefined;
    else if (pid && normalize(line) === endpoint) matches.add(pid);
  }
  if (matches.size !== 1) throw new Error("Could not verify the local speech service connection.");
  return [...matches][0]!;
}

/** Authenticate the server end of this exact connection before giving HTTP the socket. */
export async function connectSpeechPeer(name: keyof typeof services, signal: AbortSignal) {
  const service = services[name];
  const socket = createConnection({ host: "127.0.0.1", port: service.port, signal });
  socket.on("error", () => {}); // A disconnect during the asynchronous identity check cannot send a body.
  try {
    await once(socket, "connect", { signal });
    const options = { env: childEnvironment(), timeout: 2_000, maxBuffer: 256 * 1024, signal };
    const { stdout } = await run("/usr/sbin/lsof", ["-nP", "-Fpn", "-a", "-iTCP:" + service.port, "-sTCP:ESTABLISHED"], options);
    const pid = connectedPeerPid(stdout, service.port, socket.localPort!);
    const requirement = `-R=anchor apple generic and identifier "${service.id}" and certificate leaf[subject.OU] = "${service.team}"`;
    await run("/usr/bin/codesign", ["--verify", requirement, pid], options);
    if (socket.destroyed || signal.aborted) throw new Error("Local speech service disconnected.");
    return socket;
  } catch (error) {
    socket.destroy();
    if ((error as NodeJS.ErrnoException).code === "ECONNREFUSED") throw error;
    throw new Error("Could not verify the signed local speech service. Open the official Mac app and try again.");
  }
}
