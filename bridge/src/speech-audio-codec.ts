import { execFile } from "node:child_process";
import { mkdtemp, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { promisify } from "node:util";

const convert = promisify(execFile);

/** A bounded independent M4A packet of at most sixteen seconds, with encoder priming described by its container.
 * The voice remains Paradee; only the transport uses AAC-LC instead of raw PCM. 64 kbit/s is the encoder's highest
 * rate for 24 kHz mono: 16 s is then about 128 KB, well inside the 192 KB packet bound.
 */
export async function encodeSpeechPcm(pcm: Buffer, signal: AbortSignal): Promise<Buffer> {
  signal.throwIfAborted();
  if (!pcm.length || pcm.length > 768000 || pcm.length % 2) throw new Error("Invalid speech audio");
  const folder = await mkdtemp(join(tmpdir(), "agentic-wear-speech-"));
  try {
    const header = Buffer.alloc(44);
    header.write("RIFF", 0); header.writeUInt32LE(36 + pcm.length, 4); header.write("WAVEfmt ", 8);
    header.writeUInt32LE(16, 16); header.writeUInt16LE(1, 20); header.writeUInt16LE(1, 22);
    header.writeUInt32LE(24000, 24); header.writeUInt32LE(48000, 28);
    header.writeUInt16LE(2, 32); header.writeUInt16LE(16, 34);
    header.write("data", 36); header.writeUInt32LE(pcm.length, 40);
    const input = join(folder, "speech.wav"), output = join(folder, "speech.m4a");
    await writeFile(input, Buffer.concat([header, pcm]), { mode: 0o600, signal });
    await convert("/usr/bin/afconvert", ["-f", "m4af", "-d", "aac", "-b", "64000", input, output],
      { signal, timeout: 5000, killSignal: "SIGKILL", maxBuffer: 4096 });
    signal.throwIfAborted();
    const info = await stat(output);
    if (info.size < 32 || info.size > 192000) throw new Error("Invalid encoded speech");
    return await readFile(output, { signal });
  } finally {
    await rm(folder, { recursive: true, force: true });
  }
}
