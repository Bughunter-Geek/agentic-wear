#!/bin/bash
# zrok-launch.sh - guarded launch wrapper for a zrok tunnel in front of the local relay.
# Run it from a LaunchAgent (see ../README.md). Required: RELAY_ZROK_ENV_ZID and RELAY_ZROK_NAME.
#
# Runs `zrok2 share public` as a child process (never exec), so launchd's stop reaches
# zrok2 through this wrapper and zrok2 can release its share. Before every launch it
# releases an orphaned share that holds the public name, and only when all three hold:
#   (a) overview lists that share in this Mac's environment (ENV_ZID);
#   (b) its target is the local relay (TARGET);
#   (c) no other `zrok2 share` process is running for this user.
# It never changes the name or namespace, other shares or other environments.
#
# Failures retry with exponential backoff (60 s doubling to 600 s; reset after a run of
# at least 600 s). A 409 "name in use" exit re-runs the guarded check. Logs over 10 MiB
# are copied to <log>.1 and truncated in place before each launch.
#
# Health check: zrok2 can lose its session and keep running with a dead share (the public
# address then answers 502 while the local relay is fine). While zrok2 runs, a watcher
# compares the HTTP status of the public address with the local relay's. When the local
# relay answers and the public address gives a different status HEALTH_FAILS times in a
# row, it stops zrok2 and the normal retry loop relaunches it. A local relay that does not
# answer is not the tunnel's fault and never triggers a restart.
#
# Settings come from the environment; the LaunchAgent sets the two required ones.
set -u

ZROK2_BIN=${ZROK2_BIN:-zrok2}
ENV_ZID=${RELAY_ZROK_ENV_ZID:?set RELAY_ZROK_ENV_ZID to the zrok environment id of this Mac}
SHARE_NAME=${RELAY_ZROK_NAME:?set RELAY_ZROK_NAME to your reserved zrok name}
NAMESPACE=${RELAY_ZROK_NAMESPACE:-public}
TARGET=${RELAY_ZROK_TARGET:-http://127.0.0.1:8789}
BACKOFF_BASE=${RELAY_ZROK_BACKOFF_BASE:-60}
BACKOFF_CAP=${RELAY_ZROK_BACKOFF_CAP:-600}
RESET_AFTER=${RELAY_ZROK_RESET_AFTER:-600}
SETTLE_SECS=${RELAY_ZROK_SETTLE_SECS:-5}
CAPPED_SECS=${RELAY_ZROK_CAPPED_SECS:-45}
LOG_MAX_BYTES=${RELAY_ZROK_LOG_MAX_BYTES:-10485760}
LOG_DIR=${RELAY_ZROK_LOG_DIR:-$HOME/.agentic-wear/relay-logs}
ERR_LOG=${RELAY_ZROK_ERR_LOG:-$LOG_DIR/relay-zrok.err.log}
OUT_LOG=${RELAY_ZROK_OUT_LOG:-$LOG_DIR/relay-zrok.out.log}
PROC_PATTERN=${RELAY_ZROK_PROC_PATTERN:-/zrok2 share }
HEALTH_GRACE=${RELAY_ZROK_HEALTH_GRACE:-90}
HEALTH_INTERVAL=${RELAY_ZROK_HEALTH_INTERVAL:-60}
HEALTH_FAILS=${RELAY_ZROK_HEALTH_FAILS:-3}
HEALTH_TIMEOUT=${RELAY_ZROK_HEALTH_TIMEOUT:-15}
BRIDGE_CONFIG=${RELAY_ZROK_BRIDGE_CONFIG:-$HOME/.agentic-wear/config.json}
PUBLIC_URL=${RELAY_ZROK_PUBLIC_URL:-}

STOP=0
CHILD=""
SLEEPER=""
WATCHER=""
LAST_RC=0
DELETED=0

# Guard logic: reads an `overview --json` file and prints one line: kind<TAB>token<TAB>reason.
# kind is delete (all of a/b hold), none (name unbound), refuse, or error.
read -r -d '' GUARD_PY <<'PY'
import json
import re
import sys


def say(kind, token, reason):
    sys.stdout.write("%s\t%s\t%s\n" % (kind, token, reason))
    sys.exit(0)


def decide(path, name, namespace, env_zid, target):
    with open(path) as handle:
        overview = json.load(handle)
    environments = overview["environments"]
    names = overview.get("names") or []
    bound = sorted({n.get("shareToken") for n in names
                    if n.get("name") == name and n.get("namespaceToken") == namespace
                    and n.get("shareToken")})
    if not bound:
        say("none", "-", "%s:%s is not bound to a share" % (namespace, name))
    if len(bound) > 1:
        say("refuse", "-", "%s:%s is bound to several shares; not deleting" % (namespace, name))
    token = bound[0]
    if not re.match(r"^[A-Za-z0-9]+$", str(token)):
        say("refuse", "-", "bound share token has an unexpected format; not deleting")
    holders = []
    for env in environments:
        zid = (env.get("environment") or {}).get("zId")
        for share in env.get("shares") or []:
            if share.get("shareToken") == token:
                holders.append((zid, share))
    if not holders:
        say("refuse", token, "bound share is not listed in overview, so its target cannot be checked; not deleting")
    if len(holders) > 1:
        say("refuse", token, "bound share is listed more than once; not deleting")
    zid, share = holders[0]
    if zid != env_zid or share.get("envZId") != env_zid:
        say("refuse", token, "bound share belongs to environment %s, not %s; not deleting" % (zid, env_zid))
    if share.get("target") != target:
        say("refuse", token, "bound share target %s is not %s; not deleting" % (share.get("target"), target))
    say("delete", token, "orphan of %s:%s in this environment with target %s" % (namespace, name, target))


try:
    decide(sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5])
