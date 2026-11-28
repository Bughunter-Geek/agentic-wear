# Delivery metrics for Agentic Wear

Did a Watch message reach the agent? Did the answer make it back to the wrist? This optional service collects counts from people who choose to help answer those questions. It works with an existing Mac bridge. Sharing starts off. On Watch build 399 or later, you can turn on **Settings → Chats & alerts → Share delivery counts**. The Watch then sends counts of message attempts, host confirmations and new replies seen in an open chat. Chat text and account identifiers stay private. Turn sharing off to clear unsent counts.

The reporter runs locally with Node.js 22.13 or newer. It can count delivery events from a short window of normal use, and it can record an explicit end-to-end check by a tester or their agent. The collector uses Node’s built-in SQLite. Neither tool needs a package install, an account, or a provider credential.

## What gets counted

| Evidence | Meaning |
| --- | --- |
| Direct Mac turn marked running, queued or waiting | These are distinct outcomes reported by the direct Codex route. A queued or waiting message can still change state. In one sample the strongest observed state counts once per request. A separate counter records sends a receipt check proved never started. Browser and T3 turns without these direct-route records are outside this measure. |
| Time to a running direct turn | When matched bridge timing exists, count under 5 seconds, 5 to under 30, or 30 and above. This interval starts when the bridge receives the request. |
| Completion alert sent to the Watch | Count whether a matching Watch processing trace arrived in the same sample. A suppressed or already-handled alert can still prove Watch receipt. No trace leaves the alert unconfirmed. A relay acknowledgment, receipt or notification does not establish that a chat reply was displayed or read. |
| Tester’s two-way check | Record whether the agent actually received the outgoing message and whether an independently confirmed desktop answer appeared in the Watch chat. Each direction allows received, missing or unknown. Skip a direction that was never exercised. Optionally record whether a manual step was needed to recover. |

There is no reliable global delivery percentage in these self-selected samples. An offline Watch might produce no Mac event at all. Counts of missing replies and incomplete setup checks are especially helpful. People can report an interrupted exchange without uploading a conversation. Whether using the app feels natural still calls for feedback in a person’s own words.

## Try a check locally

Run the commands from this directory. Open a scratch chat on the Watch. Send one message, see if the agent received it, and check whether its answer appears on the wrist. If the agent answered but the Watch stayed empty, record exactly that:

```sh
node reporter.mjs prepare --agent received --watch missing </dev/null > report.json
cat report.json
```

For a short window of normal use, sample your own running Mac bridge’s stdout log. Sampling starts at the end of the file and stops at the requested time. Only the fixed counts, UTC report day, format version and a random one-batch receipt appear in the output. If nothing measurable happened, the command exits with an empty-report error.

```sh
node reporter.mjs sample /path/to/bridge.stdout.log 60 > window.json
```

To combine a completed observation window with a tester check, pipe that window into `reporter.mjs prepare` and pass `--agent`, `--watch` and optionally `--recovery needed` or `--recovery none`. Use non-overlapping windows. Preparing the same historical log twice creates two distinct samples. Reuse the original output file when retrying a submission.

## Share a report with the project

The project’s optional shared collector is live. After checking a message in each direction, review the counts locally and use the reporter’s explicit sharing command. [Tester instructions](https://agentic-wear-metrics.cleanuxlabs.workers.dev/)

## Collect and inspect reports

Start a collector and keep its database in a private directory outside the source tree. It listens on loopback. From another terminal, send only a report you have reviewed and chosen to share. Replace the file with the one you just made.

```sh
node collector.mjs serve /private/path/metrics.sqlite 8791
```

```sh
node reporter.mjs submit report.json http://127.0.0.1:8791/v1/reports --share
node collector.mjs summary /private/path/metrics.sqlite
```

The summary is available to the database owner on the host. The network endpoint only accepts reports. The collector counts a batch once even after an interrupted response or restart, rejects a receipt reused with different counts, and rejects expired reports. Submit on the report's UTC day or the following day. Receipt hashes expire after that window. Daily totals are kept for 30 UTC calendar days. Cleanup runs at startup and hourly while serving.

To host a voluntary pilot, put a TLS reverse proxy on the same machine. Forward only `POST /v1/reports`, disable request/access logging on that route, and have the proxy **overwrite** `X-Real-IP` with its observed client address. Start the collector with `--proxy` only with that configuration. Participants use your HTTPS endpoint with the same explicit `--share` command. Apply the same retention policy to any host backups.

The network operator can see connection IPs and times. The collector uses a rotating, in-memory network tag for its one-minute rate limit. Its database holds daily counts and temporary hashes for duplicate protection. It accepts a fixed list of counters and rejects text, additional fields, accounts, device or conversation IDs, audio, images, URLs and precise timings. It writes no request logs. Voluntary anonymous submissions can be inaccurate or fabricated. The pilot caps intake at 30 requests per source per minute and 5,000 distinct reports per report day. The shared hosted service uses Cloudflare Workers and D1. Its operator can read the two directions separately. [Hosted service and retention](hosted/README.md)

Run the focused tests with `node --test delivery.test.mjs`.
