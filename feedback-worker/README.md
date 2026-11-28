# Agentic Wear Public Feedback Worker

The optional service accepts feedback from the Watch, checks bounds/file signatures/secrets, enforces per-IP and global rate limits, and opens an issue tagged `alpha-feedback` on `Bughunter-Geek/agentic-wear`.

Public Beta 1 works without this service. A deployment that accepts media needs its own configured abuse secret, media retention settings and authenticated GitHub cleanup webhook.

## Deploy

1. Create a fine-grained GitHub personal access token with **Issues: Read and write** permission scoped only to `Bughunter-Geek/agentic-wear`.
2. Optionally bind attachment storage so screenshots and screen-recording clips attach directly to issues (set `FEEDBACK_PUBLIC_ORIGIN` to your deployed worker URL too):
   - **Cloudflare Workers KV (`FEEDBACK_MEDIA_KV`, works on the free tier without enabling R2):** `wrangler kv namespace create FEEDBACK_MEDIA_KV` and configure `kv_namespaces` with binding `FEEDBACK_MEDIA_KV`.
   - **Or Cloudflare R2 (`FEEDBACK_MEDIA`):** `wrangler r2 bucket create agentic-wear-feedback-media` and configure `r2_buckets`.
3. From `feedback-worker/`:
   - `npx wrangler secret put GITHUB_TOKEN`
   - `npx wrangler deploy`
4. Configure the authenticated issue cleanup webhook described below. The Watch checks `GET /v1/media-status` before uploading a screenshot or clip. Verify the webhook can remove media on issue edits and deletion before opening the service to testers.

## Removing a published attachment

Set `GITHUB_WEBHOOK_SECRET` with `wrangler secret put`. On the same repository, configure a GitHub webhook for Issues events using the same secret, the JSON content type, and the Worker's `/v1/github/events` URL. Removing the attachment link from its original issue or deleting the issue then removes the stored file. Attachments published before receipt tracking require manual removal of the matching key from the configured KV namespace or R2 bucket. Copies already downloaded remain with their recipients.

Set `FEEDBACK_RATE_SECRET` with `wrangler secret put` for an independent private rate-limit key. When omitted, the Worker derives the daily tags using the scoped GitHub credential. The rate limiter removes expired network tags even when feedback is idle.
