// Exercise the packaged module with an in-memory browser. Never connect or place a call.
import assert from "node:assert/strict";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

export async function checkExplicitCallPolicy(moduleUrl = new URL("../dist/native-dot-voice.js", import.meta.url)) {
  const { NativeDotVoice } = await import(moduleUrl.href);
  const commands = [], delivered = [];
  const voice = new NativeDotVoice({
    configuredDot: id => id === "dot" ? { title: "Policy fixture" } : null,
    nativeVoiceAvailable: () => true,
    voiceCommand: command => commands.push(command),
  }, async payload => { delivered.push(payload); }, () => 1000);
  const sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111";
  assert.equal(voice.capability("dot").nativeDotPreparation, false, "Automatic preparation must remain disabled");
  assert.equal(voice.capability("dot").realtimeApiAvailable, true, "Explicit calls must remain available");
  for (const id of ["warm-1", "warm-2"])
    assert.throws(() => voice.start(id, "dot", sdp, true), /Automatic call preparation is disabled/);
  assert.equal(voice.active, false); assert.equal(commands.length, 0);
  voice.start("explicit", "dot", sdp);
  assert.equal(commands[0]?.action, "start");
  for (const id of ["explicit", "late-warm"])
    assert.throws(() => voice.start(id, "dot", sdp, true), /Automatic call preparation is disabled/);
  assert.equal(voice.owns("explicit"), true); assert.equal(commands.length, 1);
  for (const state of ["accepted", "answer", "active"])
    await voice.event({ callId: "explicit", threadId: "dot", state, ...(state === "answer" ? { sdp } : {}) });
  assert.deepEqual(delivered.map(p => p.kind), ["live.answer", "live.ready"]);
  await voice.stop("explicit"); voice.start("next", "dot", sdp);
  await voice.stop("explicit");
  assert.equal(voice.owns("next"), true); await voice.stop("next");
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  await checkExplicitCallPolicy(process.argv[2] ? pathToFileURL(resolve(process.argv[2])) : undefined);
  console.log("Explicit-call policy passed: no automatic calls; explicit lifecycle and ownership preserved.");
}
