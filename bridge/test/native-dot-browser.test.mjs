import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import vm from 'node:vm';
import { JSDOM } from 'jsdom';

async function fixture({ workletPostFailure = false, targetUrl = 'https://chatgpt.com/dots/home', physicalStream = false, leaseClock = false, captureSets = null, physicalTracks = 1 } = {}) {
  const handlers = new Map(), events = [], tracks = [], requests = [], responses = [], controls = [], timers = [];
  let microphoneRequests = 0, localResumes = 0, fetches = 0, now = 100;
  let wall = Date.now();
  const intervals = [];
  class LeaseDate extends Date { static now() { return wall; } }
  const observers = [];
  class Observer {
    constructor(callback) { this.callback = callback; this.closed = false; observers.push(this); }
    observe(options) { assert.equal(JSON.stringify(options), '{"entryTypes":["resource"]}'); }
    disconnect() { this.closed = true; }
  }
  const makeTrack = () => { const track = new class extends EventTarget { kind = 'audio'; stopped = false; get readyState() { return this.stopped ? 'ended' : 'live'; } stop() { this.stopped = true; } }(); tracks.push(track); return track; };
  const stream = (count = 1) => { const values = Array.from({ length: count }, makeTrack); return { getTracks: () => values, getAudioTracks: () => values, clone: stream }; };
  class Context {
    createMediaStreamDestination() { return { stream: stream() }; }
    createMediaStreamSource() { return {}; }
    resume() { localResumes++; return Promise.resolve(); }
    close() { return Promise.resolve(); }
  }
  class Worklet {
    constructor(context, name) {
      this.context = context; this.name = name; this.messages = [];
      this.port = { postMessage: (...values) => {
        if (workletPostFailure && values[0]?.type === 'release') throw new DOMException('Port rejected the message', 'DataCloneError');
        this.messages.push(values);
      } };
    }
  }
  class Peer extends EventTarget {
    state = 'new';
    iceConnectionState = 'new'; signalingState = 'stable'; remoteDescription = null; senders = []; offers = 0;
    get connectionState() { return this.state; }
    getSenders() { return this.senders; }
    async createOffer() { this.offers++; return { type: 'offer', sdp: offer }; }
    close() { this.state = 'closed'; }
  }
  const response = { ok: true, status: 200, privateBody: 'PRIVATE_RESPONSE' };
  const window = { RTCPeerConnection: Peer, AudioContext: Context, AudioWorkletNode: Worklet, Request, PerformanceObserver: Observer, performance: { now: () => now },
    setTimeout(callback, delay, ...args) { const timer = { callback, delay, args, due: now + delay, cleared: false }; timers.push(timer); return timer; },
    clearTimeout(timer) { if (timer) timer.cleared = true; },
    addEventListener(name, handler) { handlers.set(name, handler); }, postMessage(message) { events.push(message.event); },
    async fetch(...args) { fetches++; requests.push(args); const next = responses.shift();
      if (next instanceof Error) throw next;
      return typeof next === 'function' ? next(...args) : next || response; } };
  const location = { href: targetUrl, origin: 'https://chatgpt.com' };
  class ObservedSet extends Set { constructor(...args) { super(...args); captureSets?.push(this); } }
  const sandbox = { ...(captureSets ? { Set: ObservedSet } : {}), window, location, Event, MessageEvent, EventTarget, DOMException, URL, TextDecoder, navigator: { mediaDevices: {
    getUserMedia() { microphoneRequests++; return Promise.resolve(physicalStream ? stream(physicalTracks) : 'physical'); } } },
    document: { body: null, querySelectorAll: () => controls.map(control => {
      control.closest ??= () => null; control.getClientRects ??= () => [{}]; return control;
    }) }, getComputedStyle: node => ({ display: 'block', visibility: 'visible', opacity: '1', ...node.fixtureStyle }), Date: leaseClock ? LeaseDate : Date,
    setInterval(callback) { const timer = { callback, cleared: false }; intervals.push(timer); return timer; },
    clearInterval(timer) { if (timer) timer.cleared = true; }, setTimeout: window.setTimeout, clearTimeout: window.clearTimeout };
  vm.runInNewContext(await readFile(new URL('../../browser-receiver/extension/remote-peer.js', import.meta.url), 'utf8'), sandbox);
  vm.runInNewContext(await readFile(new URL('../../browser-receiver/extension/voice-timing.js', import.meta.url), 'utf8'), sandbox);
  vm.runInNewContext(await readFile(new URL('../../browser-receiver/extension/native-allocation.js', import.meta.url), 'utf8'), sandbox);
  vm.runInNewContext(await readFile(new URL('../../browser-receiver/extension/voice-hook.js', import.meta.url), 'utf8'), sandbox);
  const command = value => handlers.get('message')({ source: window, origin: location.origin,
    data: { type: 'aw.native.voice.command', command: value } });
  return { window, sandbox, command, events, tracks, response, requests, responses, controls,
    click: (label, isTrusted = true) => handlers.get('click')({ isTrusted, target: { closest: () => ({ getAttribute: () => label }) } }),
    microphoneRequests: () => microphoneRequests, localResumes: () => localResumes,
    fetches: () => fetches, advance: ms => { now += ms; }, observers, timers,
    elapseLease(ms) { wall += ms; for (const timer of intervals) if (!timer.cleared) timer.callback(); },
    pauseLease(ms) { wall += ms; },
    tick(ms) { now += ms; for (const timer of timers.filter(t => !t.cleared && t.due <= now).sort((a, b) => a.due - b.due)) {
      timer.cleared = true; timer.callback(...timer.args);
    } },
    resource(entry, observer = observers.at(-1)) { observer.callback({ getEntries: () => [entry] }); } };
}
const offer = 'v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111';
async function nativeInput(f, name = 'codex-realtime-buffered-audio') {
  const input = await f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true });
  const graph = new f.window.AudioContext(); graph.createMediaStreamSource(input);
  return new f.window.AudioWorkletNode(graph, name);
}

test('delegated capture never opens the Mac mic and only its unused input graph is virtualized', async () => {
  const f = await fixture();
  assert.equal(await f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true }), 'physical');
  f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  const input = await f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true });
  assert.equal(f.microphoneRequests(), 1);
  assert.equal(f.events.find(e => e.state === 'progress').progressStage, 'capture');
  await assert.rejects(f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true, video: true }), { name: 'NotAllowedError' });
  const graph = new f.window.AudioContext(); graph.createMediaStreamSource(input); await graph.resume();
  assert.equal(f.localResumes(), 0);
  const other = new f.window.AudioContext(); await other.resume();
  assert.equal(f.localResumes(), 1);
  f.command({ action: 'stop', callId: 'foreign' });
  assert.equal(f.events.filter(e => e.state === 'closed').length, 0);
  f.command({ action: 'stop', callId: 'owned' });
  assert.ok(f.tracks.every(track => track.stopped));
  await assert.rejects(graph.resume(), { name: 'AbortError' });
  assert.throws(() => other.createMediaStreamSource(input), { name: 'AbortError' });
  await f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true });
  assert.equal(f.microphoneRequests(), 2);
});

test('native acceptance follows the native input release after real media/channel and attachment dispatch', async () => {
  const f = await fixture();
  f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  const input = await nativeInput(f);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  assert.equal(f.events.find(e => e.progressStage === 'peer').state, 'progress');
  await peer.setLocalDescription(await peer.createOffer());
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 2, peerState: 'connected', iceState: 'connected', channelState: 'open' } });
  await applied;
  assert.equal(f.events.some(e => e.state === 'active'), false);
  const response = await f.window.fetch('/backend-api/tbo/PRIVATE_OWNER/voice/calls/PRIVATE_CALL/attach', { method: 'POST', headers: { Authorization: 'PRIVATE_CREDENTIAL' } });
  assert.equal(response, f.response);
  assert.equal(f.events.some(e => e.state === 'active'), false, 'HTTP success does not replace native input release');
  input.port.postMessage({ type: 'release' });
  assert.equal(f.events.filter(e => e.state === 'active').length, 1);
  const timing = f.events.find(e => e.state === 'active');
  assert.equal(Number.isInteger(timing.elapsedMs), true);
  for (const key of ['peerMs', 'attachStartMs', 'attachEndMs']) assert.equal(Number.isInteger(timing.setupTiming[key]), true);
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'failed', iceState: 'failed', channelState: 'closed' } });
  assert.equal(peer.connectionState, 'connected');
  assert.equal(JSON.stringify(f.events).includes('PRIVATE_'), false);
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(peer.connectionState, 'closed');
});

test('an existing unrelated browser peer prevents reserving a Watch call', async () => {
  const f = await fixture();
  const personal = new f.window.RTCPeerConnection();
  f.command({ action: 'start', callId: 'watch', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).state, 'failed');
  assert.equal(personal.connectionState, 'new');
});

test('cancelled silent preparation is retired even when the native caller does not close it', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true });
  const cached = new f.window.RTCPeerConnection();
  const preparation = cached.createOffer();
  await assert.rejects(preparation, { name: 'AbortError' });
  assert.equal(cached.offers, 0); assert.equal(cached.connectionState, 'closed');
  f.command({ action: 'start', callId: 'watch', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).state, 'accepted'); assert.equal(f.microphoneRequests(), 0);
});
test('native hangup can create its next empty peer during cleanup across three immediate Watch calls', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true });
  for (let attempt = 0; attempt < 3; attempt++) {
    const callId = `owned-${attempt}`;
    f.command({ action: 'start', callId, sdp: offer, expiresAt: Date.now() + 45000 });
    assert.equal(f.events.at(-1).state, 'accepted');
    await nativeInput(f);
    const peer = new f.window.RTCPeerConnection();
    f.command({ action: 'control', callId });
    let cached, preparation;
    f.controls.push({ isConnected: true, disabled: false,
      getAttribute: name => name === 'aria-label' ? 'Hang up' : null,
      click() {
        cached = new f.window.RTCPeerConnection();
        preparation = assert.rejects(cached.createOffer(), { name: 'AbortError' });
        f.controls.length = 0;
      } });
    assert.doesNotThrow(() => f.command({ action: 'stop', callId }));
    f.tick(1000); await preparation;
    assert.equal(peer.connectionState, 'closed');
    assert.equal(cached.connectionState, 'closed'); assert.equal(cached.offers, 0);
    assert.equal(f.events.some(e => e.callId === callId && e.state === 'failed'), false);
    assert.equal(f.events.at(-1).blockedReason, null);
    assert.equal(f.microphoneRequests(), 0); assert.equal(f.fetches(), 0);
  }
  assert.equal(f.events.filter(e => e.state === 'closed').length, 3);
});

test('failed native startup releases its media and allows a fresh explicit Watch attempt', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true });
  f.command({ action: 'start', callId: 'failed', sdp: offer, expiresAt: Date.now() + 45000 });
  await nativeInput(f); const oldPeer = new f.window.RTCPeerConnection();
  f.tick(45000);
  assert.equal(f.events.some(e => e.callId === 'failed' && e.state === 'failed'), true);
  assert.equal(oldPeer.connectionState, 'closed'); assert.ok(f.tracks.every(t => t.stopped));
  f.command({ action: 'start', callId: 'retry', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).state, 'accepted');
  const newPeer = new f.window.RTCPeerConnection();
  assert.notEqual(newPeer.connectionState, 'closed');
  f.command({ action: 'stop', callId: 'failed' });
  assert.notEqual(newPeer.connectionState, 'closed', 'late cleanup must not close the new attempt');
  f.command({ action: 'stop', callId: 'retry' });
  assert.equal(newPeer.connectionState, 'closed'); assert.equal(f.microphoneRequests(), 0);
});

