# Share an Agentic Wear delivery check

The shared intake address is `https://agentic-wear-metrics.cleanuxlabs.workers.dev/v1/reports`. An existing Beta 1 installation can use it with the reporter from the [Beta 1 source](https://github.com/Bughunter-Geek/agentic-wear/tree/v2.0.0-beta.1/delivery-metrics). Sharing is voluntary. Installing the app sends no metrics.

## Share automatically from the Watch

In builds with **Settings → Chats & alerts → Share delivery counts**, you can enable background sharing. It starts off on new installations and upgrades. Turning it off cancels future uploads and clears unsent counts. The Watch counts ordinary send attempts, positive host receipts for tracked sends, and new replies observed in foreground chat history. Queued or uncertain sends and silent chats cannot establish delivery failures. The three totals are independent. Reports are batched when a network is available and battery is sufficient. They contain the same four fields as the manual reporter. Pairing and chat identifiers stay out of the report.

## Check both directions

Open a disposable conversation, send a message from your Watch and check if it appears at the agent. Once the agent answers, check if the reply appears in that Watch chat. From the source’s `delivery-metrics` directory, prepare a report using what you observed. For example, if both arrived, run:

```sh
node reporter.mjs prepare --agent received --watch received </dev/null > report.json
cat report.json
```

Use `missing` for a confirmed miss or `unknown` for an uncertain result. Omit a direction you did not test. If you choose to share the reviewed report, run:

```sh
node reporter.mjs submit report.json https://agentic-wear-metrics.cleanuxlabs.workers.dev/v1/reports --share
```

Reuse the same file if the connection drops. Its random receipt prevents double counting. A summary prepared with `reporter.mjs sample` can be shared in the same way. Automatic bridge observations and the tester’s directional checks have separate counters.

## What the service stores

The service accepts only the released format, including the UTC report day, fixed counters and one random receipt. It stores aggregate counts and short-lived receipt hashes in a dedicated EU D1 database. Totals cover 30 UTC calendar days. An hourly cleanup removes older rows and receipts beyond the current and previous UTC day. Cloudflare recovery snapshots can retain earlier database states for the plan’s recovery window. [Cloudflare D1 recovery](https://developers.cloudflare.com/d1/reference/time-travel/)

The Worker has application logs, invocation logs and tracing disabled. Cloudflare processes connection IPs to deliver HTTPS requests. The service uses a keyed network tag that changes every minute for an approximate per-location limit of 30 attempts per minute, plus a database-wide cap of 5,000 distinct reports per report day. Summaries require the owner’s Cloudflare database access. Voluntary reports describe the people who choose to send them.

## Owner readout

Run the accompanying `summary.sql` in the Cloudflare D1 console for `agentic-wear-metrics`. The query shows received, missing and unknown counts per direction. Unexercised directions are omitted from reports. Comparing the received count with the missing count is meaningful only within the submitted checks.

The hosted Worker uses the same `protocol.mjs` validator as Beta 1. `schema.sql` installs the receipt ledger and daily totals. Configure a D1 binding called `DB`, the rate-limit binding `INTAKE_LIMIT`, a random private Worker secret `RATE_SECRET`, and an hourly cron trigger.
