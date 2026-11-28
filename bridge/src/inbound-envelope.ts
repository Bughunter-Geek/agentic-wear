import type { CryptoBox } from "./crypto-box.js";
import { ReplayGuard } from "./replay-guard.js";
import { watchPayloadSchema, type WatchPayload, type WireEnvelope } from "./schemas.js";

export async function processAuthenticatedEnvelope(
  envelope: WireEnvelope,
  crypto: Pick<CryptoBox, "decrypt">,
  replayGuard: ReplayGuard,
  handle: (payload: WatchPayload) => Promise<void>,
  handleDuplicate?: (payload: WatchPayload) => Promise<void>,
): Promise<boolean> {
  let stage = "decrypt";
  try {
  const plaintext = await crypto.decrypt(envelope);
  stage = "schema";
  const payload = watchPayloadSchema.parse(plaintext);
  stage = "replay_claim";
  if (!(await replayGuard.claim(envelope.messageId, envelope.sentAt))) {
    stage = "duplicate_receipt";
    await handleDuplicate?.(payload);
    return false;
  }
  stage = "dispatch";
  await handle(payload);
  return true;
  } catch (error) {
    const name = error instanceof Error ? error.name : "unknown";
    const code = typeof error === "object" && error !== null ? Reflect.get(error, "code") : undefined;
    console.warn(JSON.stringify({ level: "warn", message: "relay.envelope.rejected", at: Date.now(), stage,
      errorType: ["ZodError", "OperationError", "SyntaxError", "TypeError", "Error"].includes(name) ? name : "other",
      storageCode: ["EACCES", "EPERM", "ENOSPC", "ENOENT", "EIO"].includes(String(code)) ? code : null,
    }));
    throw error;
  }
}