except SystemExit:
    raise
except Exception as exc:
    say("error", "-", "overview not usable (%s); not deleting" % type(exc).__name__)
PY

log() {
  printf '%s relay-zrok-launch[%s] %s\n' "$(/bin/date '+%Y-%m-%dT%H:%M:%S%z')" "$$" "$*" >&2
}

# Waits for a PID. A trapped signal interrupts bash's wait, so loop until the PID is gone.
wait_pid() {
  local pid=$1 rc=0
  while :; do
    wait "$pid"
    rc=$?
    kill -0 "$pid" 2>/dev/null || break
  done
  return "$rc"
}

# Prints the HTTP status of URL, or 000 when there is no HTTP answer.
http_status() {
  /usr/bin/curl -s -o /dev/null -w '%{http_code}' -m "$HEALTH_TIMEOUT" "$1" 2>/dev/null || true
}

# The public address the Watch uses, read from the bridge configuration (origin only).
public_url() {
  if [ -n "$PUBLIC_URL" ]; then printf '%s' "$PUBLIC_URL"; return 0; fi
  /usr/bin/python3 -I -c 'import json,sys,urllib.parse
u=urllib.parse.urlsplit(json.load(open(sys.argv[1]))["relayUrl"])
assert u.scheme=="https" and u.hostname
sys.stdout.write("https://"+u.netloc+"/")' "$BRIDGE_CONFIG" 2>/dev/null
}

# Runs beside zrok2 (pid $1). Stops it after HEALTH_FAILS consecutive failed comparisons.
health_watch() {
  local pid=$1 url fails=0 local_code public_code
  url=$(public_url)
  if [ -z "$url" ]; then log "health check disabled: no public address in $BRIDGE_CONFIG"; return 0; fi
  /bin/sleep "$HEALTH_GRACE"
  while kill -0 "$pid" 2>/dev/null; do
    local_code=$(http_status "$TARGET/")
    if [ -z "$local_code" ] || [ "$local_code" = "000" ]; then
      fails=0
    else
      public_code=$(http_status "$url")
      if [ "$public_code" = "$local_code" ]; then
        if [ "$fails" -gt 0 ]; then log "health check: public address answers again ($public_code)"; fi
        fails=0
      else
        fails=$(( fails + 1 ))
        log "health check: public address status ${public_code:-000}, local relay $local_code ($fails/$HEALTH_FAILS)"
        if [ "$fails" -ge "$HEALTH_FAILS" ]; then
          log "health check: tunnel is not passing traffic; stopping zrok2 pid $pid for a relaunch"
          kill -TERM "$pid" 2>/dev/null
          /bin/sleep 20
          if kill -0 "$pid" 2>/dev/null; then log "health check: zrok2 pid $pid ignored TERM; sending KILL"; kill -KILL "$pid" 2>/dev/null; fi
          return 0
        fi
      fi
    fi
    /bin/sleep "$HEALTH_INTERVAL"
  done
}

