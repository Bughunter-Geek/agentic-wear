import { z } from "zod";

const label = z.string().trim().min(1).max(200)
  // Reject control characters so app names cannot alter the displayed scope.
  // eslint-disable-next-line no-control-regex
  .refine(value => !/[\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]/u.test(value));
const persistence = z.enum(["session", "always"]);
const candidateSchema = z.object({
  mode: z.enum(["form", "openai/form", "openaiForm"]),
  _meta: z.object({
    codex_approval_kind: z.literal("mcp_tool_call"),
    connector_id: label,
    tool_params: z.object({ app: label }),
    persist: z.union([persistence, z.array(persistence).min(1).max(2)]),
    riskLevel: z.enum(["low", "high"]).nullish(),
  }),
});

/** A display classification, never proof of provider identity or response authority.
 * Derived from the installed native approval card/parser. A real owner-delivered
 * request must still validate the provider contract before any response is enabled.
 * In particular, "session" means conversation access, not one command or one tap.
 */
export function computerUseApprovalShape(raw: unknown) {
  const parsed = candidateSchema.safeParse(raw);
  if (!parsed.success) return null;
  const meta = parsed.data._meta;
  // Deliberately narrower than the desktop UI's prefix matching: unknown variants
  // retain the generic handoff until their provider contract is reviewed.
  if (meta.connector_id !== "computer-use") return null;
  const modes = Array.isArray(meta.persist) ? meta.persist : [meta.persist];
  return {
    app: meta.tool_params.app,
    offersConversationAccess: modes.includes("session"),
    offersPersistentAccess: modes.includes("always"),
    elevatedRisk: meta.riskLevel === "high",
    canControl: false as const,
  };
}

export function computerUseHandoffDetail(raw: unknown): string | null {
  const shape = computerUseApprovalShape(raw);
  if (!shape) return null;
  return [
    `Computer use requests access to ${shape.app}.`,
    shape.offersConversationAccess ? "The request offers access for this conversation." : null,
    shape.offersPersistentAccess ? "The request offers persistent access; review that choice on your computer." : null,
    shape.elevatedRisk ? "This request is marked elevated risk." : null,
    "Open this same chat in Codex on your computer to review and answer.",
  ].filter(Boolean).join("\n");
}
