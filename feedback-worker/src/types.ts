export interface RateLimitResult {
  allowed: boolean;
  retryAfterSeconds: number;
  reason?: string;
}

export interface SqlCursorLike {
  toArray(): Record<string, unknown>[];
}

export interface DurableStorageLike {
  getAlarm(): Promise<number | null>;
  setAlarm(time: number): Promise<void>;
  sql: {
    exec(query: string, ...bindings: unknown[]): SqlCursorLike;
  };
}

export interface DurableStateLike {
  storage: DurableStorageLike;
}

export interface RateLimiterStub {
  fetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response>;
}

export interface RateLimiterNamespace {
  idFromName(name: string): unknown;
  get(id: unknown): RateLimiterStub;
}

export interface R2ObjectBodyLike {
  arrayBuffer(): Promise<ArrayBuffer>;
  httpMetadata?: { contentType?: string };
}

export interface R2BucketLike {
  delete(key: string): Promise<void>;
  put(key: string, value: Uint8Array | ArrayBuffer, options?: { httpMetadata?: { contentType?: string } }): Promise<unknown>;
  get(key: string): Promise<R2ObjectBodyLike | null>;
}

export interface KVMediaMetadata {
  contentType?: string;
}

export interface KVNamespaceLike {
  delete(key: string): Promise<void>;
  put(key: string, value: ArrayBuffer | Uint8Array, options?: { metadata?: KVMediaMetadata }): Promise<void>;
  getWithMetadata(
    key: string,
    type: "arrayBuffer",
  ): Promise<{ value: ArrayBuffer | null; metadata: KVMediaMetadata | null }>;
}

export interface WorkerEnv {
  GITHUB_TOKEN?: string;
  FEEDBACK_RATE_SECRET?: string;
  GITHUB_WEBHOOK_SECRET?: string;
  GITHUB_OWNER?: string;
  GITHUB_REPO?: string;
  FEEDBACK_PUBLIC_ORIGIN?: string;
  FEEDBACK_RATE_LIMIT: RateLimiterNamespace;
  FEEDBACK_MEDIA?: R2BucketLike;
  FEEDBACK_MEDIA_KV?: KVNamespaceLike;
}