test('retiring cancelled preparation does not retire a separate unrelated peer', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true });
  const unrelated = new f.window.RTCPeerConnection();
  const cached = new f.window.RTCPeerConnection();
  await assert.rejects(cached.createOffer(), { name: 'AbortError' });
  assert.equal(cached.connectionState, 'closed');
  assert.equal(unrelated.connectionState, 'new');
  f.command({ action: 'start', callId: 'watch', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).state, 'failed');
  assert.equal(unrelated.connectionState, 'new');
});
test('verified selection can arrive after a native idle offer begins', async () => {
  const f = await fixture(); const cached = new f.window.RTCPeerConnection();
  const preparation = cached.createOffer().catch(error => { cached.close(); throw error; });
  f.command({ action: 'query', disableIdlePreparation: true });
  await assert.rejects(preparation, { name: 'AbortError' }); assert.equal(cached.offers, 0);
});
test('explicitly unselected Dot preparation resumes without waiting', async () => {
  const f = await fixture(); const cached = new f.window.RTCPeerConnection();
  const preparation = cached.createOffer(); f.command({ action: 'query', disableIdlePreparation: false });
  assert.equal((await preparation).sdp, offer); assert.equal(cached.offers, 1);
});
test('a native cache kept before the Dot was confirmed is retired once it is, so the Watch can call again', async () => {
  const f = await fixture(); const cached = new f.window.RTCPeerConnection();
  const preparation = cached.createOffer(); f.command({ action: 'query', disableIdlePreparation: false }); // a visible page, Dot not yet confirmed
  assert.equal((await preparation).sdp, offer); assert.equal(f.events.at(-1).blockedReason, 'browser-peer-present');
  f.command({ action: 'query', disableIdlePreparation: true });
  assert.equal(cached.connectionState, 'closed'); assert.equal(f.events.at(-1).blockedReason, null);
  f.command({ action: 'start', callId: 'watch', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).state, 'accepted');
});
test('confirming the Dot never retires a personal call that is already running', async () => {
  const f = await fixture(); const personal = new f.window.RTCPeerConnection();
  const pending = personal.createOffer(); f.command({ action: 'query', disableIdlePreparation: false }); await pending;
  f.controls.push({ isConnected: true, getAttribute: () => 'Hang up', getClientRects: () => [{}] });
  f.command({ action: 'query', disableIdlePreparation: true });
  assert.notEqual(personal.connectionState, 'closed');
});
test('unresolved selection at the deadline retires the native cache before a late Watch selection', async () => {
  const f = await fixture(); const cached = new f.window.RTCPeerConnection();
  const preparation = cached.createOffer().catch(error => { cached.close(); throw error; });
  f.tick(1000); await assert.rejects(preparation, { name: 'AbortError' });
  f.command({ action: 'query', disableIdlePreparation: true });
  f.command({ action: 'start', callId: 'watch', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(cached.offers, 0); assert.equal(cached.connectionState, 'closed');
  assert.equal(f.events.at(-1).state, 'accepted');
});
test('a personal call beginning during selection discovery keeps its native offer', async () => {
  const f = await fixture(); const personal = new f.window.RTCPeerConnection(); const pending = personal.createOffer();
  f.controls.push({ isConnected: true, getAttribute: () => 'Hang up', getClientRects: () => [{}] });
  f.command({ action: 'query', disableIdlePreparation: true });
  assert.equal((await pending).sdp, offer); assert.equal(personal.offers, 1);
});
test('a trusted personal Start call is preserved even before its Hang up control renders', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true }); f.click('Start call');
  const personal = new f.window.RTCPeerConnection(); assert.equal((await personal.createOffer()).sdp, offer);
  f.click('Hang up'); personal.close(); const cached = new f.window.RTCPeerConnection();
  await assert.rejects(cached.createOffer(), { name: 'AbortError' }); cached.close();
});
test('synthetic Start call clicks do not masquerade as a personal call', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true }); f.click('Start call', false);
  const cached = new f.window.RTCPeerConnection(); await assert.rejects(cached.createOffer(), { name: 'AbortError' }); cached.close();
});
test('personal microphone input, a remote answer and an active transport cannot be deferred', async () => {
  for (const state of ['microphone', 'answer', 'connected', 'sender']) {
    const f = await fixture({ physicalStream: state === 'microphone' });
    f.command({ action: 'query', disableIdlePreparation: true });
    if (state === 'microphone') await f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true });
    const personal = new f.window.RTCPeerConnection();
    if (state === 'answer') personal.remoteDescription = { type: 'answer', sdp: offer };
    if (state === 'connected') personal.state = 'connected';
    if (state === 'sender') personal.senders = [{ track: { kind: 'audio', readyState: 'live' } }];
    assert.equal((await personal.createOffer()).sdp, offer, state);
    assert.equal(personal.offers, 1, state); assert.notEqual(personal.connectionState, 'closed', state);
    f.command({ action: 'start', callId: 'watch', sdp: offer, expiresAt: Date.now() + 45000 });
    assert.equal(f.events.at(-1).state, 'failed', state);
  }
});
test('a new idle cache waits for the previous Hang up control to retire before offering', async () => {
  const f=await fixture(); f.command({action:'query',disableIdlePreparation:true});
  f.controls.push({isConnected:true,getAttribute:()=> 'Hang up',getClientRects:()=>[{}]});
  const cached=new f.window.RTCPeerConnection();
  const pending=cached.createOffer().catch(error=>{cached.close();throw error;});
  assert.equal(cached.offers,0);
  f.controls.length=0;f.tick(1000);
  await assert.rejects(pending,{name:'AbortError'});
  assert.equal(cached.connectionState,'closed');assert.equal(cached.offers,0);
  f.command({action:'start',callId:'next',sdp:offer,expiresAt:Date.now()+45000});
  assert.equal(f.events.at(-1).state,'accepted');
});
test('a persistent personal Hang up control retains its native offer after the bounded wait', async () => {
  const f=await fixture();f.command({action:'query',disableIdlePreparation:true});
  f.controls.push({isConnected:true,getAttribute:()=> 'Hang up',getClientRects:()=>[{}]});
  const personal=new f.window.RTCPeerConnection();const pending=personal.createOffer();
  f.tick(1000);assert.equal((await pending).sdp,offer);assert.equal(personal.offers,1);
  assert.notEqual(personal.connectionState,'closed');
});
test('a personal call beginning while the previous control settles keeps its native offer', async () => {
  const f=await fixture();f.command({action:'query',disableIdlePreparation:true});
  f.controls.push({isConnected:true,getAttribute:()=> 'Hang up',getClientRects:()=>[{}]});
  const personal=new f.window.RTCPeerConnection();const pending=personal.createOffer();
  f.controls.length=0;f.click('Start call');f.tick(1000);
  assert.equal((await pending).sdp,offer);assert.equal(personal.offers,1);
});
test('the Dot preparation policy never affects native cloud chat offers', async () => {
  const f = await fixture({ targetUrl: 'https://chatgpt.com/local/11111111-1111-4111-8111-111111111111' });
  f.command({ action: 'query', disableIdlePreparation: true }); const peer = new f.window.RTCPeerConnection();
  assert.equal((await peer.createOffer()).sdp, offer); assert.equal(peer.offers, 1);
});

const createUrl = 'https://chatgpt.com/backend-api/tbo/PRIVATE_OWNER/voice/calls';
function resource(name = createUrl, overrides = {}) {
  return { name, entryType: 'resource', initiatorType: 'fetch', startTime: 100, fetchStart: 100,
    duration: 16000, domainLookupStart: 110, domainLookupEnd: 130, connectStart: 130, connectEnd: 400,
    secureConnectionStart: 200, requestStart: 450, responseStart: 16080, responseEnd: 16100,
    workerStart: 0, serverTiming: [{ name: 'PRIVATE_NAME', description: 'PRIVATE_DESCRIPTION' }], ...overrides };
}
test('HTTP timings distinguish queue, connection and response waits without extra requests or private data', async () => {
  const f = await fixture();
  f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  f.response.headers = { get(key) { assert.equal(key, 'x-envoy-upstream-service-time'); return '15000.4'; } };
  await f.window.fetch(createUrl, { body: 'PRIVATE_SDP', headers: { Authorization: 'PRIVATE_CREDENTIAL' } });
  f.resource(resource('https://other.example/voice/calls'));
  f.resource(resource(createUrl, { startTime: 99 }));
  assert.equal(f.events.some(e => e.state === 'timing'), false);
  f.resource(resource());
  const timings = f.events.filter(e => e.state === 'timing');
  assert.equal(timings.length, 1);
  assert.deepEqual(JSON.parse(JSON.stringify(timings[0].httpTiming)), { phase: 'create', totalMs: 16000,
    dnsMs: 20, connectMs: 270, tlsMs: 200, responseWaitMs: 15630, downloadMs: 20, serverMs: 15000, queueMs: 60,
    allocationMode: 'unchanged', statusCode: 200 });
  assert.equal(JSON.stringify(f.events).includes('PRIVATE_'), false);
  f.resource(resource());
  assert.equal(f.events.filter(e => e.state === 'timing').length, 1);
  assert.equal(f.fetches(), 1); assert.equal(f.microphoneRequests(), 0);
  assert.equal(f.events.some(e => e.state === 'active'), false);
});
test('timing cleanup rejects old call entries, zero timestamps stay unknown, and absent server duration is not zero', async () => {
  const f = await fixture();
  f.command({ action: 'start', callId: 'old', sdp: offer, expiresAt: Date.now() + 45000 });
  await f.window.fetch(createUrl); const oldObserver = f.observers.at(-1);
  f.command({ action: 'stop', callId: 'old' });
  assert.equal(oldObserver.closed, true);
  f.advance(200);
  f.command({ action: 'start', callId: 'next', sdp: offer, expiresAt: Date.now() + 45000 });
  await f.window.fetch(createUrl);
  f.resource(resource(), oldObserver);
  f.resource(resource(createUrl, { startTime: 300, duration: 20, fetchStart: 0, domainLookupStart: 0,
    domainLookupEnd: 0, connectStart: 0, connectEnd: 0, secureConnectionStart: 0, requestStart: 0, responseStart: 0, responseEnd: 0 }));
  const timing = f.events.find(e => e.state === 'timing');
  assert.equal(timing.callId, 'next');
  assert.deepEqual(JSON.parse(JSON.stringify(timing.httpTiming)), { phase: 'create', totalMs: 20, allocationMode: 'unchanged', statusCode: 200 });
  assert.equal(f.fetches(), 2);
});
test('an observer completion before fetch resolves waits for the response metadata', async () => {
  const f = await fixture();
  f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  let finish;
  f.responses.push(() => new Promise(resolve => { finish = resolve; }));
  const pending = f.window.fetch(createUrl);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(f.requests.length, 1);
  f.resource(resource());
  assert.equal(f.events.some(e => e.state === 'timing'), false);
  finish(f.response);
  await pending;
  assert.equal(f.events.filter(e => e.state === 'timing').length, 1);
});