stop_watcher() {
  if [ -n "$WATCHER" ]; then
    local kids
    kids=$(/usr/bin/pgrep -P "$WATCHER" 2>/dev/null)
    kill "$WATCHER" 2>/dev/null
    if [ -n "$kids" ]; then kill $kids 2>/dev/null; fi
    wait "$WATCHER" 2>/dev/null
    WATCHER=""
  fi
}

on_signal() {
  STOP=1
  log "received SIG$1; forwarding to ${CHILD:-no running child} and stopping once it exits"
  if [ -n "$CHILD" ]; then kill -"$1" "$CHILD" 2>/dev/null; fi
  if [ -n "$SLEEPER" ]; then kill "$SLEEPER" 2>/dev/null; fi
  stop_watcher
}
trap 'on_signal TERM' TERM
trap 'on_signal INT' INT
trap 'on_signal HUP' HUP

file_size() {
  /usr/bin/stat -f %z "$1" 2>/dev/null || echo 0
}

# Copies a log over LOG_MAX_BYTES to <log>.1 and truncates the original in place.
# Truncation keeps launchd's O_APPEND descriptors valid; the copy is verified first.
rotate_if_big() {
  local f=$1 size
  [ -f "$f" ] || return 0
  size=$(file_size "$f")
  if [ "$size" -gt "$LOG_MAX_BYTES" ]; then
    if /bin/cp "$f" "$f.1" && [ "$(file_size "$f.1")" -eq "$size" ] && : > "$f"; then
      log "rotated $f ($size bytes) to $f.1 and truncated it in place"
    else
      log "ERROR: could not rotate $f; left unchanged"
    fi
  fi
}

# Runs a command with stdout to OUTFILE and a SECS watchdog. Returns its status.
run_capped() {
  local secs=$1 outf=$2 pid watch rc
  shift 2
  "$@" >"$outf" &
  pid=$!
  CHILD=$pid
  ( sleep "$secs"; kill -TERM "$pid" 2>/dev/null ) &
  watch=$!
  wait_pid "$pid"
  rc=$?
  CHILD=""
  kill "$watch" 2>/dev/null
  wait "$watch" 2>/dev/null
  return "$rc"
}

sleep_or_stop() {
  /bin/sleep "$1" &
  SLEEPER=$!
  wait_pid "$SLEEPER"
  SLEEPER=""
}

# True when the child's output since the given log offsets reports the 409 name conflict.
name_in_use_since() {
  {
    /usr/bin/tail -c +"$(( $1 + 1 ))" "$ERR_LOG"
    /usr/bin/tail -c +"$(( $2 + 1 ))" "$OUT_LOG"
  } 2>/dev/null | /usr/bin/grep -E -q 'in use by share|(^|[^0-9])409([^0-9]|$)'
}

