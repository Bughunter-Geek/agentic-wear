import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm, readFile, readdir, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createServer } from 'node:net';
import { createHash, randomBytes, randomUUID, createHmac, webcrypto } from 'node:crypto';
import { once } from 'node:events';
import { setTimeout as delay } from 'node:timers/promises';
import WebSocket from 'ws';
import { initialize, launch, loadSettings } from '../server.mjs';
import { createSnapshot, restoreSnapshot } from '../recovery.mjs';

const userAgent = 'OpenAI File Downloader, XaiImageApiFetch/1.0';
const hash = value => createHash('sha256').update(value).digest('hex');
async function freePort() {
  const server = createServer(); server.listen(0, '127.0.0.1');
  await once(server, 'listening'); const port = server.address().port;
  await new Promise(resolve => server.close(resolve)); return port;
}
async function start(stateDir, port) {
  const server = await launch({stateDir, port, localTest: true, stdio: ['ignore', 'ignore', 'pipe']});
  let error = ''; server.child.stderr.on('data', chunk => { error = (error + chunk).slice(-1800); });
  for (let i = 0; i < 120; i++) {
    if (server.child.exitCode !== null || server.child.signalCode) throw new Error('workerd startup failed: ' + error);
    try { if ((await fetch(server.url + '/health', {headers:{'User-Agent':userAgent}, signal:AbortSignal.timeout(250)})).ok) return server; } catch {}
    await delay(50);
  }
  server.child.kill('SIGTERM'); await server.done;
  throw new Error('Local relay did not start: ' + error);
}

test('private configuration is initialized once; live startup requires push credentials', async () => {
  const stateDir = await mkdtemp(join(tmpdir(), 'wear-relay-settings-'));
  try {
    const settings = await initialize(stateDir);
    const original = await readFile(join(stateDir, 'settings.json'));
    await assert.rejects(initialize(stateDir), {code:'EEXIST'});
    assert.deepEqual(await readFile(join(stateDir, 'settings.json')), original);
    await assert.rejects(loadSettings(stateDir, false), /PUBLIC_RELAY_ORIGIN/);
    assert.deepEqual(await loadSettings(stateDir, true), settings);
    settings.bindings.PUBLIC_RELAY_ORIGIN = 'https://relay.example.test';
    await writeFile(join(stateDir,'settings.json'), JSON.stringify(settings), {mode:0o600});
    await assert.rejects(loadSettings(stateDir, false), /Firebase push settings are missing/);
    assert.equal((await stat(join(stateDir, 'settings.json'))).mode & 0o777, 0o600);
  } finally { await rm(stateDir, {recursive:true, force:true}); }
});

