# Local relay

Runs the Agentic Wear relay on your own Mac instead of on Cloudflare. It needs no Cloudflare account and no paid domain: the relay listens on `127.0.0.1` only, and a tunnel gives it a public HTTPS address that the Watch can reach.

This is the route the maintainer uses daily. It is a developer setup, not a one-click installer.

## What you need

- A Mac that stays **awake and online**, with Node.js 22 or newer.
- A tunnel with a **fixed** HTTPS address. This guide uses the free tier of [zrok](https://zrok.io/) with a reserved name. Any tunnel that forwards HTTP and WebSocket to `127.0.0.1:8789` works.
- **Recommended — Background alerts:** your own Firebase project, and a Watch app **built with that same project** (see [self-hosted setup](../docs/self-hosted-setup.md)). The relay can only push to an app built for its own Firebase project. *Tip: You can ask your AI coding agent to build the custom Watch app for background notifications for you.*
- **Optional — Foreground-only sync:** If you try the prebuilt public Watch APK without your own Firebase project, omit the `FIREBASE_*` keys and start with `--without-push`; the Watch then syncs whenever the app is open, without background push alerts.

## 1. Install and test

```sh
cd local-relay
npm ci
npm test
```

The tests start the real relay on loopback with generated data. They cover pairing, role isolation, encrypted envelope storage, WebSocket delivery, update storage and restart after a crash.

## 2. Create the private state

```sh
npm run init -- --state="$HOME/Library/Application Support/Agentic Wear/relay-state"
```

This writes `settings.json` (mode 600) with fresh pairing secrets. It refuses to overwrite an existing one. **Never share or commit this folder**: it holds the secrets and, later, your pairing.

Add these to the `bindings` object in `settings.json`:

| Name | Value |
|---|---|
| `PUBLIC_RELAY_ORIGIN` | Your tunnel address, for example `https://your-name.shares.zrok.io` |
| `FIREBASE_PROJECT_ID`, `FIREBASE_CLIENT_EMAIL`, `FIREBASE_PRIVATE_KEY` | From your Firebase service-account key (optional only when starting with `--without-push`) |

By default, the relay refuses to start for live use until all four are set, and partial Firebase settings are always rejected. **Recommended:** set up Firebase and build your own Watch app so background notifications wake your wrist automatically (you can ask your AI agent to follow [self-hosted setup](../docs/self-hosted-setup.md) and build it for you). **Optional:** if you want foreground-only sync with the prebuilt public Watch APK first, omit all three `FIREBASE_*` keys and run `node server.mjs start --without-push`.

## 3. Reserve a tunnel address

After creating a zrok account and enabling this Mac (`zrok2 enable …`):

```sh
zrok2 create name -n public YOUR_UNIQUE_NAME
```

Use the address zrok reports. Do not use a temporary share for a pairing you want to keep: the address is part of the pairing.

## 4. Run both as background services

Start the relay and the tunnel as two LaunchAgents so they come back after login. Replace `YOU` and the names below.

Relay (`~/Library/LaunchAgents/local.agentic-wear.relay.plist`): program `node /path/to/local-relay/server.mjs start --state=/Users/YOU/Library/Application Support/Agentic Wear/relay-state --port=8789`, with `KeepAlive` and `RunAtLoad` true. For foreground-only use without Firebase, include `--without-push` as a separate program argument.

Tunnel (`~/Library/LaunchAgents/local.agentic-wear.tunnel.plist`): program `/bin/bash /path/to/local-relay/tunnel/zrok-launch.sh`, with `KeepAlive` and `RunAtLoad` true, `ThrottleInterval` 60, and these environment variables:

| Name | Value |
|---|---|
| `RELAY_ZROK_NAME` | Your reserved name |
| `RELAY_ZROK_ENV_ZID` | This Mac's zrok environment id (shown by `zrok2 overview`) |
| `ZROK2_BIN` | Full path to `zrok2`, if it is not on launchd's `PATH` |

Use the launcher, not a bare `zrok2 share`. It exists because of failures seen in daily use:

- **A tunnel can die while its program keeps running.** The public address then returns the provider's error page. The launcher compares the public address with the local relay every minute and restarts the tunnel after three mismatches.
- **A reserved name can stay busy after an unclean restart.** The launcher releases the leftover share only when it belongs to this Mac and points at the local relay, and otherwise retries with a growing pause (1 to 10 minutes) instead of a tight loop.
- **Logs grow.** The launcher caps each log at 10 MiB.

## 5. Pair

Find the bootstrap secret in `settings.json` (`PAIRING_BOOTSTRAP_SECRET`) and give it to the bridge as `AGENTIC_WEAR_BOOTSTRAP_SECRET` in your private `.env.local`. Then, from the repository root:

```sh
node bridge/dist/cli.js pair --relay https://your-name.shares.zrok.io --cwd /path/to/default/project
```

Enter the code and the relay address on the Watch.

## Check it

```sh
curl https://your-name.shares.zrok.io/health
```

A working relay answers `{"ok":true,"service":"agentic-wear-relay","version":1}`. Always check the public address: a running process proves nothing.

## Back up and restore

Stop the relay first. Both destinations must be new folders.

```sh
node recovery.mjs backup  /path/to/relay-state /path/to/backup
node recovery.mjs restore /path/to/backup      /path/to/restored-state
```

The backup contains your secrets and pairing; protect it like the live state. Never copy the storage files while the relay is running, and never run two relays on one state folder.

## Limits

- zrok's free tier has traffic limits and no uptime promise. Check its current terms.
- The relay's local storage format comes from the pinned `workerd` runtime and is marked experimental upstream. Back up before changing the runtime version.
- `vendor/relay.mjs` is a bundled build of this repository's relay; `server.mjs` refuses to start if its checksum changes.
