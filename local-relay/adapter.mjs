import relay from './vendor/relay.mjs';
import { DurableObject } from 'cloudflare:workers';
export { PairAdmission } from './vendor/relay.mjs';
export { PairRelay } from './vendor/relay.mjs';

// The hosted rate-limit bindings are the only platform service that needs an
// adapter. Persist the budget across process restarts. A single-user installation
// shares one conservative 8-attempt/minute budget: untrusted forwarding headers
// cannot create new buckets or defeat it. Normal paired requests bypass it.
export class PairRateLimit extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec('CREATE TABLE IF NOT EXISTS attempts (at INTEGER NOT NULL)');
  }

  attempt() {
    const now = Date.now();
    return this.ctx.storage.transactionSync(() => {
      this.sql.exec('DELETE FROM attempts WHERE at <= ?', now - 60_000);
      const { count } = this.sql.exec('SELECT COUNT(*) AS count FROM attempts').one();
      if (count >= 8) return { success: false };
      this.sql.exec('INSERT INTO attempts (at) VALUES (?)', now);
      return { success: true };
    });
  }
}

export default {
  async fetch(request, env, ctx) {
    // TLS terminates at the tunnel. Generated download URLs must use our
    // configured HTTPS origin, never a client-controlled forwarding header or
    // the plain HTTP loopback connection used by the tunnel agent.
    if (env.PUBLIC_RELAY_ORIGIN) {
      const incoming = new URL(request.url);
      const publicUrl = new URL(env.PUBLIC_RELAY_ORIGIN);
      publicUrl.pathname = incoming.pathname;
      publicUrl.search = incoming.search;
      request = new Request(publicUrl, request);
    }
    // Both original limits map to the same persistent eight-attempt ceiling.
    // The second binding only reports that already-consumed decision; there is
    // no second state increment. PairAdmission retains its separate global cap.
    let admitted = false;
    const runtimeEnv = {
      ...env,
      PAIR_SOURCE_RATE_LIMITER: {
        async limit() {
          const result = await env.LOCAL_PAIR_RATE.getByName('personal-v1').attempt();
          admitted = result.success;
          return result;
        },
      },
      PAIR_LOCATION_RATE_LIMITER: { async limit() { return { success: admitted }; } },
    };
    return relay.fetch(request, runtimeEnv, ctx);
  },
};
