import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { createHmac } from "node:crypto";
import { publicImage } from "../src/image-privacy.ts";
import { handleFeedbackRequest } from "../src/index.ts";
import { FeedbackRateLimit, enforceLimitsFromEvents, MAX_GLOBAL_DAY, MAX_PER_IP_DAY, MAX_PER_IP_HOUR } from "../src/rate-limit.ts";
import { ValidationError, detectMediaSignature, findSensitiveContent, formatGitHubIssue, validateFeedbackPayload } from "../src/validation.ts";

const VALID_PNG = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j2XsAAAAASUVORK5CYII=", "base64");
const VALID_MP4 = new Uint8Array([0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6f, 0x6d]);

function sqliteState() {
  const db = new DatabaseSync(":memory:");
  let alarm = null;
  return { db, storage: {
    sql: { exec(query, ...bindings) { const rows = db.prepare(query).all(...bindings); return { toArray: () => rows }; } },
    getAlarm: async () => alarm,
    setAlarm: async value => { alarm = value; },
  } };
}

function createFakeEnv({ allowRate = true, withMedia = true, withKvMedia = false, withWebhook = true } = {}) {
  const media = new Map();
  const rateCalls = [];
  const state = sqliteState();
  const limiter = new FeedbackRateLimit(state);
  return {
    media, state,
    rateCalls,
    env: {
      GITHUB_TOKEN: "test-gh-token",
      GITHUB_WEBHOOK_SECRET: withWebhook ? "fixture-webhook" : undefined,
      GITHUB_OWNER: "Bughunter-Geek",
      GITHUB_REPO: "agentic-wear",
      FEEDBACK_PUBLIC_ORIGIN: "https://feedback.example.workers.dev",
      FEEDBACK_RATE_LIMIT: {
        idFromName: (name) => name,
        get: () => ({
          fetch: async (url, init) => {
            if (new URL(url).pathname === "/check") {
              rateCalls.push(JSON.parse(init.body).hashes);
              if (!allowRate) return Response.json({ allowed: false, retryAfterSeconds: 1200 });
            }
            return limiter.fetch(new Request(url, init));
          },
        }),
      },
      FEEDBACK_MEDIA: withMedia
        ? {
            delete: async key => { media.delete(key); },
            put: async (key, bytes, opts) => {
              media.set(key, { bytes, contentType: opts?.httpMetadata?.contentType });
            },
            get: async (key) => {
              const item = media.get(key);
              if (!item) return null;
              return {
                httpMetadata: { contentType: item.contentType },
                arrayBuffer: async () => item.bytes instanceof ArrayBuffer ? item.bytes : item.bytes.buffer.slice(item.bytes.byteOffset, item.bytes.byteOffset + item.bytes.byteLength),
              };
            },
          }
        : undefined,
      FEEDBACK_MEDIA_KV: withKvMedia
        ? {
            delete: async key => { media.delete(key); },
            put: async (key, bytes, opts) => {
              media.set(key, { bytes, contentType: opts?.metadata?.contentType });
            },
            getWithMetadata: async (key) => {
              const item = media.get(key);
              if (!item) return { value: null, metadata: null };
              return {
                value: item.bytes instanceof ArrayBuffer ? item.bytes : item.bytes.buffer.slice(item.bytes.byteOffset, item.bytes.byteOffset + item.bytes.byteLength),
                metadata: { contentType: item.contentType },
              };
            },
          }
        : undefined,
    },
  };
}

test("detects real PNG/JPEG/MP4 magic bytes and rejects mismatched signatures", () => {
  assert.equal(detectMediaSignature(VALID_PNG, "image/png"), "image/png");
  assert.equal(detectMediaSignature(VALID_PNG, "image/jpeg"), null);
  assert.equal(detectMediaSignature(VALID_MP4, "video/mp4"), "video/mp4");
  assert.equal(detectMediaSignature(new Uint8Array(20), "image/png"), null);
});