const startOwned = f => f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
async function connectOwned(f) {
  startOwned(f);
  const input = await nativeInput(f);
  const peer = new f.window.RTCPeerConnection(), channel = peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'connected', iceState: 'completed', channelState: 'open' } });
  await applied;
  await f.window.fetch('/backend-api/tbo/PRIVATE_OWNER/voice/calls/PRIVATE_CALL/attach', { method: 'POST' });
  input.port.postMessage({ type: 'release' });
  assert.equal(f.events.at(-1).state, 'active');
  return { peer, channel };
}
test('healthy media survives a 63-second control pause and resumes its same owned call after revalidation', async () => {
  const f = await fixture({ leaseClock: true }); const { peer, channel } = await connectOwned(f);
  f.elapseLease(45001); f.elapseLease(17999);
  assert.equal(peer.connectionState, 'connected'); assert.equal(channel.readyState, 'open');
  assert.equal(f.events.some(e => e.state === 'closed'), false);
  f.command({ action: 'heartbeat', callId: 'owned', continuityConfirmed: true });
  assert.equal(f.events.at(-1).heartbeatAgeMs, 63000);
  f.elapseLease(44000);
  assert.equal(peer.connectionState, 'connected'); assert.equal(channel.readyState, 'open');
  assert.equal(f.microphoneRequests(), 0);
});
test('queued unconfirmed heartbeats cannot extend active grace or revive its expired owner', async () => {
  const f = await fixture({ leaseClock: true }); const { peer } = await connectOwned(f);
  f.elapseLease(45001);
  f.command({ action: 'heartbeat', callId: 'owned' });
  f.elapseLease(17999); f.command({ action: 'heartbeat', callId: 'owned' });
  assert.equal(peer.connectionState, 'connected');
  f.command({ action: 'start', callId: 'other', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).state, 'failed'); // Owner is retained, never stolen during grace.
  f.elapseLease(27000);
  assert.equal(peer.connectionState, 'closed');
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.reason, 'control-grace-expired');
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.heartbeatAgeMs, 90000);
  f.command({ action: 'heartbeat', callId: 'owned', continuityConfirmed: true });
  assert.equal(f.events.filter(e => e.callId === 'owned' && e.state === 'closed').length, 1);
});
test('revalidation before a delayed timer preserves media, while explicit stop during grace remains immediate', async () => {
  const f = await fixture({ leaseClock: true }); const { peer } = await connectOwned(f);
  f.pauseLease(63000); f.command({ action: 'heartbeat', callId: 'owned', continuityConfirmed: true });
  f.elapseLease(1); assert.equal(peer.connectionState, 'connected');
  f.elapseLease(50000); assert.equal(peer.connectionState, 'connected');
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(peer.connectionState, 'closed');
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.reason, 'control-stop');
});
test('abandoned active ownership closes at 90s and late commands cannot close a personal call', async () => {
  const f = await fixture({ leaseClock: true }); const { peer, channel } = await connectOwned(f);
  f.elapseLease(45001);
  assert.equal(peer.connectionState, 'connected'); assert.equal(channel.readyState, 'open');
  f.elapseLease(44999);
  assert.equal(channel.readyState, 'closed'); assert.equal(peer.connectionState, 'closed');
  const terminal = f.events.findLast(e => e.state === 'closed');
  assert.equal(terminal.stopDiagnostics.reason, 'control-grace-expired');
  assert.equal(terminal.stopDiagnostics.heartbeatAgeMs, 90000);
  const personal = new f.window.RTCPeerConnection();
  f.command({ action: 'heartbeat', callId: 'owned' });
  f.command({ action: 'stop', callId: 'owned' });
  f.elapseLease(1000);
  assert.equal(f.events.filter(e => e.state === 'closed').length, 1);
  assert.notEqual(personal.connectionState, 'closed');
  assert.equal(f.microphoneRequests(), 0);
});
test('a delayed but in-lease heartbeat preserves the active channel; peer closure keeps a distinct reason', async () => {
  const f = await fixture({ leaseClock: true }); const { peer, channel } = await connectOwned(f);
  for (let i = 0; i < 3; i++) {
    f.elapseLease(44000); f.command({ action: 'heartbeat', callId: 'owned' });
    assert.equal(channel.readyState, 'open'); assert.equal(peer.connectionState, 'connected');
  }
  channel.close();
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.reason, 'remote-peer-closed');
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.heartbeatAgeMs, 0);
  assert.equal(f.events.filter(e => e.state === 'closed').length, 1);
});
test('a queued heartbeat after a 63-second browser pause cannot revive an expired ownership lease', async () => {
  const f = await fixture({ leaseClock: true }); startOwned(f);
  f.pauseLease(63000); // Heartbeat message is processed before the overdue timer.
  f.command({ action: 'heartbeat', callId: 'owned' });
  assert.equal(f.events.findLast(e => e.callId === 'owned').state, 'closed');
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.reason, 'heartbeat-expired');
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.heartbeatAgeMs, 63000);
  f.command({ action: 'heartbeat', callId: 'owned' });
  assert.equal(f.events.filter(e => e.state === 'closed').length, 1);
});
test('failed transport during continuity grace closes immediately with its distinct stop cause', async () => {
  const f = await fixture({ leaseClock: true }); startOwned(f);
  const input = await nativeInput(f);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'connected', iceState: 'completed', channelState: 'open' } });
  await applied;
  await f.window.fetch('/backend-api/tbo/PRIVATE_OWNER/voice/calls/PRIVATE_CALL/attach', { method: 'POST' });
  input.port.postMessage({ type: 'release' });
  assert.equal(f.events.at(-1).state, 'active');
  const hangup = { isConnected: true, disabled: false, getAttribute: () => 'Hang up', click() { this.clicked = true; } };
  f.controls.push(hangup);
  f.elapseLease(45000);
  assert.equal(peer.connectionState, 'connected');
  f.elapseLease(1);
  assert.equal(peer.connectionState, 'connected');
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 2, peerState: 'failed', iceState: 'failed', channelState: 'closed' } });
  assert.equal(peer.connectionState, 'closed'); assert.equal(hangup.clicked, true);
  const closed = f.events.findLast(e => e.state === 'closed');
  assert.equal(closed.state, 'closed');
  assert.equal(closed.stopDiagnostics.reason, 'remote-peer-closed');
  assert.equal(closed.stopDiagnostics.heartbeatAgeMs, 45001);
  assert.equal(JSON.stringify(closed).includes('PRIVATE_'), false);
  assert.equal(f.microphoneRequests(), 0);
});
test('only the current call heartbeat renews its unchanged lease; receipt diagnostics are sampled', async () => {
  const f = await fixture({ leaseClock: true }); startOwned(f);
  f.elapseLease(10000); f.command({ action: 'heartbeat', callId: 'owned' });
  assert.equal(f.events.at(-1).heartbeatAgeMs, 10000);
  f.elapseLease(10000); f.command({ action: 'heartbeat', callId: 'owned' });
  assert.equal(f.events.filter(e => e.state === 'heartbeat').length, 1);
  f.elapseLease(30001); f.command({ action: 'heartbeat', callId: 'foreign' });
  assert.equal(f.events.some(e => e.state === 'closed'), false);
  f.elapseLease(15000);
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.heartbeatAgeMs, 45001);
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.reason, 'heartbeat-expired');
});
test('native attachment waits for a delayed Watch to install its answer', async () => {
  const f = await fixture(); startOwned(f);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  let watchApplied = false;
  const init = { method: 'POST', headers: { Authorization: 'PRIVATE_CREDENTIAL' } };
  f.responses.push(() => watchApplied ? f.response : new Response('', { status: 502 }));
  const startup = (async () => {
    await peer.setRemoteDescription({ type: 'answer', sdp: offer });
    return f.window.fetch(createUrl + '/PRIVATE_CALL/attach', init);
  })();
  await new Promise(setImmediate);
  assert.equal(f.events.filter(e => e.state === 'answer').length, 1);
  assert.equal(peer.currentRemoteDescription, null);
  assert.equal(peer.pendingRemoteDescription.sdp, offer);
  assert.equal(peer.signalingState, 'have-local-offer');
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'new', iceState: 'new', channelState: 'connecting' } });
  f.advance(6000); await new Promise(setImmediate);
  assert.equal(f.requests.length, 0, 'forwarding the SDP must not start the backend attachment budget');
  watchApplied = true;
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 2, peerState: 'connecting', iceState: 'checking', channelState: 'connecting' } });
  assert.equal(await startup, f.response);
  assert.equal(peer.currentRemoteDescription.sdp, offer);
  assert.equal(peer.pendingRemoteDescription, null);
  assert.equal(peer.signalingState, 'stable');
  assert.equal(f.requests.length, 1); assert.equal(f.requests[0][1], init);
  assert.equal(f.events.some(e => e.state === 'active'), false, 'SDP application does not prove usable voice');
  assert.equal(f.microphoneRequests(), 0);
});
test('foreign, stale or pre-answer transport cannot complete the pending native SDP operation', async () => {
  const f = await fixture(); startOwned(f);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  let complete = false; applied.then(() => { complete = true; });
  const connected = { seq: 1, peerState: 'connected', iceState: 'completed', channelState: 'open' };
  f.command({ action: 'transport', callId: 'foreign', transport: connected });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 2, peerState: 'connecting', iceState: 'new', channelState: 'connecting' } });
  f.command({ action: 'transport', callId: 'owned', transport: connected });
  await new Promise(setImmediate); assert.equal(complete, false);
  await assert.rejects(peer.setRemoteDescription({ type: 'answer', sdp: offer }), { name: 'TypeError' });
  f.command({ action: 'transport', callId: 'owned', transport: { ...connected, seq: 3 } });
  await applied; assert.equal(complete, true);
});
test('stop, transport failure and the finite startup deadline reject pending SDP without attaching', async () => {
  for (const ending of ['stop', 'failed', 'deadline']) {
    const f = await fixture(); startOwned(f);
    const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
    await peer.setLocalDescription(await peer.createOffer());
    const startup = (async () => {
      await peer.setRemoteDescription({ type: 'answer', sdp: offer });
      return f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
    })();
    const rejected = assert.rejects(startup, { name: 'AbortError' });
    if (ending === 'deadline') f.tick(45000);
    else if (ending === 'failed') f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'failed', iceState: 'failed', channelState: 'connecting' } });
    else f.command({ action: 'stop', callId: 'owned' });
    await rejected;
    f.command({ action: 'transport', callId: 'owned', transport: { seq: 2, peerState: 'connected', iceState: 'completed', channelState: 'open' } });
    assert.equal(f.requests.length, 0); assert.equal(peer.connectionState, 'closed');
    assert.equal(peer.pendingRemoteDescription, null);
  }
});
test('cancellation during the applied-answer callback cannot attach the retired native call', async () => {
  const f = await fixture(); startOwned(f);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  peer.addEventListener('signalingstatechange', () => {
    if (peer.signalingState === 'stable') f.command({ action: 'stop', callId: 'owned' });
  });
  const startup = (async () => {
    await peer.setRemoteDescription({ type: 'answer', sdp: offer });
    return f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  })();
  const rejected = assert.rejects(startup, { name: 'AbortError' });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'connecting', iceState: 'checking', channelState: 'connecting' } });
  await rejected;
  assert.equal(f.requests.length, 0); assert.equal(peer.connectionState, 'closed');
});
test('native startup can attach after a slow 28-second allocation without ending connected Watch media', async () => {
  const f = await fixture(); startOwned(f);
  const input = await nativeInput(f);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  let complete, timer;
  const startup = Promise.race([new Promise(resolve => { complete = resolve; }), new Promise((_, reject) => {
    timer = f.window.setTimeout(() => reject(Error('Your dot’s voice connection timed out')), 20000);
  })]).finally(() => f.window.clearTimeout(timer));
  f.tick(28000); const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'connected', iceState: 'connected', channelState: 'open' } });
  await applied;
  f.tick(4000);
  assert.equal(f.events.some(e => e.state === 'active'), false, 'media alone still cannot release Watch input');
  await f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  input.port.postMessage({ type: 'release' });
  complete(); await startup;
  assert.equal(f.events.filter(e => e.state === 'active').length, 1);
  assert.equal(peer.connectionState, 'connected');
  f.tick(15000); assert.equal(peer.connectionState, 'connected');
  f.command({ action: 'stop', callId: 'owned' }); assert.equal(peer.connectionState, 'closed');
  assert.equal(f.microphoneRequests(), 0);
});
test('an owned native startup that never completes still fails at a finite deadline', async () => {
  const f = await fixture(); startOwned(f); new f.window.RTCPeerConnection();
  const startup = new Promise((_, reject) => {
    f.window.setTimeout(() => reject(Error('Your dot’s voice connection timed out')), 20000);
  });
  f.tick(45000);
  await assert.rejects(startup, /Your dot’s voice connection timed out/);
  f.command({ action: 'stop', callId: 'owned' }); assert.ok(f.tracks.every(track => track.stopped));
});
test('personal calls and unrelated browser timers keep their native deadline and arguments', async () => {
  const f = await fixture(); const timeout = () => Error('Your dot’s voice connection timed out');
  assert.equal(f.window.setTimeout(timeout, 20000).delay, 20000);
  startOwned(f);
  assert.equal(f.window.setTimeout(timeout, 20000).delay, 20000, 'a reservation without native media is insufficient');
  new f.window.RTCPeerConnection();
  const unrelated = () => Error('An unrelated operation timed out');
  const timer = f.window.setTimeout(unrelated, 20000, 'argument');
  assert.equal(timer.delay, 20000); assert.deepEqual(timer.args, ['argument']);
  assert.equal(f.window.setTimeout(timeout, 5000).delay, 5000);
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(f.window.setTimeout(timeout, 20000).delay, 20000);
});
test('an ended native startup is cancelled before a peer exists and recursive closure is harmless', async () => {
  const f = await fixture(); let cancelled = 0;
  f.controls.push({ isConnected: true, disabled: false, getAttribute: () => 'Hang up', click() {
    cancelled++; f.command({ action: 'stop', callId: 'owned' });
  } });
  startOwned(f); f.command({ action: 'control', callId: 'owned' });
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(cancelled, 1); assert.equal(f.events.filter(e => e.state === 'closed').length, 1);
  assert.equal(f.microphoneRequests(), 0); assert.ok(f.tracks.every(track => track.stopped));
});
test('a stale stop cannot click the native control of a newer call', async () => {
  const f = await fixture(); let cancelled = 0;
  const hangup = { isConnected: true, disabled: false, getAttribute: () => 'Hang up', click() { cancelled++; } };
  f.controls.push(hangup);
  startOwned(f); f.command({ action: 'stop', callId: 'owned' });
  assert.equal(cancelled, 0, 'reservation alone must not cancel a native call');
  f.command({ action: 'start', callId: 'next', sdp: offer, expiresAt: Date.now() + 45000 });
  f.command({ action: 'control', callId: 'next' });
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(cancelled, 0);
  f.command({ action: 'stop', callId: 'next' }); assert.equal(cancelled, 1);
});
test('native cancellation exceptions still release every owned media resource', async () => {
  const f = await fixture(); startOwned(f);
  await f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true });
  const peer = new f.window.RTCPeerConnection();
  f.controls.push({ isConnected: true, disabled: false, getAttribute: () => 'Hang up', click() { throw new Error('fixture native stop failure'); } });
  assert.throws(() => f.command({ action: 'stop', callId: 'owned' }), /fixture native stop failure/);
  assert.equal(peer.connectionState, 'closed'); assert.ok(f.tracks.every(track => track.stopped));
  assert.equal(f.events.filter(e => e.state === 'closed').length, 1);
});
test('failed previous-call cleanup is reported instead of silently waiting for capture', async () => {
  const f = await fixture(); startOwned(f);
  const response = new Response('', { status: 503 }); f.responses.push(response);
  assert.equal(await f.window.fetch(createUrl + '/PRIVATE_CALL/stop', { method: 'POST' }), response);
  assert.equal(f.events.find(e => e.state === 'progress').progressStage, 'cleanup');
  assert.equal(f.events.at(-1).statusCode, 503);
  assert.equal(f.fetches(), 1); assert.equal(f.microphoneRequests(), 0);
});
const createInit = () => ({ method: 'POST', body: JSON.stringify({ sdp: offer, debug_prompt_overrides: { fixture: true } }),
  headers: { Authorization: 'PRIVATE_CREDENTIAL', 'ChatGPT-Account-Id': 'PRIVATE_ACCOUNT' }, credentials: 'include' });
test('the requested Watch allocation preserves the native direct-call mode, SDP and authentication', async () => {
  const f = await fixture(); startOwned(f);
  const init = createInit(), originalBody = init.body;
  const response = await f.window.fetch(createUrl, init);
  assert.equal(response, f.response); assert.equal(f.requests.length, 1);
  const body = JSON.parse(f.requests[0][1].body);
  assert.deepEqual(body, JSON.parse(originalBody));
  assert.equal(f.requests[0][1], init);
  assert.equal(f.requests[0][1].headers, init.headers);
  assert.equal(f.requests[0][1].credentials, init.credentials); assert.equal(init.body, originalBody);
  f.resource(resource());
  assert.equal(f.events.find(e => e.state === 'timing').httpTiming.allocationMode, 'standard');
  assert.equal(f.events.some(e => e.state === 'active'), false);
  assert.equal(f.microphoneRequests(), 0);
  assert.equal(JSON.stringify(f.events).includes('PRIVATE_'), false);
});
test('Request bodies stay unconsumed and native direct-call errors cannot cause another allocation', async () => {
  const f = await fixture(); startOwned(f);
  const input = new Request(createUrl, createInit());
  const denied = new Response(JSON.stringify({ detail: "Your dot's voice task is still active" }), { status: 409 });
  f.responses.push(denied);
  assert.equal(await f.window.fetch(input), denied);
  assert.equal(f.requests.length, 1); assert.equal(input.bodyUsed, false);
  assert.equal(f.requests[0][0], input);
  assert.deepEqual(JSON.parse(await input.clone().text()), JSON.parse(createInit().body));
  assert.equal(f.requests[0][0].headers.get('Authorization'), 'PRIVATE_CREDENTIAL');
  assert.equal(f.events.at(-1).state, 'failed');
  assert.equal(f.events.at(-1).statusCode, 409);
});
test('an explicitly selected native preparation mode is preserved without rewriting or fallback', async () => {
  const f = await fixture(); startOwned(f);
  const native = await nativeInput(f);
  const init = { ...createInit(), body: JSON.stringify({ sdp: offer, instant_connect: true }) };
  await f.window.fetch(createUrl, init);
  assert.equal(f.requests[0][1], init);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'connected', iceState: 'connected', channelState: 'open' } });
  await applied;
  assert.equal(f.events.some(e => e.state === 'active'), false);
  await f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  native.port.postMessage({ type: 'release' });
  assert.equal(f.events.find(e => e.state === 'active').allocationMode, 'instant');
});

