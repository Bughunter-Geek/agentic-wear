# Security policy

## Supported version

When reporting an issue, include the exact public release and companion version you used. The 2.0 preview is being prepared.

## Reporting a vulnerability

GitHub’s private vulnerability-reporting button is currently disabled for this repository. If you need to report a security problem, open a [contact request](https://github.com/Bughunter-Geek/agentic-wear/issues) saying only “I need a private way to report a security issue.” Wait for a private contact before sharing details. Please keep credentials, conversations and screenshots out of the public issue. Once the private reporting button is enabled, use **Security → Report a vulnerability** directly.

## Trust boundaries

- The Wear OS app and bridge mutually authenticate their public keys with proofs derived from the locally generated one-time code. Neither endpoint persists the peer key until its proof verifies.
- The macOS bridge stores its private key and relay credential in Keychain. Its OpenAI key stays in the local environment.
- The relay authenticates both endpoints but is not trusted with content. Payloads use P-256 ECDH, HKDF-SHA-256, and AES-256-GCM with route metadata as authenticated additional data.
- The relay operator can observe connection metadata, timing, ciphertext sizes, pair identifiers and a push registration target. Session names, prompts, transcripts and alerts stay encrypted between the paired endpoints.
- Firebase receives the target and wake routing information. Small wake messages can include the encrypted envelope.
- Live Codex and ChatGPT voice calls send microphone audio to the provider. Hosted transcription also sends recordings to its provider when selected. Ordinary cloud companion calls can write completed user speech into the chosen chat. See [Privacy](PRIVACY.md).

The bridge generates each eight-character pairing code locally. PBKDF2-HMAC-SHA-256 derives a 256-bit authenticator, and role-separated HMAC proofs bind the pairing ID plus both endpoint public keys. The relay sees the derived pairing ID and proofs, but not the code. This is a deliberately compact human-entered secret rather than a formal PAKE; keep it private during its ten-minute, one-use lifetime.

Public pairing attempts pass through per-source and per-location Cloudflare rate limits, then a single admission object with an exact relay-wide attempt budget. Only a pairing ID previously issued by the authenticated start endpoint can allocate or reach its per-pair Durable Object. The relay accepts at most 500 simultaneous pending pairings and 120 completion attempts per minute by default.

Bridge-to-watch messages expire after 24 hours and are capped at 100 per pairing. The bridge records each authenticated watch envelope in an atomic, mode-0600 replay ledger before any Codex-side effect; claims survive restarts, concurrent bridge processes, and downstream delivery failures. The ledger rejects new commands after 10,000 live claims instead of evicting replay protection. Envelopes 24 hours old or more than five minutes in the future fail closed. Watch-to-bridge audio is rejected when the bridge is offline and is never persisted by the relay.

## Approval safety

Approval controls default to alert-only. If enabled, Watch users can inspect approval details (exact command, directory, rationale, and scope) and grant or deny requests directly from the watch. Approvals are strictly bounded to threads created by or paired with that watch bridge. Unknown or stale approval IDs fail closed.

## If a paired Watch is lost

On the paired Mac, the companion’s `revoke-device` command shows the pairing it would revoke and asks for an explicit confirmation. The recommended bundled local relay implements this recovery route. The separate Cloudflare Worker source in this checkout lacks it. Revocation stops subsequent authenticated requests for that pairing. It cannot erase content already on the Watch or undo work already sent to a provider.

## Deployment checklist

- Rotate all example secrets and use a dedicated Firebase project.
- Restrict Cloudflare and Firebase administrative access with MFA.
- Keep `.env.local`, `.dev.vars`, Keychain exports, service-account JSON, signing stores, and Android `local.properties` out of Git.
- Review relay logs before enabling production sampling; application logs must never include decrypted payloads.
- Run the repository’s checks plus a secret scanner before every public push.
- Treat protocol-v1 pairing records as retired; upgrading requires an explicit fresh pairing with protocol v2.

## Availability and containment status

The 2.0 release includes mitigations for the prior security audit findings:
1. **Relay queue bounding:** Inbound bridge queue limits reject excessive bursts from an untrusted or misconfigured relay to prevent memory exhaustion.
2. **Unicode history framing:** Chat history streaming enforces chunked byte limits to prevent exceeding native messaging channel capacities.
3. **Approval authority presentation:** Full concrete authority displays with scope gating before permission grants are enabled.