test("rejects secrets, personal home paths, and personal tunnel domains", () => {
  assert.ok(findSensitiveContent("See /Users/" + "realhuman/secret.txt"));
  assert.equal(findSensitiveContent("See /Users/example/project"), null);
  assert.ok(findSensitiveContent("ghp_" + "a".repeat(24)));
  assert.ok(findSensitiveContent("-----BEGIN PRIVATE KEY-----"));
  assert.ok(findSensitiveContent("https://my-private-host." + "shares.zrok.io"));
  assert.equal(findSensitiveContent("https://your-name.shares.zrok.io"), null);
  assert.throws(
    () => validateFeedbackPayload({ version: 1, source: "watch", note: "crash at /Users/" + "someone/foo", metadata: {} }),
    ValidationError,
  );
});

test("enforces hourly, daily, and global feedback rate limits", () => {
  const now = 1_800_000_000_000;
  assert.equal(enforceLimitsFromEvents([], 0, now).allowed, true);
  assert.equal(enforceLimitsFromEvents([now - 1000, now - 2000, now - 3000], 3, now).allowed, false);
  const daily = Array.from({ length: MAX_PER_IP_DAY }, (_, i) => now - (i + 2) * 3_700_000);
  assert.equal(enforceLimitsFromEvents(daily, MAX_PER_IP_DAY, now).allowed, false);
  assert.equal(enforceLimitsFromEvents([], MAX_GLOBAL_DAY, now).allowed, false);
  assert.equal(MAX_PER_IP_HOUR, 3);
});

test("formats public Watch and Chrome issues with privacy status and allowlisted metadata only", () => {
  const issue = formatGitHubIssue({
    source: "watch",
    note: "Approve button clipped on round display",
    metadata: { appVersion: "2.0 Alpha 1", buildCode: 335, privacyMasked: true, ignoredSecret: "nope" },
    mediaUrl: "https://feedback.example.workers.dev/v1/media/11111111-1111-1111-1111-111111111111.png",
    mediaMime: "image/png",
  });
  assert.equal(issue.title, "[2.0 Beta 1][Watch] Approve button clipped on round display");
  assert.deepEqual(issue.labels, ["alpha-feedback", "from-watch"]);
  assert.match(issue.body, /Privacy mode:\*\* ON/);
  assert.match(issue.body, /!\[Agentic Wear Watch capture\]/);
});

test("POST /v1/feedback stores verified media, calls GitHub Issues API, serves GET /v1/media cleanly, and enforces 429", async () => {
  const { env, rateCalls } = createFakeEnv();
  const githubPosts = [];
  const fakeFetch = async (url, init) => {
    githubPosts.push({ url, init });
    return new Response(JSON.stringify({ number: 77, html_url: "https://github.com/Bughunter-Geek/agentic-wear/issues/77" }), { status: 201 });
  };

  const form = new FormData();
  form.set("payload", JSON.stringify({ version: 1, source: "watch", note: "Layout overlaps timer", metadata: { buildCode: 335, privacyMasked: true } }));
  form.set("attachment", new File([VALID_PNG], "capture.png", { type: "image/png" }));

  const res = await handleFeedbackRequest(
    new Request("https://feedback.example.workers.dev/v1/feedback", {
      method: "POST",
      headers: { "cf-connecting-ip": "203.0.113.5" },
      body: form,
    }),
    env,
    fakeFetch,
  );
  assert.equal(res.status, 201);
  const body = await res.json();
  assert.equal(body.ok, true);
  assert.equal(body.issueNumber, 77);
  assert.equal(rateCalls.length, 1);
  assert.equal(githubPosts.length, 1);
  const postedIssue = JSON.parse(githubPosts[0].init.body);
  const mediaMatch = postedIssue.body.match(/https:\/\/feedback\.example\.workers\.dev(\/v1\/media\/[^)]+)/);
  assert.ok(mediaMatch);

  const mediaRes = await handleFeedbackRequest(new Request(`https://feedback.example.workers.dev${mediaMatch[1]}`), env, fakeFetch);
  assert.equal(mediaRes.status, 200);
  assert.equal(mediaRes.headers.get("content-type"), "image/png");
  assert.equal(mediaRes.headers.get("x-content-type-options"), "nosniff");

  const limited = createFakeEnv({ allowRate: false });
  const limitedRes = await handleFeedbackRequest(
    new Request("https://feedback.example.workers.dev/v1/feedback", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ version: 1, source: "chrome", note: "Popup note", metadata: {} }),
    }),
    limited.env,
    fakeFetch,
  );
  assert.equal(limitedRes.status, 429);
  assert.equal(limitedRes.headers.get("retry-after"), "1200");
});

