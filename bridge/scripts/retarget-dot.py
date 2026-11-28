"""Retarget the companion to the Dot the user selected, for ANY https://chatgpt.com/dots/ address.

Usage: python3 -I retarget-dot.py <evidence dir> [--url https://chatgpt.com/dots/...]

Run it after opening the Dot page in Chrome and pressing "Connect this Dot" in the receiver popup (it must say "This tab is that Dot").

1. If the receiver is already reading a Dot session, the target's identity is correct. Otherwise the identity the extension reports is
   learned by briefly running the host with a diagnostic that adds it to the host's private log. It stays in memory, is scrubbed from the
   log, the original host bundle is restored from a verified backup, and it is never printed or sent anywhere.
2. Only the Dot target (address, thread id "dot:" + identity, identity) is updated in desktop-cloud.json, with a private backup and schema
   validation. The bridge's open-command schema accepts no other thread id form.
3. The bridge and the Chrome native host are restarted and verified. Everything is restored automatically if a step fails.
"""
import argparse, datetime, hashlib, json, os, re, subprocess, sys, time
from pathlib import Path

ap = argparse.ArgumentParser()
ap.add_argument('evidence')
ap.add_argument('--url')
args = ap.parse_args()
EVID = Path(args.evidence)
home, uid = Path.home(), os.getuid()
CFG = home / '.agentic-wear/desktop-cloud.json'
BUNDLE = home / 'Agentic Wear Mac 0.3.17/browser-receiver/native-host.bundle.mjs'
RT = home / 'Library/Application Support/Agentic Wear/cloud-bridge-browser-20261011/bridge'
LABEL = 'io.github.sirbughunter.agenticwear.bridge'
bout = home / '.agentic-wear/bridge.stdout.log'
hostlog = home / '.agentic-wear/desktop-cloud-host.log'
status_file = home / '.agentic-wear/browser-receiver-status.json'
NODE = str(home / '.local/node/bin/node')
ts = str(int(time.time()))
run = lambda *a, **k: subprocess.run(a, capture_output=True, text=True, **k)
sha = lambda p: hashlib.sha256(Path(p).read_bytes()).hexdigest()
report = {'startedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='seconds'), 'steps': []}

ANY_DOT_URL = re.compile(r'^https://chatgpt\.com/dots/[A-Za-z0-9~._/-]*$')
DIRECT = re.compile(r'^https://chatgpt\.com/dots/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}~([a-f0-9]{32})$')
PROBE_FROM = 'throw new Error("Wrong Dot identity");'
PROBE_TO = 'throw new Error("Wrong Dot identity " + String(value.identity));'


def step(name, **kw):
    report['steps'].append({'t': datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='seconds'), 'step': name, **kw})
    print(json.dumps(report['steps'][-1]), flush=True)


def finish(code, outcome):
    report['outcome'] = outcome
    report['finishedAt'] = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='seconds')
    (EVID / 'receipt.json').write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps({'outcome': outcome}), flush=True)
    sys.exit(code)


def put(path, data, mode=None):
    tmp = path.with_name('.' + path.name + '.incoming')
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode if mode is not None else (path.stat().st_mode & 0o777))
    with os.fdopen(fd, 'wb') as f:
        f.write(data)
    os.replace(tmp, path)


def host_pids():
    return run('pgrep', '-f', 'native-host.bundle.mjs').stdout.split()