async function endpoint(f, channelState = 'open') {
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'connected', iceState: 'connected', channelState } });
  await applied;
  return peer;
}
test('native input release overlaps pending attachment without inventing media or channel readiness', async () => {
  const f = await fixture(); startOwned(f);
  const input = await nativeInput(f); await endpoint(f, 'connecting');
  let finish;
  f.responses.push(() => new Promise(resolve => { finish = resolve; }));
  const pending = f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  input.port.postMessage({ type: 'release' });
  assert.equal(f.events.some(e => e.state === 'active'), false, 'connected media does not prove channel readiness');
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 2, peerState: 'connected', iceState: 'completed', channelState: 'open' } });
  const ready = f.events.filter(e => e.state === 'active');
  assert.equal(ready.length, 1);
  assert.equal(Number.isInteger(ready[0].setupTiming.attachStartMs), true);
  assert.equal(ready[0].setupTiming.attachEndMs, undefined, 'attachment HTTP result remains pending');
  assert.equal(f.requests.length, 1); assert.equal(f.microphoneRequests(), 0);
  f.advance(3119); finish(f.response); assert.equal(await pending, f.response);
  input.port.postMessage({ type: 'release' });
  assert.equal(f.events.filter(e => e.state === 'active').length, 1);
  f.tick(30000); assert.equal(f.events.some(e => e.state === 'failed'), false);
});
test('native policy that withholds input until attachment remains authoritative', async () => {
  const f = await fixture(); startOwned(f);
  const input = await nativeInput(f); await endpoint(f);
  let finish;
  f.responses.push(() => new Promise(resolve => { finish = resolve; }));
  const pending = f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  f.advance(3119); assert.equal(f.events.some(e => e.state === 'active'), false);
  finish(f.response); await pending;
  assert.equal(f.events.some(e => e.state === 'active'), false);
  input.port.postMessage({ type: 'release' });
  assert.equal(f.events.filter(e => e.state === 'active').length, 1);
});
test('personal graphs, unknown processors, non-release messages and stale owned releases cannot activate a call', async () => {
  const f = await fixture();
  const personal = new f.window.AudioWorkletNode(new f.window.AudioContext(), 'codex-realtime-buffered-audio');
  startOwned(f); const input = await nativeInput(f), unknown = await nativeInput(f, 'another-processor');
  await endpoint(f); await f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  personal.port.postMessage({ type: 'release' }); unknown.port.postMessage({ type: 'release' });
  input.port.postMessage.call(personal.port, { type: 'release' });
  input.port.postMessage({ type: 'mute', muted: false }); input.port.postMessage({ type: 'release', extra: true });
  assert.equal(f.events.some(e => e.state === 'active'), false);
  f.command({ action: 'stop', callId: 'owned' });
  startOwned(f); const current = await nativeInput(f); await endpoint(f);
  await f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  input.port.postMessage({ type: 'release' }); assert.equal(f.events.some(e => e.state === 'active'), false);
  current.port.postMessage({ type: 'release' }); assert.equal(f.events.filter(e => e.state === 'active').length, 1);
});
test('a native release rejected by its port cannot announce readiness', async () => {
  const f = await fixture({ workletPostFailure: true }); startOwned(f);
  const input = await nativeInput(f); await endpoint(f);
  await f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  assert.throws(() => input.port.postMessage({ type: 'release' }), { name: 'DataCloneError' });
  assert.equal(f.events.some(e => e.state === 'active'), false);
});
test('attachment failure after native activation still propagates and cannot release a later call', async () => {
  for (const result of [new Response('', { status: 503 }), new TypeError('network unavailable')]) {
    const f = await fixture(); startOwned(f);
    const input = await nativeInput(f); await endpoint(f);
    let finish, fail;
    f.responses.push(() => new Promise((resolve, reject) => { finish = resolve; fail = reject; }));
    const pending = f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
    input.port.postMessage({ type: 'release' }); assert.equal(f.events.filter(e => e.state === 'active').length, 1);
    if (result instanceof Error) { fail(result); await assert.rejects(pending, error => error === result); }
    else { finish(result); assert.equal(await pending, result); }
    assert.equal(f.events.at(-1).state, 'failed');
    assert.equal(f.events.at(-1).statusCode, result instanceof Error ? 0 : 503);
    f.command({ action: 'stop', callId: 'owned' });
    const active = f.events.filter(e => e.state === 'active').length;
    startOwned(f); input.port.postMessage({ type: 'release' });
    assert.equal(f.events.filter(e => e.state === 'active').length, active);
    assert.equal(f.microphoneRequests(), 0);
  }
});
test('attachment that hangs after native activation still closes at the finite deadline', async () => {
  const f = await fixture(); startOwned(f);
  const input = await nativeInput(f), peer = await endpoint(f);
  let finish;
  f.responses.push(() => new Promise(resolve => { finish = resolve; }));
  const pending = f.window.fetch(createUrl + '/PRIVATE_CALL/attach', { method: 'POST' });
  input.port.postMessage({ type: 'release' }); assert.equal(f.events.filter(e => e.state === 'active').length, 1);
  f.tick(45000);
  assert.equal(f.events.some(e => e.state === 'failed'), true); assert.equal(peer.connectionState, 'closed');
  assert.ok(f.tracks.every(track => track.stopped));
  const active = f.events.filter(e => e.state === 'active').length;
  startOwned(f); finish(f.response); await pending; input.port.postMessage({ type: 'release' });
  assert.equal(f.events.filter(e => e.state === 'active').length, active);
});
test('unknown conflicts, allocated responses, rate limits and server errors never issue another allocation', async () => {
  for (const [status, detail, headers] of [[409, 'Unknown conflict', {}], [409, 'Another voice call is active', { Location: '/PRIVATE_CALL' }],
    [429, 'Another voice call is active', {}], [503, 'Another voice call is active', {}], [403, 'Forbidden', {}]]) {
    const f = await fixture(); startOwned(f);
    const error = new Response(JSON.stringify({ detail }), { status, headers }); f.responses.push(error);
    assert.equal(await f.window.fetch(createUrl, createInit()), error);
    assert.equal(f.requests.length, 1); assert.equal(f.events.at(-1).state, 'failed');
    assert.equal(f.events.at(-1).statusCode, status);
  }
});
test('a network failure never retries the possibly allocated call', async () => {
  const f = await fixture(); startOwned(f);
  const error = new TypeError('network unavailable'); f.responses.push(error);
  await assert.rejects(f.window.fetch(createUrl, createInit()), error);
  assert.equal(f.requests.length, 1); assert.equal(f.events.at(-1).statusCode, 0);
});
test('malformed or oversized denial data leaves the original native failure visible without another request', async () => {
  for (const text of ['not JSON', JSON.stringify({ detail: 'Another voice call is active', extra: 'x'.repeat(4096) })]) {
    const f = await fixture(); startOwned(f);
    const response = new Response(text, { status: 409 }); f.responses.push(response);
    assert.equal(await f.window.fetch(createUrl, createInit()), response);
    assert.equal(f.requests.length, 1); assert.equal(f.events.at(-1).state, 'failed');
  }
});
test('cancelling during Request body preparation prevents even the first allocation', async () => {
  const f = await fixture(); startOwned(f); let release;
  class DelayedRequest extends Request {
    clone() { const request = super.clone(); request.text = () => new Promise(resolve => { release = resolve; }); return request; }
  }
  const pending = f.window.fetch(new DelayedRequest(createUrl, createInit()));
  f.command({ action: 'stop', callId: 'owned' }); release(createInit().body);
  await assert.rejects(pending, { name: 'AbortError' });
  assert.equal(f.requests.length, 0);
});
test('a native denial response is returned untouched, without inspecting or retrying its body', async () => {
  const f = await fixture(); startOwned(f); let controller;
  const body = new ReadableStream({ start(value) { controller = value; } });
  const response = new Response(body, { status: 409 });
  f.responses.push(response);
  assert.equal(await f.window.fetch(createUrl, createInit()), response);
  assert.equal(f.requests.length, 1);
  assert.equal(response.bodyUsed, false);
  f.command({ action: 'stop', callId: 'owned' });
  controller.enqueue(new TextEncoder().encode(JSON.stringify({ detail: 'Another voice call is closing' }))); controller.close();
  assert.equal(response.bodyUsed, false);
  assert.equal(f.requests.length, 1);
});
test('other browser requests and mismatched offers retain their native behavior', async () => {
  const f = await fixture();
  const personal = createInit(); await f.window.fetch(createUrl, personal);
  assert.equal(f.requests[0][1], personal);
  startOwned(f);
  const otherUrl = 'https://other.example/backend-api/tbo/fixture/voice/calls';
  await f.window.fetch(otherUrl, personal); assert.equal(f.requests[1][1], personal);
  const foreign = { ...personal, body: JSON.stringify({ sdp: offer + '\r\na=FOREIGN' }) };
  await f.window.fetch(createUrl, foreign); assert.equal(f.requests[2][1], foreign);
  const nativeInstant = { ...personal, body: JSON.stringify({ sdp: offer, instant_connect: true }) };
  f.responses.push(new Response(JSON.stringify({ detail: 'Another voice call is active' }), { status: 409 }));
  await f.window.fetch(createUrl, nativeInstant);
  assert.equal(f.requests.length, 4); assert.equal(f.requests[3][1], nativeInstant);
});

const controllerSource = await readFile(new URL('../../browser-receiver/extension/voice-controller.js', import.meta.url), 'utf8');
const contentSource = await readFile(new URL('../../browser-receiver/extension/content.js', import.meta.url), 'utf8');
const dotNamespace = '11111111111111111111111111111111';
function controllerPage(targetUrl = 'https://chatgpt.com/dots/home') {
  const dom = new JSDOM(`<main><button data-orbit-profile-trigger="true" aria-label="Open Lumen’s profile"></button>
    <article class="message-row" data-message-id="${dotNamespace}~${dotNamespace}~CalpicoMessage~Sentinel_${'a'.repeat(32)}">
      <div class="message-body">Previous reply<button data-action="reply">Reply</button></div></article>
    <div class="ProseMirror" contenteditable="true" aria-label="Message"></div><button aria-label="Start call"></button></main>`,
  { url: targetUrl, runScripts: 'outside-only' });
  const observations = [], commands = []; let listener, clears = 0;
  const w = dom.window;
  Object.defineProperty(w.HTMLElement.prototype, 'innerText', { get() { return this.textContent; } });
  // JSDOM has no layout. Supply rendered geometry; native Chrome provides it.
  w.HTMLElement.prototype.getClientRects = function () {
    return this.closest('[hidden],[inert],[data-fixture-unrendered]') ? [] : [{ width: 36, height: 36 }];
  };
  const clear = w.clearInterval.bind(w);
  w.clearInterval = id => { clears++; clear(id); };
  w.chrome = { storage: { local: { get: async () => ({ dotSelection: { namespace: '1'.repeat(32), profileLabel: 'Lumen’s profile' } }) } }, runtime: { id: 'extension', sendMessage(value) { observations.push(value); return Promise.resolve(); },
    onMessage: { addListener(value) { listener = value; }, removeListener() { listener = null; } } } };
  w.postMessage = value => { commands.push(value.command); };
  const announce = available => w.dispatchEvent(new w.MessageEvent('message', { source: w, origin: w.location.origin,
    data: { type: 'aw.native.voice.event', event: { state: 'available', available } } }));
  w.eval(controllerSource);
  return { dom, w, observations, commands, announce, clears: () => clears,
    signal: command => listener(command, { id: 'extension' }, () => {}) };
}

test('pending selection discovery never advertises an explicitly unselected preparation policy', async () => {
  const f = controllerPage(); let policy = null;
  try {
    const controller = f.w.AgenticWearVoiceController.create({documentId:'document',url:f.w.location.href,
      identity:()=>null,idlePreparationPolicy:()=>policy,changed() {}});
    assert.equal(f.commands.at(-1).disableIdlePreparation, null);
    policy=false; controller.available(); assert.equal(f.commands.at(-1).disableIdlePreparation, false);
    policy=null; controller.available(); assert.equal(f.commands.at(-1).disableIdlePreparation, null);
    policy=true; controller.available(); assert.equal(f.commands.at(-1).disableIdlePreparation, true);
    controller.stop();
  } finally { f.dom.window.close(); }
});
test('storage discovery in the real content script stays pending until the saved Dot is verified', async () => {
  const f = controllerPage(); let resolveSelection;
  try {
    f.w.chrome.storage.local.get=()=>new Promise(resolve=>{resolveSelection=resolve;});
    f.w.eval(contentSource);
    assert.equal(f.commands.at(-1).disableIdlePreparation, null);
    f.announce(true);
    resolveSelection({dotSelection:{namespace:dotNamespace,profileLabel:'Lumen’s profile'}});
    await new Promise(resolve=>f.w.setTimeout(resolve,0));
    assert.equal(f.commands.at(-1).disableIdlePreparation, true);
    assert.ok(!f.commands.some(command=>command.disableIdlePreparation===false));
    f.w.__agenticWearCloudReceiver.stop();
  } finally { f.dom.window.close(); }
});
test('controller teardown is idempotent, stops polling and cannot reschedule a retired observer', async () => {
  const f = controllerPage(); let changes = 0;
  try {
    const controller = f.w.AgenticWearVoiceController.create({ documentId: 'document', url: f.w.location.href,
      identity: () => dotNamespace, changed() { changes++; } });
    f.announce(false); assert.equal(changes, 0);
    f.announce(true); f.announce(true); assert.equal(changes, 1); assert.equal(controller.available(), true);
    controller.cancel(); assert.equal(controller.available(), true);
    const beforeStop = changes;
    controller.stop(); controller.stop(); f.announce(true);
    assert.equal(changes, beforeStop); assert.equal(f.clears(), 1); assert.equal(controller.available(), false);
    assert.equal(await controller.command({ documentId: 'document', url: f.w.location.href, action: 'start', expiresAt: Date.now() + 1000 }), false);
  } finally { f.dom.window.close(); }
});

function acknowledgeStarts(f, beforeAcceptance = () => {}) {
  f.w.postMessage = value => {
    f.commands.push(value.command);
    if (value.command.action === 'start') {
      beforeAcceptance();
      queueMicrotask(() => f.w.dispatchEvent(new f.w.MessageEvent('message', { source: f.w, origin: f.w.location.origin,
        data: { type: 'aw.native.voice.event', event: { state: 'accepted', callId: value.command.callId } } })));
    }
  };
}
const startController = f => f.w.AgenticWearVoiceController.create({ documentId: 'document', url: f.w.location.href,
  identity: () => dotNamespace, changed() {} });
const controllerStart = f => ({ documentId: 'document', url: f.w.location.href,
  action: 'start', callId: 'owned', threadId: 'dot:lumen', sdp: offer, expiresAt: Date.now() + 10000 });

test('stop selects the rendered Hang up control, not a retired hidden duplicate', async () => {
  const f = await fixture();
  f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  f.command({ action: 'control', callId: 'owned' });
  let hiddenClicks = 0, visibleClicks = 0;
  const control = (visible, click) => ({ isConnected: true, disabled: false,
    getAttribute: name => name === 'aria-label' ? 'Hang up' : null,
    closest: () => null, getClientRects: () => visible ? [{}] : [], click });
  f.controls.push(control(false, () => hiddenClicks++), control(true, () => visibleClicks++));
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(hiddenClicks, 0); assert.equal(visibleClicks, 1);
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(visibleClicks, 1, 'late stop cannot click a newer personal call');
});

test('transparent native panels cannot divert Hang up or retain an idle preparation peer', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true });
  let retiredClicks = 0, actualClicks = 0;
  const faded = { fixtureStyle: { opacity: '0' } };
  const retired = { isConnected: true, disabled: false, parentElement: faded,
    getAttribute: name => name === 'aria-label' ? 'Hang up' : null, click() { retiredClicks++; } };
  f.controls.push(retired);
  const idle = new f.window.RTCPeerConnection();
  const preparing = idle.createOffer(); f.tick(1000);
  await assert.rejects(preparing, { name: 'AbortError' });
  assert.equal(idle.offers, 0);
  f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  f.command({ action: 'control', callId: 'owned' });
  f.controls.push({ ...retired, parentElement: null, click() { actualClicks++; } });
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(retiredClicks, 0); assert.equal(actualClicks, 1);
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.nativeControl, 'clicked');
  assert.equal(f.microphoneRequests(), 0);
});