test("a redirected issue submission stays unconfirmed and is never followed or repeated", async () => {
  const { env } = createFakeEnv();
  const id = crypto.randomUUID();
  let attempts = 0;
  const post = async (_url, options) => {
    assert.equal(options.redirect, "manual");
    attempts++;
    return new Response(null, { status: 307, headers: { Location: "https://example.invalid/moved" } });
  };
  for (let request = 0; request < 2; request++) {
    const result = await handleFeedbackRequest(submission(id), env, post);
    assert.equal(result.status, 409);
    assert.equal((await result.json()).uncertain, true);
  }
  assert.equal(attempts, 1);
});

test("POST /v1/feedback and GET /v1/media support Workers KV media storage when R2 is unbound", async () => {
  const { env } = createFakeEnv({ withMedia: false, withKvMedia: true });
  const githubPosts = [];
  const fakeFetch = async (url, init) => {
    githubPosts.push({ url, init });
    return new Response(JSON.stringify({ number: 88, html_url: "https://github.com/Bughunter-Geek/agentic-wear/issues/88" }), { status: 201 });
  };

  const form = new FormData();
  form.set("payload", JSON.stringify({ version: 1, source: "chrome", note: "KV clip upload check", metadata: { extensionVersion: "0.3.98" } }));
  form.set("attachment", new File([VALID_MP4], "capture.mp4", { type: "video/mp4" }));

  const res = await handleFeedbackRequest(
    new Request("https://feedback.example.workers.dev/v1/feedback", {
      method: "POST",
      headers: { "cf-connecting-ip": "198.51.100.10" },
      body: form,
    }),
    env,
    fakeFetch,
  );
  assert.equal(res.status, 201);
  const postedIssue = JSON.parse(githubPosts[0].init.body);
  const mediaMatch = postedIssue.body.match(/https:\/\/feedback\.example\.workers\.dev(\/v1\/media\/[^)]+\.mp4)/);
  assert.ok(mediaMatch);

  const mediaRes = await handleFeedbackRequest(new Request(`https://feedback.example.workers.dev${mediaMatch[1]}`), env, fakeFetch);
  assert.equal(mediaRes.status, 200);
  assert.equal(mediaRes.headers.get("content-type"), "video/mp4");
  assert.equal(mediaRes.headers.get("x-content-type-options"), "nosniff");
  assert.equal(mediaRes.headers.get("content-security-policy"), "default-src 'none'; media-src 'self'");
});

test("Durable Object preserves rolling limits and expires IP tags without another submission", async t => {
  const state = sqliteState();
  const limiter = new FeedbackRateLimit(state);
  const now = Date.now();
  const hashes = ["a", "b", "c"].map(x => x.repeat(64));
  const request = () => new Request("https://rate-limit/check", { method: "POST", body: JSON.stringify({ id: crypto.randomUUID(), hashes }) });
  for (let i = 0; i < MAX_PER_IP_HOUR; i++) assert.equal((await (await limiter.fetch(request())).json()).allowed, true);
  assert.equal((await (await limiter.fetch(request())).json()).allowed, false);
  assert.ok(await state.storage.getAlarm() > now);
  t.mock.method(Date, "now", () => now + 86_401_000);
  await limiter.alarm();
  for (const table of ["feedback_events", "feedback_attempts"]) assert.equal(state.db.prepare("SELECT count(*) n FROM " + table).get().n, 0);
});

const submitUrl = "https://feedback.example.workers.dev/v1/feedback";
function submission(id, bytes = VALID_PNG) {
  const form = new FormData();
  form.set("payload", JSON.stringify({ version: 1, source: "chrome", note: "Feedback test", metadata: {} }));
  form.set("attachment", new File([bytes], "image.png", { type: "image/png" }));
  return new Request(submitUrl, { method: "POST", headers: { "X-Feedback-Id": id }, body: form });
}