def restart_host(wait=30):
    old = host_pids()
    for pid in old:
        run('kill', '-TERM', pid)
    for _ in range(wait // 2):
        time.sleep(2)
        new = [p for p in host_pids() if p not in old]
        if new:
            return new[0]
    return None


def restart_bridge():
    size = bout.stat().st_size
    run('launchctl', 'kickstart', '-k', f'gui/{uid}/{LABEL}')
    end = time.time() + 90
    while time.time() < end:
        time.sleep(2)
        with bout.open('rb') as f:
            f.seek(size)
            if 'relay.socket.connected' in f.read().decode(errors='replace'):
                return size, True
    return size, False


def learn_identity():
    """Briefly run the host with a diagnostic so the identity the extension reports lands in its private log; restore everything."""
    original = BUNDLE.read_bytes()
    original_sha = hashlib.sha256(original).hexdigest()
    assert original.count(PROBE_FROM.encode()) == 1, 'the host bundle is not the expected version; stopped before changing anything'
    backup_path = BUNDLE.with_name(BUNDLE.name + '.pre-identity-probe-' + ts)
    fd = os.open(backup_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'wb') as f:
        f.write(original)
    assert sha(backup_path) == original_sha
    found, log_size = None, (hostlog.stat().st_size if hostlog.exists() else 0)
    try:
        put(BUNDLE, original.replace(PROBE_FROM.encode(), PROBE_TO.encode()))
        step('probe-running', newHostStarted=bool(restart_host()))
        for _ in range(25):
            time.sleep(2)
            text = hostlog.read_bytes()[log_size:].decode(errors='replace') if hostlog.exists() else ''
            m = re.search(r'Wrong Dot identity ([a-f0-9]{32})', text)
            if m:
                found = m.group(1)
                break
    finally:
        put(BUNDLE, original)
        assert sha(BUNDLE) == original_sha, 'could not restore the host bundle'
        if hostlog.exists() and found:
            hostlog.write_bytes(hostlog.read_bytes().replace(found.encode(), b'<redacted>'))
        restart_host()
    step('probe-finished', identityObserved=found is not None, hostBundleRestoredExactly=sha(BUNDLE) == original_sha,
         identityScrubbedFromLog=(found is None) or (found.encode() not in hostlog.read_bytes()))
    return found


# ---- inputs and guards --------------------------------------------------------------------------------------------
dc = json.loads(CFG.read_text())
targets = [t for t in dc.get('targets', []) if t.get('dotNamespace')]
assert len(targets) == 1, 'expected exactly one Dot target'
target = targets[0]
new_url = args.url or target.get('url')
assert new_url and ANY_DOT_URL.fullmatch(new_url) and len(new_url) <= 300, 'the address must be https://chatgpt.com/dots/… (letters, digits and ~ . _ / - only)'
step('inputs', addressChanges=new_url != target.get('url'), directDotAddress=bool(DIRECT.fullmatch(new_url)), isHomePage=new_url.endswith('/dots/home'))

cfg = json.loads((home / '.agentic-wear/config.json').read_text())
now_ms = time.time() * 1000
last_voice, calls = 0, {}
for line in bout.read_text(errors='replace').splitlines():
    try:
        e = json.loads(line)
    except ValueError:
        continue
    if not isinstance(e.get('at'), (int, float)) or not any(s in e.get('message', '') for s in ['voice.', 'call.']):
        continue
    last_voice = max(last_voice, e['at'])
    if e.get('callId') and e['at'] > calls.get(e['callId'], {}).get('at', 0):
        calls[e['callId']] = e
closed = {'closed', 'call.closed', 'browser.closed.late', 'stoppedByWatch', 'call.ended', 'browser.closed'}
guard = {'pendingTurns': len(cfg.get('pendingTurns') or []), 'voiceQuiet': not last_voice or now_ms - last_voice >= 120000,
         'noUnresolvedCalls': not any(now_ms - e['at'] < 1800000 and e.get('stage') not in closed for e in calls.values())}
step('guards', **guard)
if guard['pendingTurns'] or not (guard['voiceQuiet'] and guard['noUnresolvedCalls']):
    finish(1, 'guard failed; nothing changed')

# ---- 1) the identity: already accepted, or learned from the extension -----------------------------------------------
for _ in range(30):  # a host that was just restarted needs a moment before it reports its state
    before = json.loads(status_file.read_text()) if status_file.exists() else {}
    if before.get('status') == 'ready':
        break
    time.sleep(2)
reading_a_dot = before.get('status') == 'ready' and sum((before.get('sessionStatusCounts') or {}).values()) >= 1
if reading_a_dot and new_url == target.get('url'):
    identity = target['dotNamespace']
    step('identity-already-accepted', note='the receiver is reading a Dot session, so the target identity equals the extension identity')
else:
    identity = learn_identity()
if identity is None:
    finish(2, 'no rejected observation arrived: open your selected Dot page in Chrome (Connect this Dot must show "This tab is that Dot") and run again')

new_thread = 'dot:' + identity
step('compare', targetIdentityAlreadyMatches=identity == target['dotNamespace'], threadIdAlreadyCorrect=target['threadId'] == new_thread,
     addressAlreadyCorrect=new_url == target.get('url'))
if identity == target['dotNamespace'] and target['threadId'] == new_thread and new_url == target.get('url'):
    finish(0, 'nothing to change: the target already matches the selected Dot')

# ---- 2) update only the Dot target --------------------------------------------------------------------------------
backup = CFG.with_name(CFG.name + '.backup-before-retarget-' + ts)
fd = os.open(backup, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(fd, 'wb') as f:
    f.write(CFG.read_bytes())
assert sha(backup) == sha(CFG)
step('backup', file=backup.name, mode=oct(backup.stat().st_mode & 0o777))
updated = json.loads(CFG.read_text())
for t in updated['targets']:
    if t.get('dotNamespace'):
        t['url'], t['threadId'], t['dotNamespace'] = new_url, new_thread, identity
put(CFG, (json.dumps(updated, indent=2) + '\n').encode(), 0o600)
schema = run(NODE, '--input-type=module', '-e',
             "import { readFileSync } from 'node:fs'; import { desktopCloudConfigSchema } from './dist/desktop-cloud-protocol.js';"
             f"desktopCloudConfigSchema.parse(JSON.parse(readFileSync({str(CFG)!r}, 'utf8'))); console.log('valid');", cwd=str(RT))
after = json.loads(CFG.read_text())
untouched = all(after[k] == dc[k] for k in after if k != 'targets') and len(after['targets']) == len(dc['targets'])
step('updated', schemaValid=schema.stdout.strip() == 'valid', otherFieldsUntouched=untouched, mode=oct(CFG.stat().st_mode & 0o777))


def restore():
    put(CFG, backup.read_bytes(), 0o600)
    step('restored-backup')
    restart_bridge()
    restart_host()


if schema.stdout.strip() != 'valid' or not untouched:
    restore()
    finish(3, 'the updated file did not validate; the original was restored')

# ---- 3) restart and verify ----------------------------------------------------------------------------------------
size, ok = restart_bridge()
step('restart-bridge', reconnected=ok)
if not ok:
    restore()
    finish(4, 'the bridge did not reconnect; the original was restored')
host_log_size = hostlog.stat().st_size if hostlog.exists() else 0
new_host = restart_host()
time.sleep(14)
tail = hostlog.read_bytes()[host_log_size:].decode(errors='replace') if hostlog.exists() else ''
with bout.open('rb') as f:
    f.seek(size)
    btail = f.read().decode(errors='replace')
st = json.loads(status_file.read_text())
step('verify', newHostStarted=bool(new_host), wrongDotIdentityAfterRetarget='Wrong Dot identity' in tail, receiverStatus=st.get('status'),
     sessionStatusCounts=st.get('sessionStatusCounts'), bridgeAuthenticated='desktop.cloud.authenticated' in btail,
     frameRejectedCount=btail.count('desktop.cloud.frame_rejected'), disconnects=btail.count('desktop.cloud.disconnected'))
finish(0, 'retargeted; see verify for the receiver state')