test('stop reports a missed native control while still releasing Watch media', async () => {
  const f = await fixture();
  f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  await nativeInput(f); const peer = new f.window.RTCPeerConnection();
  let clicks = 0;
  f.controls.push({ isConnected: true, disabled: true, getAttribute: () => 'Hang up', click() { clicks++; } });
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(clicks, 0); assert.equal(peer.connectionState, 'closed');
  assert.ok(f.tracks.every(track => track.stopped));
  assert.equal(f.events.findLast(e => e.state === 'closed').stopDiagnostics.nativeControl, 'unavailable');
});

test('three background Watch hangups dispatch native stop without frames, focus or delayed clicks', async () => {
  const f = await fixture(); f.sandbox.document.visibilityState = 'hidden';
  f.command({ action: 'query', disableIdlePreparation: true });
  let stops = 0;
  for (let i = 0; i < 3; i++) {
    const callId = 'background-' + i;
    f.command({ action: 'start', callId, sdp: offer, expiresAt: Date.now() + 45000 });
    await nativeInput(f); const peer = new f.window.RTCPeerConnection();
    f.command({ action: 'control', callId });
    let preparation;
    f.controls.push({ isConnected: true, disabled: false, getClientRects: () => [],
      getAttribute: name => name === 'aria-label' ? 'Hang up' : null,
      click() {
        stops++; f.controls.length = 0;
        // Native teardown constructs its next empty cache synchronously.
        const next = new f.window.RTCPeerConnection();
        preparation = assert.rejects(next.createOffer(), { name: 'AbortError' });
      } });
    f.command({ action: 'stop', callId });
    assert.equal(stops, i + 1); assert.equal(peer.connectionState, 'closed');
    await preparation;
    const diagnostics = f.events.findLast(e => e.state === 'closed').stopDiagnostics;
    assert.equal(diagnostics.nativeControl, 'clicked-background');
    assert.equal(diagnostics.documentVisibility, 'hidden');
    assert.equal(diagnostics.controlState, 'hidden');
    f.controls.push({ isConnected: true, disabled: false, getAttribute: () => 'Hang up', click() { stops++; } });
    f.command({ action: 'stop', callId }); f.tick(60000);
    assert.equal(stops, i + 1, 'late cleanup never clicks a newer personal control');
    f.controls.length = 0;
  }
  assert.equal(f.microphoneRequests(), 0);
});

test('background hidden-control stopping requires an unambiguous enabled control and our live Dot peer', async () => {
  for (const scenario of ['foreground', 'ambiguous', 'disabled', 'no-peer', 'closed-peer', 'physical-input', 'other-page', 'cloud']) {
    const f = await fixture({ physicalStream: true,
      targetUrl: scenario === 'cloud' ? 'https://chatgpt.com/local/00000000-0000-0000-0000-000000000001' : undefined });
    f.sandbox.document.visibilityState = scenario === 'foreground' ? 'visible' : 'hidden';
    const physical = scenario === 'physical-input' ? await f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true }) : null;
    f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
    await nativeInput(f);
    const peer = scenario === 'no-peer' ? null : new f.window.RTCPeerConnection();
    f.command({ action: 'control', callId: 'owned' });
    if (scenario === 'other-page') f.sandbox.location.href += '?changed';
    if (scenario === 'closed-peer') peer.close();
    let clicks = 0;
    const control = { isConnected: true, disabled: scenario === 'disabled', getClientRects: () => [],
      getAttribute: name => name === 'aria-label' ? (scenario === 'cloud' ? 'End voice chat' : 'Hang up') : null,
      click() { clicks++; } };
    f.controls.push(control);
    if (scenario === 'ambiguous') f.controls.push({ ...control });
    f.command({ action: 'stop', callId: 'owned' }); f.tick(60000);
    assert.equal(clicks, 0, scenario);
    if (physical) assert.equal(physical.getAudioTracks()[0].readyState, 'live');
  }
});