test("one submission produces one receipt, including overlapping and lost replies", async () => {
  const { env } = createFakeEnv();
  const id = crypto.randomUUID();
  let calls = 0;
  const started = Promise.withResolvers();
  const permit = Promise.withResolvers();
  const post = async () => { calls++; started.resolve(); await permit.promise; return Response.json({ number: 101 }, { status: 201 }); };
  const first = handleFeedbackRequest(submission(id), env, post);
  await started.promise;
  assert.equal((await handleFeedbackRequest(submission(id), env, post)).status, 409);
  permit.resolve();
  assert.equal((await first).status, 201);
  assert.equal((await (await handleFeedbackRequest(submission(id), env, post)).json()).issueNumber, 101);
  const lost = crypto.randomUUID();
  assert.equal((await handleFeedbackRequest(submission(lost), env, async () => { throw Error("no receipt"); })).status, 409);
  assert.equal((await handleFeedbackRequest(submission(lost), env, post)).status, 409);
  assert.equal(calls, 1);
});

test("a refused issue leaves no public media and refunds its submission slot", async () => {
  const { env, media, state } = createFakeEnv();
  const id = crypto.randomUUID();
  const reply = await handleFeedbackRequest(submission(id), env, async () => new Response(null, { status: 422 }));
  assert.equal((await reply.json()).definitive, true);
  assert.equal(media.size, 0);
  assert.equal(state.db.prepare("SELECT COUNT(*) n FROM feedback_events").get().n, 0);
  assert.equal((await handleFeedbackRequest(submission(id), env, async () => Response.json({ number: 80 }, { status: 201 }))).status, 201);
});

test("receipt repairs the original media without posting a new issue", async () => {
  const { env, media } = createFakeEnv();
  const id = crypto.randomUUID();
  const put = env.FEEDBACK_MEDIA.put;
  env.FEEDBACK_MEDIA.put = async () => { throw Error("temporarily unavailable"); };
  let posts = 0;
  const post = async () => { posts++; return Response.json({ number: 55 }, { status: 201 }); };
  assert.equal((await handleFeedbackRequest(submission(id), env, post)).status, 409);
  env.FEEDBACK_MEDIA.put = put;
  assert.equal((await handleFeedbackRequest(submission(id), env, post)).status, 201);
  assert.equal(posts, 1);
  assert.equal(media.size, 1);
});

test("authenticated issue edits withdraw only the owning attachment in R2 and KV", async () => {
  for (const r2 of [true, false]) {
    const { env, media } = createFakeEnv({ withMedia: r2, withKvMedia: !r2 });
    env.GITHUB_WEBHOOK_SECRET = "fixture-webhook";
    const id = crypto.randomUUID();
    await handleFeedbackRequest(submission(id), env, async () => Response.json({ number: 105 }, { status: 201 }));
    const [key] = media.keys();
    assert.ok(key);
    const previous = env.FEEDBACK_PUBLIC_ORIGIN + "/v1/media/" + key;
    const deliver = (number, secret = env.GITHUB_WEBHOOK_SECRET) => {
      const raw = JSON.stringify({ repository: { full_name: "Bughunter-Geek/agentic-wear" }, action: "edited", issue: { number, body: "Removed" }, changes: { body: { from: previous } } });
      return handleFeedbackRequest(new Request(env.FEEDBACK_PUBLIC_ORIGIN + "/v1/github/events", { method: "POST", body: raw,
        headers: { "x-hub-signature-256": "sha256=" + createHmac("sha256", secret).update(raw).digest("hex"), "x-github-event": "issues" } }), env);
    };
    assert.equal((await deliver(105, "different-fixture")).status, 403);
    await deliver(106);
    assert.equal(media.size, 1);
    await deliver(105);
    assert.equal((await handleFeedbackRequest(new Request(previous), env)).status, 404);
    assert.equal((await handleFeedbackRequest(submission(id), env, async () => assert.fail("unnecessary repost"))).status, 200);
    assert.equal(media.size, 0);
  }
});

test("plain PNG pixels remain byte-identical when a descriptive metadata chunk is removed", () => {
  const data = Buffer.from("Comment\0synthetic image note");
  const chunk = Buffer.alloc(data.length + 12);
  chunk.writeUInt32BE(data.length);
  chunk.write("tEXt", 4);
  data.copy(chunk, 8);
  const marked = Buffer.concat([VALID_PNG.subarray(0, 33), chunk, VALID_PNG.subarray(33)]);
  assert.deepEqual(Buffer.from(publicImage(marked, "image/png")), VALID_PNG);
  assert.equal(publicImage(VALID_PNG, "image/png").buffer, VALID_PNG.buffer);
});