# Pre-start guard. Sets DELETED=1 only when it deleted an orphan. Never blocks startup.
orphan_check() {
  local tmp rc decision kind token reason prc drc
  DELETED=0
  tmp=$(/usr/bin/mktemp "${TMPDIR:-/tmp}/relay-zrok-overview.XXXXXX") || {
    log "orphan check skipped (no temp file); continuing to launch"
    return 0
  }
  run_capped "$CAPPED_SECS" "$tmp" "$ZROK2_BIN" overview --json
  rc=$?
  if [ "$rc" -ne 0 ]; then
    /bin/rm -f "$tmp"
    log "orphan check: 'zrok2 overview --json' failed rc=$rc; continuing to launch"
    return 0
  fi
  decision=$(/usr/bin/python3 -I -c "$GUARD_PY" "$tmp" "$SHARE_NAME" "$NAMESPACE" "$ENV_ZID" "$TARGET" 2>/dev/null)
  /bin/rm -f "$tmp"
  IFS=$'\t' read -r kind token reason <<<"$decision"
  case "$kind" in
    none)
      log "orphan check: $reason" ;;
    delete)
      # Fail closed: any pgrep result other than "no match" blocks the delete.
      /usr/bin/pgrep -u "$UID" -f "$PROC_PATTERN" >/dev/null 2>&1
      prc=$?
      if [ "$prc" -ne 1 ]; then
        log "orphan check: share $token is an orphan candidate, but another zrok2 share process is running (pgrep rc=$prc); not deleting"
      elif [ "$STOP" -ne 0 ]; then
        log "orphan check: stop requested; not deleting share $token"
      else
        log "orphan check: deleting share $token ($reason)"
        run_capped "$CAPPED_SECS" /dev/null "$ZROK2_BIN" delete share "$token"
        drc=$?
        if [ "$drc" -eq 0 ]; then
          DELETED=1
          log "orphan check: deleted share $token"
        else
          log "orphan check: delete of share $token failed rc=$drc; continuing to launch"
        fi
      fi ;;
    *)
      log "orphan check: not deleting (${reason:-guard produced no decision})" ;;
  esac
  return 0
}

main() {
  local attempt=0 delay=$BACKOFF_BASE start dur rc err_off out_off
  log "start: wrapper pid $$; $ZROK2_BIN share public $TARGET -n $NAMESPACE:$SHARE_NAME (env $ENV_ZID)"
  while :; do
    if [ "$STOP" -ne 0 ]; then log "stop requested before launch; exiting"; exit "$LAST_RC"; fi
    rotate_if_big "$ERR_LOG"
    rotate_if_big "$OUT_LOG"
    orphan_check
    if [ "$STOP" -ne 0 ]; then log "stop requested before launch; exiting"; exit "$LAST_RC"; fi

    attempt=$(( attempt + 1 ))
    err_off=$(file_size "$ERR_LOG")
    out_off=$(file_size "$OUT_LOG")
    start=$(/bin/date +%s)
    log "attempt $attempt: starting zrok2 share"
    "$ZROK2_BIN" share public "$TARGET" -n "$NAMESPACE:$SHARE_NAME" --headless --force-local &
    CHILD=$!
    log "attempt $attempt: zrok2 pid $CHILD"
    health_watch "$CHILD" &
    WATCHER=$!
    wait_pid "$CHILD"
    rc=$?
    CHILD=""
    stop_watcher
    LAST_RC=$rc
    dur=$(( $(/bin/date +%s) - start ))
    log "attempt $attempt: zrok2 exited rc=$rc after ${dur}s"
    if [ "$STOP" -ne 0 ]; then log "stop completed; exiting"; exit "$rc"; fi

    if [ "$dur" -ge "$RESET_AFTER" ]; then delay=$BACKOFF_BASE; fi
    if [ "$rc" -eq 2 ] && name_in_use_since "$err_off" "$out_off"; then
      log "attempt $attempt: name in use (409); running the guarded check again"
      orphan_check
      if [ "$DELETED" -eq 1 ]; then
        log "attempt $attempt: orphan released; relaunching in ${SETTLE_SECS}s"
        sleep_or_stop "$SETTLE_SECS"
        continue
      fi
    fi
    if [ "$rc" -eq 0 ]; then
      log "attempt $attempt: zrok2 exited 0 without a stop request; treating it as a failure"
    fi
    log "retry in ${delay}s"
    sleep_or_stop "$delay"
    delay=$(( delay * 2 ))
    if [ "$delay" -gt "$BACKOFF_CAP" ]; then delay=$BACKOFF_CAP; fi
  done
}

main "$@"