test('real HTTP/WebSocket relay preserves pairing, encrypted inbox, update bytes and rate limits after a crash and snapshot restore', {timeout:45000}, async () => {
  const stateDir = await mkdtemp(join(tmpdir(), 'wear-relay-runtime-'));
  const recoveryDir = await mkdtemp(join(tmpdir(), 'wear-relay-recovery-'));
  const snapshotDir = join(recoveryDir, 'snapshot'), restoredDir = join(recoveryDir, 'restored');
  const settings = await initialize(stateDir);
  const publicUrl = process.env.WEAR_RELAY_TEST_PUBLIC_URL;
  settings.bindings.PUBLIC_RELAY_ORIGIN = publicUrl ?? 'https://relay.example.test';
  await writeFile(join(stateDir,'settings.json'),JSON.stringify(settings),{mode:0o600});
  const port = process.env.WEAR_RELAY_TEST_PORT ? Number(process.env.WEAR_RELAY_TEST_PORT) : await freePort();
  let server; let socket;
  try {
    server = await start(stateDir, port);
    await assert.rejects(launch({stateDir, port:port+1, localTest:true}), /already in use/);
    await assert.rejects(createSnapshot(stateDir,snapshotDir), /already in use/);
    const request = (path, credential, body, method = body ? 'POST' : 'GET', extraHeaders = {}) => fetch((publicUrl ?? server.url) + path, {
      method, headers: {'User-Agent': userAgent, ...(credential ? {Authorization:'Bearer ' + credential} : {}),
        ...(body ? {'Content-Type':'application/json'} : {}), ...extraHeaders},
      ...(body ? {body: Buffer.isBuffer(body) ? body : JSON.stringify(body)} : {}), signal:AbortSignal.timeout(5000),
    });
    const object = async (response, status = 200) => { assert.equal(response.status, status); return response.json(); };
    const authSecret = randomBytes(32);
    const pairId = createHash('sha256').update('agentic-wear-pair-id-v2\0').update(authSecret).digest('base64url');
    const makeKeys = () => webcrypto.subtle.generateKey({name:'ECDH',namedCurve:'P-256'}, true, ['deriveBits']);
    const bridgeKeys = await makeKeys(), watchKeys = await makeKeys();
    const exportKey = async key => Buffer.from(await webcrypto.subtle.exportKey('spki', key)).toString('base64');
    const bridgePublicKey = await exportKey(bridgeKeys.publicKey), watchPublicKey = await exportKey(watchKeys.publicKey);
    const proof = role => createHmac('sha256',authSecret).update(`agentic-wear-pair-v2\n${pairId}\n${role}\n${bridgePublicKey}\n${watchPublicKey}`).digest('base64url');
    const watchProof = proof('watch'), bridgeProof = proof('bridge');
    const path = action => `/v1/pairs/${pairId}/${action}`;
    assert.equal((await request('/v1/pair/start', null, {pairId,bridgePublicKey})).status, 401);
    const {bridgeCredential} = await object(await request('/v1/pair/start', settings.bindings.PAIRING_BOOTSTRAP_SECRET, {pairId,bridgePublicKey}));
    const completed = await object(await request('/v1/pair/complete', null, {pairId,watchPublicKey}));
    const {watchCredential} = completed;
    assert.equal(completed.bridgePublicKey, bridgePublicKey);
    assert.equal((await request(path('inbox'), watchCredential)).status, 409);
    await object(await request(path('confirm-watch'), watchCredential, {watchProof}), 202);
    assert.deepEqual(await object(await request(path('status'), bridgeCredential)), {paired:false,watchPublicKey,watchProof});
    await object(await request(path('confirm-bridge'), bridgeCredential, {watchPublicKey,watchProof,bridgeProof}));
    assert.deepEqual(await object(await request(path('watch-status'), watchCredential)), {paired:true,bridgeProof});
    assert.equal((await request(path('inbox'), bridgeCredential)).status, 401);
    assert.equal((await request(path('status'), watchCredential)).status, 401);

    // Real opaque ciphertext. Only the test endpoints have the ECDH private keys.
    const shared = await webcrypto.subtle.deriveBits({name:'ECDH',public:watchKeys.publicKey},bridgeKeys.privateKey,256);
    const peer = await webcrypto.subtle.deriveBits({name:'ECDH',public:bridgeKeys.publicKey},watchKeys.privateKey,256);
    assert.deepEqual(Buffer.from(shared), Buffer.from(peer));
    const key = await webcrypto.subtle.importKey('raw',shared,'AES-GCM',false,['encrypt','decrypt']);
    const plaintext = Buffer.from('private fixture ' + randomUUID());
    const nonce = randomBytes(12);
    const envelope = {version:1,messageId:randomUUID(),sender:'bridge',recipient:'watch',sentAt:Date.now(),nonce:nonce.toString('base64'),
      ciphertext:Buffer.from(await webcrypto.subtle.encrypt({name:'AES-GCM',iv:nonce},key,plaintext)).toString('base64')};
    assert.deepEqual(await object(await request(path('to-watch'),bridgeCredential,envelope),202),{accepted:true,inserted:true});
    assert.deepEqual(await object(await request(path('to-watch'),bridgeCredential,envelope),202),{accepted:true,inserted:false});
    assert.deepEqual((await object(await request(path('inbox'),watchCredential))).messages,[envelope]);

    // Read-only state replaces only its opaque slot. Delivery events remain FIFO,
    // and stale/replayed snapshots cannot replace a newer one or trigger a wake.
    const slot = hash('paired-chat-full'), previewSlot = hash('paired-chat-preview');
    let latest;
    for (let i=0;i<12;i++) {
      latest = {...envelope,messageId:randomUUID(),sentAt:envelope.sentAt+1+i,replaceKey:slot,wake:false};
      await object(await request(path('to-watch'),bridgeCredential,latest),202);
    }
    const stale = {...latest,messageId:randomUUID(),sentAt:latest.sentAt-1};
    assert.equal((await object(await request(path('to-watch'),bridgeCredential,stale),202)).inserted,false);
    assert.equal((await object(await request(path('to-watch'),bridgeCredential,latest),202)).inserted,false);
    const preview = {...latest,messageId:randomUUID(),replaceKey:previewSlot};
    assert.equal((await request(path('to-watch'),watchCredential,preview)).status,401);
    await object(await request(path('to-watch'),bridgeCredential,preview),202);
    assert.deepEqual((await object(await request(path('inbox'),watchCredential))).messages,[envelope,latest,preview]);
    await object(await request(path('ack'),watchCredential,{messageIds:[latest.messageId,preview.messageId]}));
    assert.deepEqual((await object(await request(path('inbox'),watchCredential))).messages,[envelope]);

    const outbound = {...envelope,messageId:randomUUID(),sender:'watch',recipient:'bridge'};
    assert.equal((await object(await request(path('to-bridge'),watchCredential,outbound),503)).code,'bridge_offline');
    socket = new WebSocket((publicUrl ?? server.url).replace(/^http/,'ws') + path('bridge'),{headers:{Authorization:'Bearer '+bridgeCredential,'User-Agent':userAgent}});
    await once(socket,'open');
    const messages = [];
    socket.on('message',bytes => messages.push(JSON.parse(String(bytes))));
    await object(await request(path('to-bridge'),watchCredential,outbound),202);
    for(let i=0; i<40 && !messages.some(m=>m.type==='envelope');i++) await delay(25);
    assert.deepEqual(messages.find(m=>m.type==='envelope')?.envelope,outbound);
    socket.send(JSON.stringify({type:'ping',at:Date.now()}));
    for(let i=0; i<40 && !messages.some(m=>m.type==='pong');i++) await delay(25);
    assert.ok(messages.some(m=>m.type==='pong'));
    socket.close(1000); await once(socket,'close'); socket = null;

    const update = randomBytes(1024*1024 + 17); // Binary storage fixture, not a distributable APK.
    const digest = hash(update);
    const headers = {'Content-Type':'application/octet-stream','X-Update-Tester-Capable':'true','X-Update-Track':'private','X-Update-Version-Code':'1','X-Update-Version-Name':'fixture.1',
      'X-Update-Sha256':digest,'X-Update-Expires-At':String(Date.now()+3600000)};
    await object(await request(path('private-update'),bridgeCredential,update,'PUT',headers),201);

    // One completion above plus seven failed attempts exhausts the local budget.
    for(let i=0;i<7;i++) assert.equal((await request('/v1/pair/complete',null,{pairId:'A'.repeat(43),watchPublicKey},'POST',{'CF-Connecting-IP':'203.0.113.'+i})).status,401);
    assert.equal((await request('/v1/pair/complete',null,{pairId:'B'.repeat(43),watchPublicKey})).status,429);

    server.child.kill('SIGKILL'); await server.done;
    await createSnapshot(stateDir,snapshotDir);
    await assert.rejects(createSnapshot(stateDir,snapshotDir), {code:'EEXIST'});
    await assert.rejects(restoreSnapshot(snapshotDir,stateDir), {code:'EEXIST'});
    await restoreSnapshot(snapshotDir,restoredDir);
    server = await start(restoredDir, port);
    assert.deepEqual(await object(await request(path('watch-status'),watchCredential)),{paired:true,bridgeProof});
    assert.equal((await request('/v1/pair/complete',null,{pairId:'C'.repeat(43),watchPublicKey})).status,429);
    const restored = (await object(await request(path('inbox'),watchCredential))).messages;
    assert.deepEqual(restored,[envelope]);
    assert.deepEqual(Buffer.from(await webcrypto.subtle.decrypt({name:'AES-GCM',iv:nonce},key,Buffer.from(restored[0].ciphertext,'base64'))),plaintext);
    const manifest = await object(await request(path('private-update/manifest'),watchCredential));
    assert.equal(manifest.sha256,digest);
    assert.equal(manifest.apkUrl,settings.bindings.PUBLIC_RELAY_ORIGIN + path('private-update/apk/'+digest));
    assert.equal(hash(Buffer.from(await (await request(path('private-update/apk/'+digest),watchCredential)).arrayBuffer())),digest);
    assert.equal((await request(path('private-update/manifest'),bridgeCredential)).status,401);
    assert.equal((await request(path('private-update'),bridgeCredential,update,'PUT',headers)).status,409);
    assert.deepEqual(await object(await request(path('ack'),watchCredential,{messageIds:[envelope.messageId]})),{acknowledged:1});
    assert.deepEqual((await object(await request(path('inbox'),watchCredential))).messages,[]);
    assert.equal((await request('/runtime.capnp')).status,404);
    assert.equal((await request('/settings.json')).status,404);
    server.child.kill('SIGTERM'); await server.done; server = null;
    const files = await readdir(join(restoredDir,'objects'), {recursive:true});
    const databases = files.filter(name=>name.endsWith('.sqlite'));
    assert.ok(databases.length >= 3);
    for(const name of databases) assert.equal((await readFile(join(restoredDir,'objects',name))).includes(plaintext),false);
    const snapshotSettings = join(snapshotDir,'settings.json');
    await writeFile(snapshotSettings, (await readFile(snapshotSettings,'utf8'))+'\n');
    await assert.rejects(restoreSnapshot(snapshotDir,join(recoveryDir,'corrupt')), /integrity check failed/);
  } finally {
    socket?.terminate();
    if(server && server.child.exitCode === null && !server.child.signalCode) { server.child.kill('SIGTERM'); await server.done; }
    await rm(stateDir,{recursive:true,force:true});
    await rm(recoveryDir,{recursive:true,force:true});
  }
});