test("bounded multipart and JSON reject oversized bodies without a content length or a GitHub post", async () => {
  const { env, state } = createFakeEnv();
  const visit = type => handleFeedbackRequest(new Request(submitUrl, { method: "POST", headers: { "content-type": type },
    body: new Uint8Array(type.startsWith("multipart") ? 4 * 1024 * 1024 + 65537 : 65537) }), env, async () => assert.fail("unexpected post"));
  for (const type of ["application/json", "multipart/form-data; boundary=fixture"]) {
    await assert.rejects(visit(type), error => error instanceof ValidationError && error.status === 413);
  }
  assert.equal(state.db.prepare("SELECT COUNT(*) n FROM feedback_events").get().n, 0);
});

test("JPEG rotation survives removal of the remaining EXIF and comment bytes", () => {
  const orientation = Buffer.from("4d4d002a00000008000101120003000000010006000000000000", "hex");
  const segment = (marker, data) => {
    const header = Buffer.from([255, marker, 0, 0]);
    header.writeUInt16BE(data.length + 2, 2);
    return Buffer.concat([header, data]);
  };
  const exif = Buffer.concat([Buffer.from("Exif\0\0"), orientation]);
  const start = Buffer.from([255,216]), end = Buffer.from([255,217]);
  const note = Buffer.from("fixture camera note");
  const marked = Buffer.concat([start, segment(225, Buffer.concat([exif,note])), segment(254,note), end]);
  const expected = Buffer.concat([start, segment(225,exif), end]);
  assert.deepEqual(Buffer.from(publicImage(marked, "image/jpeg")), expected);
});

test("a withdrawal racing an unfinished attachment write removes the late bytes", async () => {
  const { env, media } = createFakeEnv();
  const writing = Promise.withResolvers(), resume = Promise.withResolvers();
  const store = env.FEEDBACK_MEDIA.put;
  env.FEEDBACK_MEDIA.put = async (...args) => { writing.resolve(); await resume.promise; return store(...args); };
  const id = crypto.randomUUID();
  const sent = handleFeedbackRequest(submission(id), env, async () => Response.json({ number: 551 }, { status: 201 }));
  await writing.promise;
  const limiter = env.FEEDBACK_RATE_LIMIT.get("global");
  await limiter.fetch("https://rate-limit/withdraw", { method: "POST", body: JSON.stringify({ issue: 551, deleted: true }) });
  resume.resolve();
  assert.equal((await sent).status, 201);
  assert.equal(media.size, 0);
});

test("media status requires both attachment storage and an authenticated cleanup configuration", async () => {
  for (const withMedia of [true, false]) {
    for (const webhook of [true, false]) {
      const { env } = createFakeEnv({ withMedia, withWebhook: webhook });
      const response = await handleFeedbackRequest(new Request("https://feedback.example/v1/media-status"), env);
      assert.deepEqual(await response.json(), { acceptsMedia: withMedia && webhook });
    }
  }
});

test("a disabled attachment stays local and its submission slot remains available for text", async () => {
  for (const withMedia of [true, false]) {
    const { env, media } = createFakeEnv({ withMedia, withKvMedia: !withMedia, withWebhook: false });
    const id = crypto.randomUUID();
    let posts = 0;
    const post = async () => { posts++; return Response.json({ number: 55 }, { status: 201 }); };
    await assert.rejects(handleFeedbackRequest(submission(id), env, post), e => e instanceof ValidationError && e.status === 503);
    assert.equal(posts, 0);
    assert.equal(media.size, 0);

    const text = new Request(submitUrl, { method: "POST",
      headers: { "Content-Type": "application/json", "X-Feedback-Id": id },
      body: JSON.stringify({ version: 1, source: "watch", note: "Plain text feedback", metadata: {} }),
    });
    assert.equal((await handleFeedbackRequest(text, env, post)).status, 201);
    assert.equal(posts, 1);
    assert.equal(media.size, 0);
  }
});