function controllerEvent(f, event) {
  f.w.dispatchEvent(new f.w.MessageEvent('message', { source: f.w, origin: f.w.location.origin,
    data: { type: 'aw.native.voice.event', event } }));
}
function retiredCallPanel(f) {
  const portal = f.w.document.createElement('div');
  portal.setAttribute('data-pip-obstacle', 'orbit-call');
  portal.innerHTML = '<section role="region" aria-label="Call controls"><button aria-label="Hang up"></button></section>';
  f.w.document.body.append(portal);
  return portal;
}
test('native idle toolbar permits three background redials while the old call portal awaits an animation frame', async () => {
  const f = controllerPage(); let controller;
  try {
    Object.defineProperty(f.w.document, 'visibilityState', { value: 'hidden' });
    const toolbar = f.w.document.querySelector('[aria-label="Start call"]');
    toolbar.setAttribute('aria-pressed', 'false');
    let starts = 0, staleClicks = 0;
    toolbar.onclick = () => { starts++; toolbar.setAttribute('aria-label', 'Hang up'); };
    acknowledgeStarts(f); controller = startController(f); f.announce(true);
    for (let i = 0; i < 3; i++) {
      assert.equal(controller.readiness(), 'ready');
      assert.equal(await controller.command({ ...controllerStart(f), callId: 'background-' + i }), true);
      assert.equal(await controller.command({ ...controllerStart(f), action: 'stop', callId: 'background-' + i }), true);
      // Native session becomes inactive immediately; the portalled panel keeps
      // its enabled control until its source panel's exit animation completes.
      toolbar.setAttribute('aria-label', 'Start call');
      retiredCallPanel(f).querySelector('button').onclick = () => staleClicks++;
      f.announce(true);
    }
    assert.equal(controller.readiness(), 'ready');
    assert.equal(starts, 3); assert.equal(staleClicks, 0);
    assert.equal(f.w.document.querySelectorAll('[aria-label="Call controls"]').length, 3);
    // A failed reservation may recover through the same native idle evidence.
    acknowledgeStarts(f, () => controllerEvent(f, { callId: 'failed', state: 'failed' }));
    assert.equal(await controller.command({ ...controllerStart(f), callId: 'failed' }), false);
    acknowledgeStarts(f);
    assert.equal(await controller.command({ ...controllerStart(f), callId: 'recovered' }), true);
    assert.equal(starts, 4);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('retired call portal requires unambiguous enabled unpressed native toolbar and no browser media', async () => {
  for (const scenario of ['missing', 'disabled', 'aria-disabled', 'pressed', 'unspecified-pressed', 'hidden', 'dialog', 'ambiguous', 'live-toolbar', 'browser-peer', 'cloud']) {
    const f = controllerPage(scenario === 'cloud' ? 'https://chatgpt.com/local/00000000-0000-0000-0000-000000000001' : undefined);
    let controller;
    try {
      const toolbar = f.w.document.querySelector('[aria-label="Start call"]');
      toolbar.setAttribute('aria-pressed', 'false'); retiredCallPanel(f);
      if (scenario === 'missing') toolbar.remove();
      if (scenario === 'disabled') toolbar.disabled = true;
      if (scenario === 'aria-disabled') toolbar.setAttribute('aria-disabled', 'true');
      if (scenario === 'pressed') toolbar.setAttribute('aria-pressed', 'true');
      if (scenario === 'unspecified-pressed') toolbar.removeAttribute('aria-pressed');
      if (scenario === 'hidden') toolbar.hidden = true;
      if (scenario === 'dialog') toolbar.parentElement.setAttribute('role', 'dialog');
      if (scenario === 'ambiguous') toolbar.after(toolbar.cloneNode(true));
      if (scenario === 'live-toolbar') { const stop = toolbar.cloneNode(); stop.setAttribute('aria-label', 'Hang up'); toolbar.after(stop); }
      if (scenario === 'cloud') {
        toolbar.setAttribute('aria-label', 'Start voice chat');
        f.w.document.querySelector('[aria-label="Hang up"]').setAttribute('aria-label', 'End voice chat');
      }
      acknowledgeStarts(f); controller = startController(f); f.announce(true);
      if (scenario === 'browser-peer') controllerEvent(f, { state: 'available', available: true, blockedReason: 'browser-peer-present' });
      assert.equal(controller.available(), false, scenario);
      assert.equal(await controller.command(controllerStart(f)), false, scenario);
      assert.equal(f.commands.some(command => command.action === 'start'), false, scenario);
    } finally { controller?.stop(); f.dom.window.close(); }
  }
});

test('post-reservation native idle evidence is checked again before clicking through a retired portal', async () => {
  const f = controllerPage(); let controller;
  try {
    const toolbar = f.w.document.querySelector('[aria-label="Start call"]');
    toolbar.setAttribute('aria-pressed', 'false'); retiredCallPanel(f);
    let clicks = 0; toolbar.onclick = () => clicks++;
    acknowledgeStarts(f, () => toolbar.setAttribute('aria-pressed', 'true'));
    controller = startController(f); f.announce(true);
    assert.equal(controller.available(), true);
    assert.equal(await controller.command(controllerStart(f)), false);
    assert.equal(clicks, 0);
    assert.ok(f.commands.some(command => command.action === 'stop'));
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('native stop prefers the current toolbar over a stale portalled Hang up', async () => {
  const f = await fixture(); let staleClicks = 0, stops = 0;
  f.command({ action: 'start', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  await nativeInput(f); const peer = new f.window.RTCPeerConnection();
  const control = { isConnected: true, disabled: false,
    getAttribute: name => name === 'aria-label' ? 'Hang up' : null };
  f.controls.push({ ...control, closest: selector => selector.includes('Call controls') ? {} : null, click() { staleClicks++; } },
    { ...control, click() { stops++; } });
  f.command({ action: 'stop', callId: 'owned' });
  assert.equal(staleClicks, 0); assert.equal(stops, 1);
  assert.equal(peer.connectionState, 'closed');
});

test('native idle toolbar retires only the empty preparation blocked by an exiting call portal', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true });
  f.controls.push({ isConnected: true, disabled: false, closest: selector => selector.includes('Call controls') ? {} : null,
    getAttribute: name => name === 'aria-label' ? 'Hang up' : null },
  { isConnected: true, disabled: false,
    getAttribute: name => name === 'aria-label' ? 'Start call' : name === 'aria-pressed' ? 'false' : null });
  const peer = new f.window.RTCPeerConnection();
  const preparing = peer.createOffer(); f.tick(1000);
  await assert.rejects(preparing, { name: 'AbortError' });
  assert.equal(peer.connectionState, 'closed'); assert.equal(peer.offers, 0);
  assert.equal(f.fetches(), 0); assert.equal(f.microphoneRequests(), 0);
});

test('idle toolbar never retires personal or live media behind a retained call portal', async () => {
  for (const scenario of ['personal-start', 'physical-input', 'other-peer', 'remote-answer', 'sender-track', 'disabled-toolbar', 'pressed-toolbar', 'unselected']) {
    const f = await fixture({ physicalStream: true });
    f.command({ action: 'query', disableIdlePreparation: scenario !== 'unselected' });
    f.controls.push({ isConnected: true, disabled: false, closest: selector => selector.includes('Call controls') ? {} : null,
      getAttribute: name => name === 'aria-label' ? 'Hang up' : null },
    { isConnected: true, disabled: scenario === 'disabled-toolbar',
      getAttribute: name => name === 'aria-label' ? 'Start call' : name === 'aria-pressed' ? (scenario === 'pressed-toolbar' ? 'true' : 'false') : null });
    if (scenario === 'personal-start') f.click('Start call');
    const physical = scenario === 'physical-input' ? await f.sandbox.navigator.mediaDevices.getUserMedia({ audio: true }) : null;
    const other = scenario === 'other-peer' ? new f.window.RTCPeerConnection() : null;
    const peer = new f.window.RTCPeerConnection();
    if (scenario === 'remote-answer') peer.remoteDescription = { type: 'answer', sdp: offer };
    if (scenario === 'sender-track') peer.senders.push({ track: { readyState: 'live' } });
    const preparing = peer.createOffer(); f.tick(1000); await preparing;
    assert.equal(peer.connectionState, 'new', scenario);
    assert.equal(peer.offers, 1, scenario);
    if (other) assert.equal(other.connectionState, 'new');
    if (physical) assert.equal(physical.getAudioTracks()[0].readyState, 'live');
    assert.equal(f.fetches(), 0);
  }
});
test('asynchronous stop acknowledgement survives release exactly once without affecting a newer call', async () => {
  const f = controllerPage(); let controller;
  try {
    acknowledgeStarts(f); controller = startController(f); f.announce(true);
    assert.equal(await controller.command(controllerStart(f)), true);
    assert.equal(await controller.command({ ...controllerStart(f), action: 'stop' }), true);
    assert.equal(await controller.command({ ...controllerStart(f), callId: 'next' }), true);
    controllerEvent(f, { callId: 'owned', state: 'active' });
    const closed = { callId: 'owned', state: 'closed', stopDiagnostics: { reason: 'control-stop', at: Date.now(), heartbeatAgeMs: 0 } };
    controllerEvent(f, closed); controllerEvent(f, closed);
    const forwarded = f.observations.filter(value => value.event?.state === 'closed');
    assert.equal(forwarded.length, 1);
    assert.equal(forwarded[0].event.threadId, 'dot:lumen');
    assert.equal(forwarded[0].identity, dotNamespace);
    assert.equal(await controller.command({ ...controllerStart(f), action: 'heartbeat', callId: 'next' }), true);
    assert.equal(f.observations.some(value => value.event?.callId === 'owned' && value.event.state === 'active'), false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('late closure is diagnostic only and is rejected after expiry, navigation or selection change', async () => {
  for (const change of ['expired', 'navigated', 'selection']) {
    const f = controllerPage(); let controller, selected = dotNamespace;
    try {
      acknowledgeStarts(f);
      controller = f.w.AgenticWearVoiceController.create({ documentId: 'document', url: f.w.location.href,
        identity: () => selected, changed() {} });
      f.announce(true);
      assert.equal(await controller.command(controllerStart(f)), true);
      assert.equal(await controller.command({ ...controllerStart(f), action: 'stop' }), true);
      if (change === 'expired') { const now = Date.now(); f.w.Date.now = () => now + 120001; }
      if (change === 'navigated') f.w.history.replaceState(null, '', '/');
      if (change === 'selection') selected = 'different';
      const before = f.commands.length;
      controllerEvent(f, { callId: 'owned', state: 'closed' });
      assert.equal(f.observations.filter(value => value.event?.state === 'closed').length, 0, change);
      assert.equal(f.commands.length, before, 'late closure cannot send any command');
    } finally { controller?.stop(); f.dom.window.close(); }
  }
});

test('consecutive calls retain selection and distinguish a closing call from missing setup', async () => {
  const f = controllerPage(); let controller;
  const logs = []; f.w.console.info = value => logs.push(value);
  try {
    acknowledgeStarts(f); controller = startController(f); f.announce(true);
    assert.equal(await controller.command(controllerStart(f)), true);
    assert.equal(await controller.command({ ...controllerStart(f), action: 'stop' }), true);
    const closing = f.w.document.createElement('button'); closing.setAttribute('aria-label', 'Hang up');
    f.w.document.querySelector('main').append(closing);
    assert.equal(controller.available(), false);
    assert.equal(logs.at(-1), 'Agentic Wear voice readiness: previous-call-closing');
    closing.remove(); assert.equal(controller.available(), true);
    assert.equal(await controller.command({ ...controllerStart(f), callId: 'second' }), true);
    assert.equal(logs.at(-1), 'Agentic Wear voice readiness: ready');
    assert.equal(logs.some(value => value.includes(dotNamespace)), false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('capability probe waits through native Hang up teardown despite an early hook acknowledgment', async () => {
  const f = controllerPage(); let controller;
  try {
    const closing = f.w.document.createElement('button'); closing.setAttribute('aria-label', 'Hang up');
    f.w.document.querySelector('main').append(closing);
    controller = startController(f); f.announce(true);
    assert.equal(controller.available(), false);
    let settled = false;
    const pending = controller.refresh().then(value => { settled = true; return value; });
    f.announce(true);
    await Promise.resolve();
    assert.equal(settled, false, 'hook ACK must not turn a closing call into an unavailable result');
    closing.remove();
    assert.equal(await pending, true, 'readiness transition should settle before the 800 ms deadline');
    assert.equal(f.commands.some(command => command.action === 'start' || command.action === 'prepare'), false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('visible disabled toolbar remains busy even with an enabled profile dialog Start call', async () => {
  const f = controllerPage(); let controller;
  try {
    f.w.document.querySelector('[aria-label="Start call"]').disabled = true;
    const panel = f.w.document.createElement('div'); panel.setAttribute('role', 'dialog');
    panel.innerHTML = '<button aria-label="Start call"></button>';
    let clicks = 0; panel.firstChild.onclick = () => clicks++;
    f.w.document.body.append(panel);
    controller = startController(f); f.announce(true);
    assert.equal(controller.available(), false);
    assert.equal(await controller.command(controllerStart(f)), false);
    assert.equal(clicks, 0);
    assert.equal(f.commands.some(command => command.action === 'start'), false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('native startup chooses the persistent toolbar rather than the profile panel', async () => {
  const f = controllerPage(); let controller;
  try {
    const clicked = [];
    f.w.document.querySelector('[aria-label="Start call"]').onclick = () => clicked.push('toolbar');
    const panel = f.w.document.createElement('div'); panel.setAttribute('role', 'dialog');
    panel.innerHTML = '<button aria-label="Start call"></button>';
    panel.firstChild.onclick = () => clicked.push('profile'); f.w.document.body.append(panel);
    controller = startController(f); f.announce(true); acknowledgeStarts(f);
    assert.equal(await controller.command(controllerStart(f)), true);
    assert.deepEqual(clicked, ['toolbar']);
    assert.equal(f.observations.at(-1).event.progressStage, 'control-clicked');
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('native startup resolves a redrawn toolbar after reservation and never clicks the detached element', async () => {
  const f = controllerPage(); let controller, clicked = 0;
  try {
    const old = f.w.document.querySelector('[aria-label="Start call"]');
    old.onclick = () => assert.fail('detached start control was clicked');
    acknowledgeStarts(f, () => {
      const replacement = old.cloneNode(); replacement.onclick = () => clicked++;
      old.replaceWith(replacement);
    });
    controller = startController(f); f.announce(true);
    assert.equal(await controller.command(controllerStart(f)), true); assert.equal(clicked, 1);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('a missing or disabled control after reservation releases the owned startup without a native click', async () => {
  for (const change of ['remove', 'disable']) {
    const f = controllerPage(); let controller, clicks = 0;
    try {
      const button = f.w.document.querySelector('[aria-label="Start call"]'); button.onclick = () => clicks++;
      acknowledgeStarts(f, () => change === 'remove' ? button.remove() : button.disabled = true);
      controller = startController(f); f.announce(true);
      assert.equal(await controller.command(controllerStart(f)), false); assert.equal(clicks, 0);
      assert.equal(f.commands.at(-1).action, 'stop');
      assert.equal(f.observations.some(value => value.event.progressStage === 'control-clicked'), false);
    } finally { controller?.stop(); f.dom.window.close(); }
  }
});

test('hidden, inert, disabled and unrendered native controls do not advertise Watch voice readiness', async () => {
  // No usable profile fallback exists in this unavailable-control case.
  for (const state of ['hidden', 'inert', 'disabled', 'aria-disabled', 'data-fixture-unrendered', 'visibility']) {
    const f = controllerPage(); let controller;
    try {
      f.w.document.querySelector('[data-orbit-profile-trigger]').remove();
      const button = f.w.document.querySelector('[aria-label="Start call"]');
      if (state === 'visibility') button.style.visibility = 'hidden';
      else if (state === 'disabled') button.disabled = true;
      else button.setAttribute(state, state === 'aria-disabled' ? 'true' : '');
      controller = startController(f); f.announce(true);
      assert.equal(controller.available(), false, state);
      assert.equal(await controller.command(controllerStart(f)), false);
      assert.equal(f.commands.some(value => value.action === 'start'), false);
    } finally { controller?.stop(); f.dom.window.close(); }
  }
});

test('a closed Lumen profile reveals and verifies Start call before reserving native media', async () => {
  for (const opens of [true, false]) {
    const f = controllerPage(); let controller;
    try {
      const start = f.w.document.querySelector('[aria-label="Start call"]'); start.remove();
      const profile = f.w.document.querySelector('[data-orbit-profile-trigger]');
      let clicks = 0; start.onclick = () => clicks++;
      profile.onclick = () => { if (opens) f.w.document.querySelector('main').append(start); };
      acknowledgeStarts(f); controller = startController(f); f.announce(true);
      assert.equal(controller.available(), true);
      assert.equal(await controller.command(controllerStart(f)), opens);
      assert.equal(clicks, opens ? 1 : 0);
      assert.equal(f.commands.some(value => value.action === 'start'), opens);
    } finally { controller?.stop(); f.dom.window.close(); }
  }
});

test('cancellation while revealing the profile cannot reserve a later native call', async () => {
  const f = controllerPage(); let controller;
  try {
    const start = f.w.document.querySelector('[aria-label="Start call"]'); start.remove();
    controller = startController(f); f.announce(true);
    const pending = controller.command(controllerStart(f));
    controller.cancel(); f.w.document.querySelector('main').append(start);
    assert.equal(await pending, false);
    assert.equal(f.commands.some(value => value.action === 'start'), false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('retired hidden Hang up controls cannot block the next Watch call', async () => {
  for (const state of ['hidden', 'inert', 'aria-hidden', 'aria-disabled', 'data-fixture-unrendered', 'visibility', 'display']) {
    const f = controllerPage(); let controller;
    try {
      const retired = f.w.document.createElement('button'); retired.setAttribute('aria-label', 'Hang up');
      if (state === 'visibility') retired.style.visibility = 'hidden';
      else if (state === 'display') retired.style.display = 'none';
      else retired.setAttribute(state, ['aria-hidden', 'aria-disabled'].includes(state) ? 'true' : '');
      f.w.document.querySelector('main').append(retired);
      acknowledgeStarts(f); controller = startController(f); f.announce(true);
      assert.equal(controller.available(), true, state);
      assert.equal(await controller.command(controllerStart(f)), true, state);
    } finally { controller?.stop(); f.dom.window.close(); }
  }
});

test('a rendered personal Hang up control still prevents Watch takeover', async () => {
  const f = controllerPage(); let controller;
  try {
    const hangup = f.w.document.createElement('button'); hangup.setAttribute('aria-label', 'Hang up');
    f.w.document.querySelector('main').append(hangup);
    controller = startController(f); f.announce(true);
    assert.equal(controller.available(), false);
    assert.equal(await controller.command(controllerStart(f)), false);
    assert.equal(f.commands.some(value => value.action === 'start'), false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('a faded native panel cannot report an ended call as still closing', async () => {
  const f = controllerPage(); let controller;
  try {
    const panel = f.w.document.createElement('div'); panel.style.opacity = '0';
    const retired = f.w.document.createElement('button'); retired.setAttribute('aria-label', 'Hang up');
    panel.append(retired); f.w.document.querySelector('main').append(panel);
    controller = startController(f); f.announce(true);
    assert.equal(controller.readiness(), 'ready');
    panel.style.opacity = '1';
    assert.equal(controller.readiness(), 'previous-call-closing', 'a visible personal call remains protected');
    panel.style.opacity = '0';
    f.announce(true, 'browser-peer-present');
    // Even if native controls are hidden, an unrelated live peer still prevents a Watch call.
    controllerEvent(f, { state: 'available', available: true, blockedReason: 'browser-peer-present' });
    assert.equal(controller.available(), false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('native-host loss before the first ready signal cancels a call without disposing the receiver', async () => {
  const f = controllerPage();
  try {
    f.w.eval(contentSource); await new Promise(resolve => setImmediate(resolve));
    assert.equal(f.observations.at(-1).nativeVoice, false);
    f.signal({ kind: 'native-voice-lost' });
    f.announce(true); await new Promise(resolve => setImmediate(resolve));
    assert.equal(f.observations.at(-1).nativeVoice, true); assert.equal(f.clears(), 0);
    assert.equal(f.w.__agenticWearCloudReceiver.alive, true);
    f.w.__agenticWearCloudReceiver.stop(); assert.equal(f.clears(), 2);
  } finally { f.dom.window.close(); }
});

test('invalidating the extension retires both timers once and does not trigger a shutdown microtask loop', async () => {
  const f = controllerPage();
  try {
    f.w.eval(contentSource); f.announce(true); await new Promise(resolve => setImmediate(resolve));
    f.w.chrome.runtime.id = undefined;
    f.w.document.body.append(f.w.document.createElement('p'));
    await new Promise(resolve => setImmediate(resolve));
    const count = f.observations.length;
    assert.equal(f.w.__agenticWearCloudReceiver.alive, false); assert.equal(f.clears(), 2);
    f.w.__agenticWearCloudReceiver.stop(); f.announce(true);
    f.w.document.body.append(f.w.document.createElement('p'));
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(f.clears(), 2); assert.equal(f.observations.length, count);
  } finally { f.dom.window.close(); }
});

test('a cancelled startup cannot release the next Watch call when its promise settles', async () => {
  const f = controllerPage(); let clicks = 0;
  try {
    f.w.document.querySelector('[aria-label="Start call"]').onclick = () => { clicks++; };
    const controller = f.w.AgenticWearVoiceController.create({ documentId: 'document', url: f.w.location.href,
      identity: () => dotNamespace, changed() {} });
    f.announce(true);
    const start = callId => controller.command({ documentId: 'document', url: f.w.location.href,
      action: 'start', callId, threadId: 'dot:lumen', sdp: offer, expiresAt: Date.now() + 10000 });
    const old = start('old'); controller.cancel();
    f.w.postMessage = value => {
      f.commands.push(value.command);
      if (value.command.action === 'start') queueMicrotask(() => f.w.dispatchEvent(new f.w.MessageEvent('message', {
        source: f.w, origin: f.w.location.origin,
        data: { type: 'aw.native.voice.event', event: { state: 'accepted', callId: value.command.callId } },
      })));
    };
    const next = start('next');
    assert.equal(await old, false); assert.equal(await next, true); assert.equal(clicks, 1);
    assert.equal(await controller.command({ documentId: 'document', url: f.w.location.href,
      action: 'heartbeat', callId: 'next', expiresAt: Date.now() + 1000 }), true);
    assert.equal(await controller.command({ documentId: 'document', url: f.w.location.href,
      action: 'stop', callId: 'old', expiresAt: Date.now() + 1000 }), false);
    controller.stop(); assert.equal(f.commands.at(-1).callId, 'next');
  } finally { f.dom.window.close(); }
});

const cloudUrl = 'https://chatgpt.com/local/00000000-0000-4000-8000-000000000001';
test('cloud RPC answer delegates Watch media and waits for real input release without a Dot HTTP attach', async () => {
  const f = await fixture({ targetUrl: cloudUrl });
  f.command({ action: 'start', callId: 'cloud', sdp: offer, expiresAt: Date.now() + 45000 });
  const input = await nativeInput(f), peer = new f.window.RTCPeerConnection();
  peer.createDataChannel('oai-events'); await peer.setLocalDescription(await peer.createOffer());
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'cloud', transport: { seq: 1, peerState: 'connected', iceState: 'connected', channelState: 'open' } });
  await applied;
  assert.equal(f.events.some(e => e.state === 'active'), false);
  input.port.postMessage({ type: 'release' });
  assert.equal(f.events.filter(e => e.state === 'active').length, 1);
  assert.equal(f.microphoneRequests(), 0); assert.equal(f.fetches(), 0);
  const end = { isConnected: true, disabled: false, getAttribute: () => 'End voice chat', click() { end.clicked = true; } };
  f.controls.push(end); f.command({ action: 'stop', callId: 'cloud' });
  assert.equal(end.clicked, true); assert.equal(peer.connectionState, 'closed');
});
test('a cloud call cancelled during SDP negotiation never becomes ready or opens the desktop microphone', async () => {
  const f = await fixture({ targetUrl: cloudUrl });
  f.command({ action: 'start', callId: 'cloud', sdp: offer, expiresAt: Date.now() + 45000 });
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  const pending = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'stop', callId: 'cloud' });
  await assert.rejects(pending, { name: 'AbortError' });
  f.command({ action: 'transport', callId: 'cloud', transport: { seq: 1, peerState: 'connected', iceState: 'connected', channelState: 'open' } });
  assert.equal(f.events.some(e => e.state === 'active'), false); assert.equal(f.microphoneRequests(), 0);
});

test('a cloud Talk command clicks only its native voice control and refuses an existing personal call', async () => {
 const f=controllerPage(cloudUrl);let clicks=0;
 try{
  const button=f.w.document.querySelector('[aria-label="Start call"]');button.setAttribute('aria-label','Start voice chat');button.onclick=()=>clicks++;
  const controller=f.w.AgenticWearVoiceController.create({documentId:'document',url:cloudUrl,identity:()=>f.w.location.href===cloudUrl?cloudUrl:null,changed(){}});
  f.announce(true);assert.equal(controller.available(),true);acknowledgeStarts(f);
  assert.equal(await controller.command({action:'start',documentId:'document',url:cloudUrl,callId:'cloud',threadId:'selected',sdp:offer,expiresAt:Date.now()+45000}),true);
  assert.equal(clicks,1);controller.cancel();
  const end=f.w.document.createElement('button');end.setAttribute('aria-label','End voice chat');f.w.document.body.append(end);
  assert.equal(controller.available(),false);assert.equal(await controller.command({action:'start',documentId:'document',url:cloudUrl,callId:'other',expiresAt:Date.now()+45000}),false);
  assert.equal(clicks,1);controller.stop();
 }finally{f.dom.window.close();}
});

test('cancelling a cloud startup clicks its native Cancel control and never a call on a different chat',async()=>{
 for(const navigate of [false,true]){
  const f=await fixture({targetUrl:cloudUrl});
  f.command({action:'start',callId:'cloud',url:cloudUrl,sdp:offer,expiresAt:Date.now()+45000});
  f.command({action:'control',callId:'cloud'});
  const cancel={isConnected:true,disabled:false,getAttribute:()=> 'Cancel voice chat',click(){cancel.clicked=true;}};f.controls.push(cancel);
  if(navigate)f.sandbox.location.href=cloudUrl.replace(/1$/,'2');
  f.command({action:'stop',callId:'cloud'});assert.equal(cancel.clicked===true,!navigate);
 }
});
test('the installed hook supports a later cloud navigation while refusing an offer for a different URL',async()=>{
 const f=await fixture();f.sandbox.location.href=cloudUrl;
 f.command({action:'start',callId:'wrong',url:cloudUrl.replace(/1$/,'2'),sdp:offer,expiresAt:Date.now()+45000});assert.equal(f.events.at(-1).state,'failed');
 f.command({action:'start',callId:'cloud',url:cloudUrl,sdp:offer,expiresAt:Date.now()+45000});assert.equal(f.events.at(-1).state,'accepted');
 const input=await nativeInput(f),peer=new f.window.RTCPeerConnection();peer.createDataChannel('oai-events');await peer.setLocalDescription(await peer.createOffer());
 const applied=peer.setRemoteDescription({type:'answer',sdp:offer});
 f.command({action:'transport',callId:'cloud',transport:{seq:1,peerState:'connected',iceState:'connected',channelState:'open'}});await applied;input.port.postMessage({type:'release'});
 assert.equal(f.events.filter(e=>e.state==='active').length,1);f.command({action:'stop',callId:'cloud'});
});

test('advance preparation allocates natively but holds attachment and readiness until explicit activation', async () => {
  const f = await fixture();
  f.command({ action: 'prepare', callId: 'owned', sdp: offer, expiresAt: Date.now() + 45000 });
  const input = await nativeInput(f);
  assert.equal(f.microphoneRequests(), 0);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'owned', transport: { seq: 1, peerState: 'connected', iceState: 'connected', channelState: 'open' } });
  await applied;
  input.port.postMessage({ type: 'release' });
  let settled = false;
  const pending = f.window.fetch('/backend-api/tbo/PRIVATE_OWNER/voice/calls/PRIVATE_CALL/attach', { method: 'POST' }).then(value => { settled = true; return value; });
  await Promise.resolve(); await Promise.resolve();
  assert.equal(f.fetches(), 0); assert.equal(settled, false);
  assert.equal(f.events.some(event => event.state === 'active'), false);
  f.command({ action: 'activate', callId: 'foreign' });
  await Promise.resolve(); assert.equal(f.fetches(), 0);
  f.command({ action: 'activate', callId: 'owned' });
  assert.equal(await pending, f.response);
  assert.equal(f.fetches(), 1);
  assert.equal(f.events.filter(event => event.state === 'active').length, 1);
});

test('cancelling preparation releases the native wait without ever dispatching attach or affecting a new call', async () => {
  const f = await fixture();
  f.command({ action: 'prepare', callId: 'old', sdp: offer, expiresAt: Date.now() + 45000 });
  const pending = f.window.fetch('/backend-api/tbo/PRIVATE_OWNER/voice/calls/PRIVATE_CALL/attach', { method: 'POST' });
  await Promise.resolve(); await Promise.resolve();
  f.command({ action: 'stop', callId: 'old' });
  await assert.rejects(pending, { name: 'AbortError' }); assert.equal(f.fetches(), 0);
  f.command({ action: 'start', callId: 'new', sdp: offer, expiresAt: Date.now() + 45000 });
  f.command({ action: 'activate', callId: 'old' });
  assert.equal(f.events.filter(event => event.callId === 'new' && event.state === 'closed').length, 0);
  assert.ok(f.tracks.slice(0, 1).every(track => track.stopped));
});

test('background call readiness recovers on native control changes without timers or focus', async () => {
  const f = controllerPage();
  try {
    f.w.setInterval = () => 1;
    f.w.eval(contentSource);
    f.announce(true);
    await new Promise(resolve => f.w.setTimeout(resolve, 0));
    const latest = () => f.observations.filter(value => value.kind === 'observation').at(-1);
    const button = f.w.document.querySelector('[aria-label="Start call"]');
    assert.equal(latest().nativeVoice, true);
    button.setAttribute('aria-label', 'Hang up');
    await new Promise(resolve => f.w.setTimeout(resolve, 0));
    assert.equal(latest().nativeVoice, false, 'a real personal/closing call must still block Watch startup');
    button.setAttribute('aria-label', 'Start call');
    await new Promise(resolve => f.w.setTimeout(resolve, 0));
    assert.equal(latest().nativeVoice, true, 'return to idle is published without any timer or visibility event');
    f.w.__agenticWearCloudReceiver.stop();
  } finally { f.dom.window.close(); }
});


test('hidden stale call controls leave the visible profile fallback available', async () => {
  for (const state of ['hidden', 'inert', 'aria-hidden', 'visibility', 'display']) {
    const f = controllerPage(); let controller, clicks = 0;
    try {
      const stale = f.w.document.querySelector('[aria-label="Start call"]');
      if (state === 'visibility') stale.style.visibility = 'hidden';
      else if (state === 'display') stale.style.display = 'none';
      else stale.setAttribute(state, state === 'aria-hidden' ? 'true' : '');
      stale.onclick = () => assert.fail('hidden stale control was clicked');
      const profile = f.w.document.querySelector('[data-orbit-profile-trigger]');
      profile.onclick = () => {
        const real = f.w.document.createElement('button'); real.setAttribute('aria-label', 'Start call');
        real.onclick = () => clicks++; f.w.document.querySelector('main').append(real);
      };
      controller = startController(f); f.announce(true); acknowledgeStarts(f);
      assert.equal(controller.available(), true, state);
      assert.equal(await controller.command(controllerStart(f)), true, state);
      assert.equal(clicks, 1);
    } finally { controller?.stop(); f.dom.window.close(); }
  }
});

test('explicit readiness refresh recovers a lost hook announcement without a background timer or native click', async () => {
  const f = controllerPage(); let controller;
  try {
    controller = startController(f);
    assert.equal(controller.available(), false);
    const pending = controller.refresh();
    assert.equal(f.commands.at(-1).action, 'query');
    f.announce(true);
    assert.equal(await pending, true);
    assert.equal(f.commands.some(c => c.action === 'start' || c.action === 'prepare'), false);
    const retired = controller.refresh(); controller.stop();
    assert.equal(await retired, false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('readiness reports an unrelated native peer until the hook confirms it closed', async () => {
  const f = controllerPage(); let controller;
  try {
    controller = startController(f); f.announce(true);
    assert.equal(controller.readiness(), 'ready');
    controllerEvent(f, { state: 'available', available: true, blockedReason: 'browser-peer-present' });
    assert.equal(controller.available(), false);
    assert.equal(controller.readiness(), 'browser-peer-present');
    controllerEvent(f, { state: 'available', available: true, blockedReason: null });
    assert.equal(controller.available(), true);
    assert.equal(f.commands.some(c => c.action === 'start' || c.action === 'prepare'), false);
  } finally { controller?.stop(); f.dom.window.close(); }
});

test('slow native Hang up rendering cannot let its own empty cleanup peer allocate or block a retry', async () => {
  const f = await fixture(); f.command({ action: 'query', disableIdlePreparation: true });
  f.command({ action: 'start', callId: 'old', sdp: offer, expiresAt: Date.now() + 45000 });
  await nativeInput(f); const oldPeer = new f.window.RTCPeerConnection();
  f.command({ action: 'control', callId: 'old' });
  let cached, preparation;
  f.controls.push({ isConnected: true, disabled: false,
    getAttribute: name => name === 'aria-label' ? 'Hang up' : null,
    click() { cached = new f.window.RTCPeerConnection(); preparation = assert.rejects(cached.createOffer(), { name: 'AbortError' }); } });
  f.command({ action: 'stop', callId: 'old' });
  f.tick(4000); await preparation; // The old Hang up is deliberately still rendered.
  assert.equal(cached.offers, 0); assert.equal(cached.connectionState, 'closed');
  assert.equal(oldPeer.connectionState, 'closed'); assert.equal(f.fetches(), 0);
  f.controls.length = 0;
  f.command({ action: 'start', callId: 'next', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).state, 'accepted');
  f.command({ action: 'stop', callId: 'next' });
  assert.equal(f.microphoneRequests(), 0);
});

test('direct Dot route preserves explicit startup and owned cleanup across three calls', async () => {
  const f = await fixture({targetUrl:'https://chatgpt.com/dots/00000000-0000-4000-8000-000000000001~'+'2'.repeat(32)}); f.command({ action: 'query', disableIdlePreparation: true });
  for (let attempt = 0; attempt < 3; attempt++) {
    const callId = `owned-${attempt}`;
    f.command({ action: 'start', callId, sdp: offer, expiresAt: Date.now() + 45000 });
    assert.equal(f.events.at(-1).state, 'accepted');
    await nativeInput(f);
    const peer = new f.window.RTCPeerConnection();
    f.command({ action: 'control', callId });
    let cached, preparation;
    f.controls.push({ isConnected: true, disabled: false,
      getAttribute: name => name === 'aria-label' ? 'Hang up' : null,
      click() {
        cached = new f.window.RTCPeerConnection();
        preparation = assert.rejects(cached.createOffer(), { name: 'AbortError' });
        f.controls.length = 0;
      } });
    assert.doesNotThrow(() => f.command({ action: 'stop', callId }));
    f.tick(1000); await preparation;
    assert.equal(peer.connectionState, 'closed');
    assert.equal(cached.connectionState, 'closed'); assert.equal(cached.offers, 0);
    assert.equal(f.events.some(e => e.callId === callId && e.state === 'failed'), false);
    assert.equal(f.events.at(-1).blockedReason, null);
    assert.equal(f.microphoneRequests(), 0); assert.equal(f.fetches(), 0);
  }
  assert.equal(f.events.filter(e => e.state === 'closed').length, 3);
});

// ---- 0.3.67: agent hang-up and hidden room refresh ----
const answer = 'v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=answer';
test('an orderly channel close over connected media ends the native call without a failure', async () => {
  const hook = await fixture();
  hook.command({ action: 'start', callId: 'call-1', sdp: offer, expiresAt: Date.now() + 30000 });
  hook.command({ action: 'control', callId: 'call-1' });
  const peer = new hook.window.RTCPeerConnection();
  const channel = peer.createDataChannel('oai-events');
  const received = [], order = [];
  channel.onmessage = event => { received.push(JSON.parse(event.data)); order.push('message'); };
  channel.onclose = () => order.push('close');
  await peer.setLocalDescription({ type: 'offer', sdp: offer });
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: answer });
  const transport = (seq, peerState, iceState, channelState) => hook.command({ action: 'transport', callId: 'call-1',
    transport: { seq, peerState, iceState, channelState } });
  transport(1, 'connected', 'connected', 'open');
  await applied;
  transport(2, 'connected', 'completed', 'closing');
  assert.deepEqual(received, []);
  transport(3, 'connected', 'completed', 'closed');
  assert.deepEqual(received, [{ type: 'session.closed', reason: 'client_request' }]);
  assert.deepEqual(order, ['message', 'close']);
  assert.equal(hook.events.find(event => event.state === 'closed').stopDiagnostics.reason, 'remote-peer-closed');
});
test('a lost transport still reaches the native client as a failure, not a hang-up', async () => {
  const hook = await fixture();
  hook.command({ action: 'start', callId: 'call-1', sdp: offer, expiresAt: Date.now() + 30000 });
  hook.command({ action: 'control', callId: 'call-1' });
  const peer = new hook.window.RTCPeerConnection();
  const channel = peer.createDataChannel('oai-events');
  const received = [];
  channel.onmessage = event => received.push(event.data);
  await peer.setLocalDescription({ type: 'offer', sdp: offer });
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: answer });
  const transport = (seq, peerState, iceState, channelState) => hook.command({ action: 'transport', callId: 'call-1',
    transport: { seq, peerState, iceState, channelState } });
  transport(1, 'connected', 'connected', 'open');
  await applied;
  transport(2, 'failed', 'failed', 'closed');
  assert.deepEqual(received, []);
});
async function hiddenRoom({ visibility = 'hidden', targetUrl } = {}) {
  const hook = await fixture(targetUrl ? { targetUrl } : {});
  // The shared fixture has no real Document getters; install them, then replay the hook on this page.
  const sandbox = { ...hook.sandbox };
  const proto = new EventTarget();
  Object.defineProperty(proto, 'hidden', { get: () => visibility !== 'visible' });
  Object.defineProperty(proto, 'visibilityState', { get: () => visibility });
  const document = Object.create(proto);
  document.body = null; document.querySelectorAll = () => [];
  const seen = [];
  document.dispatchEvent = () => { seen.push([document.hidden, document.visibilityState]); return true; };
  const handlers = new Map(), timers = [];
  const window = { ...hook.window, __agenticWearNativeVoiceInstalled: false, addEventListener(name, handler) { handlers.set(name, handler); }, postMessage() {},
    setTimeout(callback, delay) { const timer = { callback, delay }; timers.push(timer); return timer; }, clearTimeout() {} };
  Object.assign(sandbox, { document, window, setTimeout: window.setTimeout, clearTimeout: window.clearTimeout });
  vm.runInNewContext(await readFile(new URL('../../browser-receiver/extension/remote-peer.js', import.meta.url), 'utf8'), sandbox);
  vm.runInNewContext(await readFile(new URL('../../browser-receiver/extension/voice-hook.js', import.meta.url), 'utf8'), sandbox);
  const command = value => handlers.get('message')({ source: window, origin: 'https://chatgpt.com', data: { type: 'aw.native.voice.command', command: value } });
  return { command, document, seen, timers, window };
}
test('a hidden Dot page replays its native refresh, then returns to its real visibility', async () => {
  const page = await hiddenRoom();
  assert.equal(page.document.hidden, true);
  page.command({ action: 'refresh-hidden' });
  assert.deepEqual(page.seen, [[false, 'visible']]);
  assert.equal(page.timers.at(-1).delay, 1500);
  page.timers.at(-1).callback();
  assert.deepEqual(page.seen.at(-1), [true, 'hidden']);
  assert.equal(page.document.visibilityState, 'hidden');
});
test('a visible page is not disturbed and no refresh runs beside a live peer', async () => {
  const visible = await hiddenRoom({ visibility: 'visible' });
  visible.command({ action: 'refresh-hidden' });
  assert.deepEqual(visible.seen, []);
  const busy = await hiddenRoom();
  const peer = new busy.window.RTCPeerConnection();
  peer.state = 'connected';
  busy.command({ action: 'refresh-hidden' });
  assert.deepEqual(busy.seen, []);
});
test('hidden refresh is limited to Dot pages', async () => {
  const local = await hiddenRoom({ targetUrl: 'https://chatgpt.com/local/01a15d95-6cc0-76d3-bdac-2c9475c0e026' });
  local.command({ action: 'refresh-hidden' });
  assert.deepEqual(local.seen, []);
  assert.equal(local.document.hidden, true);
});

test('stopping physical microphone tracks releases the observer reference without an ended event',async()=>{
 const sets=[],f=await fixture({physicalStream:true,captureSets:sets});
 for(let i=0;i<200;i++){
  const stream=await f.sandbox.navigator.mediaDevices.getUserMedia({audio:true});
  assert.ok(sets.some(set=>set.has(stream)), 'live personal capture must remain guarded');
  const track=stream.getAudioTracks()[0];track.stop();
  assert.equal(track.readyState,'ended');
  assert.ok(!sets.some(set=>set.has(stream)), 'normal stop must release the stream');
 }
 assert.equal(f.microphoneRequests(),200);
});
test('observing page-owned peers does not root them in a strong collection',async()=>{
 const sets=[],f=await fixture({captureSets:sets});
 for(let i=0;i<200;i++){
  const peer=new f.window.RTCPeerConnection();
  assert.ok(!sets.some(set=>set.has(peer)));
  f.command({action:'query'});
  assert.equal(f.events.at(-1).blockedReason,'browser-peer-present');
  peer.close();f.command({action:'query'});
  assert.equal(f.events.at(-1).blockedReason,null);
 }
});

test('personal capture stays guarded until every track ends, including device-ended events',async()=>{
 const sets=[],f=await fixture({physicalStream:true,physicalTracks:2,captureSets:sets});
 const stream=await f.sandbox.navigator.mediaDevices.getUserMedia({audio:true});
 const [first,second]=stream.getAudioTracks();
 first.stop();assert.ok(sets.some(set=>set.has(stream)));
 assert.equal(second.readyState,'live');
 second.stopped=true;second.dispatchEvent(new Event('ended'));
 assert.ok(!sets.some(set=>set.has(stream)));
});
test('abandoned after cleanup triggers fast-fail at 1000ms when idle toolbar returns and permits immediate retry', async () => {
  const f = await fixture({ physicalStream: true });
  f.command({ action: 'query', disableIdlePreparation: true });
  const idleStart = { isConnected: true, disabled: false, fixtureStyle: {}, getAttribute: name => name === 'aria-label' ? 'Start call' : name === 'aria-pressed' ? 'false' : null };
  f.controls.push(idleStart);
  f.command({ action: 'start', callId: 'abandoned-1', sdp: offer, expiresAt: Date.now() + 45000 });
  f.command({ action: 'control', callId: 'abandoned-1' });
  await nativeInput(f);
  await f.window.fetch(createUrl + '/PRIVATE_OLD_CALL/stop', { method: 'POST' });
  f.tick(999);
  assert.equal(f.events.some(e => e.state === 'failed'), false);
  f.tick(1);
  const diag = f.events.find(e => e.state === 'startup-diagnostic')?.diagnostic;
  assert.equal(diag?.code, 'abandoned-after-cleanup-idle');
  assert.equal(diag?.hadCapture, true);
  assert.equal(diag?.hadCleanup, true);
  assert.equal(diag?.cleanupStatus, 200);
  assert.equal(diag?.idleToolbar, true);
  assert.equal(JSON.stringify(diag).includes('PRIVATE_'), false);
  assert.equal(f.events.some(e => e.callId === 'abandoned-1' && e.state === 'failed'), true);
  assert.equal(f.events.find(e => e.callId === 'abandoned-1' && e.state === 'closed')?.stopDiagnostics?.reason, 'startup-timeout');
  assert.ok(f.tracks.every(t => t.stopped));
  f.command({ action: 'start', callId: 'retry-2', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).callId, 'retry-2');
  assert.equal(f.events.at(-1).state, 'accepted');
  const peer = new f.window.RTCPeerConnection();
  assert.notEqual(peer.connectionState, 'closed');
  f.command({ action: 'stop', callId: 'retry-2' });
});
test('abandoned after cleanup with stuck Hang up fails fast at 2500ms, clicks Hang up, and resets for retry', async () => {
  const f = await fixture();
  let hangupClicks = 0;
  f.controls.push({ isConnected: true, disabled: false, fixtureStyle: {}, getAttribute: name => name === 'aria-label' ? 'Hang up' : null, click() { hangupClicks++; } });
  f.command({ action: 'start', callId: 'stuck-1', sdp: offer, expiresAt: Date.now() + 45000 });
  f.command({ action: 'control', callId: 'stuck-1' });
  await nativeInput(f);
  await f.window.fetch(createUrl + '/PRIVATE_OLD_CALL/stop', { method: 'POST' });
  f.tick(1000);
  assert.equal(f.events.some(e => e.state === 'failed'), false);
  f.tick(1500);
  const diag = f.events.find(e => e.state === 'startup-diagnostic')?.diagnostic;
  assert.equal(diag?.code, 'abandoned-after-cleanup');
  assert.equal(diag?.idleToolbar, false);
  assert.equal(f.events.some(e => e.callId === 'stuck-1' && e.state === 'failed'), true);
  assert.equal(hangupClicks, 1);
  f.command({ action: 'start', callId: 'stuck-retry', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).callId, 'stuck-retry');
  assert.equal(f.events.at(-1).state, 'accepted');
  f.command({ action: 'stop', callId: 'stuck-retry' });
});
test('creating a peer after cleanup cancels abandoned timers and stays alive past 5000ms', async () => {
  const f = await fixture();
  f.controls.push({ isConnected: true, disabled: false, fixtureStyle: {}, getAttribute: name => name === 'aria-label' ? 'Start call' : name === 'aria-pressed' ? 'false' : null });
  f.command({ action: 'start', callId: 'ok-after-cleanup', sdp: offer, expiresAt: Date.now() + 45000 });
  f.command({ action: 'control', callId: 'ok-after-cleanup' });
  await nativeInput(f);
  await f.window.fetch(createUrl + '/PRIVATE_OLD_CALL/stop', { method: 'POST' });
  f.tick(500);
  const peer = new f.window.RTCPeerConnection();
  f.tick(4500);
  assert.equal(f.events.some(e => e.state === 'failed' || e.state === 'startup-diagnostic'), false);
  assert.notEqual(peer.connectionState, 'closed');
  f.command({ action: 'stop', callId: 'ok-after-cleanup' });
});
test('abandoned start without /stop fails fast at 2500ms only when idle Start call toolbar is enabled', async () => {
  const disabledStart = { isConnected: true, disabled: true, fixtureStyle: {}, getAttribute: name => name === 'aria-label' ? 'Start call' : name === 'aria-pressed' ? 'false' : null };
  const fBusy = await fixture();
  fBusy.controls.push(disabledStart);
  fBusy.command({ action: 'start', callId: 'busy-1', sdp: offer, expiresAt: Date.now() + 45000 });
  fBusy.command({ action: 'control', callId: 'busy-1' });
  fBusy.tick(5000);
  assert.equal(fBusy.events.some(e => e.state === 'failed' || e.state === 'startup-diagnostic'), false);
  fBusy.command({ action: 'stop', callId: 'busy-1' });

  const fIdle = await fixture();
  fIdle.controls.push({ isConnected: true, disabled: false, fixtureStyle: {}, getAttribute: name => name === 'aria-label' ? 'Start call' : name === 'aria-pressed' ? 'false' : null });
  fIdle.command({ action: 'start', callId: 'idle-1', sdp: offer, expiresAt: Date.now() + 45000 });
  fIdle.command({ action: 'control', callId: 'idle-1' });
  fIdle.tick(2499);
  assert.equal(fIdle.events.some(e => e.state === 'failed'), false);
  fIdle.tick(1);
  assert.equal(fIdle.events.find(e => e.state === 'startup-diagnostic')?.diagnostic?.code, 'abandoned-idle-toolbar');
  assert.equal(fIdle.events.some(e => e.callId === 'idle-1' && e.state === 'failed'), true);
});
test('voice-controller persists bounded startup-diagnostic locally without forwarding to native-host', async () => {
  const f = controllerPage();
  const store = { voiceStartupDiagnostics: Array.from({ length: 10 }, (_, i) => ({ code: 'prev-' + i })) };
  let controller;
  try {
    f.w.chrome.storage.local.get = async key => ({ [key]: store[key] });
    f.w.chrome.storage.local.set = async obj => { Object.assign(store, obj); };
    controller = f.w.AgenticWearVoiceController.create({ documentId: 'document', url: f.w.location.href, identity: () => 'dot', changed() {} });
    const sentBefore = f.observations.length;
    f.w.dispatchEvent(new f.w.MessageEvent('message', {
      source: f.w,
      origin: f.w.location.origin,
      data: { type: 'aw.native.voice.event', event: { state: 'startup-diagnostic', diagnostic: { code: 'abandoned-after-cleanup-idle', elapsedMs: 1126 } } },
    }));
    await new Promise(resolve => f.w.setTimeout(resolve, 10));
    assert.equal(f.observations.length, sentBefore, 'startup-diagnostic must never be forwarded via runtime.sendMessage');
    assert.equal(store.voiceStartupDiagnostics.length, 10);
    assert.equal(store.voiceStartupDiagnostics[0].code, 'prev-1');
    assert.equal(store.voiceStartupDiagnostics.at(-1).code, 'abandoned-after-cleanup-idle');
  } finally { controller?.stop(); f.dom.window.close(); }
});
test('post-create 201 without remote answer fails fast at 3500ms and allows immediate retry', async () => {
  const f = await fixture({ physicalStream: true });
  f.command({ action: 'start', callId: 'no-answer-1', sdp: offer, expiresAt: Date.now() + 45000 });
  f.command({ action: 'control', callId: 'no-answer-1' });
  await nativeInput(f);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  const createResp = { ok: true, status: 201 }; f.responses.push(createResp);
  await f.window.fetch(createUrl, { method: 'POST', body: JSON.stringify({ sdp: offer, instant_connect: true }) });
  f.tick(3499);
  assert.equal(f.events.some(e => e.state === 'failed'), false);
  f.tick(1);
  const diag = f.events.find(e => e.state === 'startup-diagnostic')?.diagnostic;
  assert.equal(diag?.code, 'abandoned-after-create-no-answer');
  assert.equal(diag?.allocationMode, 'instant');
  assert.equal(f.events.some(e => e.callId === 'no-answer-1' && e.state === 'failed'), true);
  assert.equal(peer.connectionState, 'closed');
  assert.ok(f.tracks.every(t => t.stopped));
  f.command({ action: 'start', callId: 'retry-after-no-answer', sdp: offer, expiresAt: Date.now() + 45000 });
  assert.equal(f.events.at(-1).callId, 'retry-after-no-answer');
  assert.equal(f.events.at(-1).state, 'accepted');
  f.command({ action: 'stop', callId: 'retry-after-no-answer' });
});
test('applying remote answer after post-create 201 cancels the no-answer timer past 5000ms', async () => {
  const f = await fixture();
  f.command({ action: 'start', callId: 'answered-1', sdp: offer, expiresAt: Date.now() + 45000 });
  await nativeInput(f);
  const peer = new f.window.RTCPeerConnection(); peer.createDataChannel('oai-events');
  await peer.setLocalDescription(await peer.createOffer());
  f.responses.push({ ok: true, status: 201 });
  await f.window.fetch(createUrl, { method: 'POST', body: JSON.stringify({ sdp: offer }) });
  const applied = peer.setRemoteDescription({ type: 'answer', sdp: offer });
  f.command({ action: 'transport', callId: 'answered-1', transport: { seq: 1, peerState: 'connected', iceState: 'connected', channelState: 'open' } });
  await applied;
  f.tick(5000);
  assert.equal(f.events.some(e => e.state === 'failed' || e.state === 'startup-diagnostic'), false);
  assert.equal(peer.connectionState, 'connected');
  f.command({ action: 'stop', callId: 'answered-1' });
});
test('voice-hook announces its version and voice-controller exposes hookVersion, hookAcked, busy and probeHook', async () => {
  const manifestVersion = JSON.parse(await readFile(new URL('../../browser-receiver/extension/manifest.json', import.meta.url), 'utf8')).version;
  const f = await fixture();
  assert.equal(f.events.find(e => e.state === 'available')?.hookVersion, manifestVersion);
  const page = controllerPage();
  let controller;
  try {
    controller = page.w.AgenticWearVoiceController.create({ documentId: 'document', url: page.w.location.href, identity: () => 'dot', changed() {} });
    assert.equal(controller.hookAcked(), false);
    assert.equal(controller.busy(), false);
    const probe = controller.probeHook();
    page.w.dispatchEvent(new page.w.MessageEvent('message', {
      source: page.w, origin: page.w.location.origin,
      data: { type: 'aw.native.voice.event', event: { state: 'available', available: true } },
    }));
    assert.equal(await probe, true);
    assert.equal(controller.hookAcked(), true);
    assert.equal(controller.hookVersion(), null);
    page.w.dispatchEvent(new page.w.MessageEvent('message', {
      source: page.w, origin: page.w.location.origin,
      data: { type: 'aw.native.voice.event', event: { state: 'available', available: true, hookVersion: '0.3.90' } },
    }));
    assert.equal(controller.hookVersion(), '0.3.90');
  } finally { controller?.stop(); page.dom.window.close(); }
});