test('live startup without Firebase succeeds only with allowWithoutPush, still requires PUBLIC_RELAY_ORIGIN, rejects partial Firebase config, and delivers inbox messages without push', {timeout:30000}, async () => {
  const stateDir = await mkdtemp(join(tmpdir(), 'wear-relay-nopush-'));
  let server;
  try {
    const settings = await initialize(stateDir);
    await assert.rejects(loadSettings(stateDir, {allowWithoutPush: true}), /PUBLIC_RELAY_ORIGIN/);
    settings.bindings.PUBLIC_RELAY_ORIGIN = 'https://relay.example.test';
    settings.bindings.FIREBASE_PROJECT_ID = 'partial-only';
    await writeFile(join(stateDir, 'settings.json'), JSON.stringify(settings), {mode: 0o600});
    await assert.rejects(loadSettings(stateDir, {allowWithoutPush: true}), /Firebase push settings are incomplete/);
    settings.bindings.FIREBASE_CLIENT_EMAIL = 'svc@example.test';
    settings.bindings.FIREBASE_PRIVATE_KEY = '   ';
    await writeFile(join(stateDir, 'settings.json'), JSON.stringify(settings), {mode: 0o600});
    await assert.rejects(loadSettings(stateDir, {allowWithoutPush: true}), /Firebase push settings are incomplete/);
    delete settings.bindings.FIREBASE_PROJECT_ID;
    delete settings.bindings.FIREBASE_CLIENT_EMAIL;
    delete settings.bindings.FIREBASE_PRIVATE_KEY;
    await writeFile(join(stateDir, 'settings.json'), JSON.stringify(settings), {mode: 0o600});
    assert.deepEqual(await loadSettings(stateDir, {allowWithoutPush: true}), settings);

    const port = await freePort();
    server = await launch({stateDir, port, allowWithoutPush: true, stdio: ['ignore', 'ignore', 'pipe']});
    let stderr = '';
    server.child.stderr.on('data', chunk => { stderr = (stderr + chunk).slice(-1800); });
    let healthy = false;
    for (let i = 0; i < 120; i++) {
      if (server.child.exitCode !== null || server.child.signalCode) throw new Error('workerd startup failed: ' + stderr);
      try { if ((await fetch(server.url + '/health', {headers: {'User-Agent': userAgent}, signal: AbortSignal.timeout(250)})).ok) { healthy = true; break; } } catch {}
      await delay(50);
    }
    if (!healthy) throw new Error('Local relay did not start: ' + stderr);
    const req = (path, cred, body) => fetch(server.url + path, {
      method: body ? 'POST' : 'GET',
      headers: {'User-Agent': userAgent, ...(cred ? {Authorization: 'Bearer ' + cred} : {}), ...(body ? {'Content-Type': 'application/json'} : {})},
      ...(body ? {body: JSON.stringify(body)} : {}),
      signal: AbortSignal.timeout(5000),
    });
    const authSecret = randomBytes(32);
    const pairId = createHash('sha256').update('agentic-wear-pair-id-v2\0').update(authSecret).digest('base64url');
    const makeKeys = () => webcrypto.subtle.generateKey({name: 'ECDH', namedCurve: 'P-256'}, true, ['deriveBits']);
    const bKeys = await makeKeys(), wKeys = await makeKeys();
    const exp = async k => Buffer.from(await webcrypto.subtle.exportKey('spki', k)).toString('base64');
    const bridgePublicKey = await exp(bKeys.publicKey), watchPublicKey = await exp(wKeys.publicKey);
    const proof = role => createHmac('sha256', authSecret).update(`agentic-wear-pair-v2\n${pairId}\n${role}\n${bridgePublicKey}\n${watchPublicKey}`).digest('base64url');
    const {bridgeCredential} = await (await req('/v1/pair/start', settings.bindings.PAIRING_BOOTSTRAP_SECRET, {pairId, bridgePublicKey})).json();
    const {watchCredential} = await (await req('/v1/pair/complete', null, {pairId, watchPublicKey, fcmInstallationId: 'f'.repeat(24)})).json();
    assert.equal((await req(`/v1/pairs/${pairId}/confirm-watch`, watchCredential, {watchProof: proof('watch')})).status, 202);
    assert.equal((await req(`/v1/pairs/${pairId}/confirm-bridge`, bridgeCredential, {watchPublicKey, watchProof: proof('watch'), bridgeProof: proof('bridge')})).status, 200);
    const envelope = {
      version: 1, messageId: randomUUID(), sender: 'bridge', recipient: 'watch', sentAt: Date.now(),
      nonce: randomBytes(12).toString('base64'), ciphertext: randomBytes(24).toString('base64'),
    };
    const sent = await req(`/v1/pairs/${pairId}/to-watch`, bridgeCredential, envelope);
    assert.equal(sent.status, 202);
    assert.deepEqual(await sent.json(), {accepted: true, inserted: true});
    const inbox = await (await req(`/v1/pairs/${pairId}/inbox`, watchCredential)).json();
    assert.deepEqual(inbox.messages, [envelope]);
  } finally {
    if (server && server.child.exitCode === null && !server.child.signalCode) { server.child.kill('SIGTERM'); await server.done; }
    await rm(stateDir, {recursive: true, force: true});
  }
});
