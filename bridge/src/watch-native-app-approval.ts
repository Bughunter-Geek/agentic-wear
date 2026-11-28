import { z } from "zod";
import type { ElicitationContract, ElicitationRecord } from "./watch-elicitation.js";

const text = (max: number) => z.string().min(1).max(max).refine(s =>
  !/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f\u202a-\u202e\u2066-\u2069]/u.test(s));
const label = text(200).refine(s => s === s.trim() && !/[\r\n\t]/u.test(s));
const metadata = z.object({
  callId: label,
  codex_approval_kind: z.literal("mcp_tool_call"),
  connector_id: z.literal("computer-use"),
  connector_name: z.literal("Computer Use"),
  tool_name: z.literal("get_app_state"),
  tool_params: z.object({ app: label }).strict(),
  tool_params_display: z.array(z.object({ name: z.literal("app"), display_name: z.literal("App"), value: label }).strict()).length(1),
  persist: z.array(z.enum(["session", "always"])).min(1).max(2),
  riskLevel: z.enum(["low", "high"]),
  subtitle: text(2000),
  "x-codex-turn-metadata": z.object({ thread_id: label, turn_id: label }).passthrough(),
}).strict();
const emptyForm = z.object({ type: z.literal("object"), properties: z.object({}).strict() }).strict();

/** Live cua_repl app-access contract, confirmed against the native desktop card.
 * Conversation access is explicit; permanent and implicit/default grants are excluded.
 */
export function exactNativeAppApproval(r: Readonly<ElicitationRecord>): { detail: string; scope: "conversation" } | null {
  if (r.provider !== "cua_repl" || r.mode !== "form" || !r.turnId || !emptyForm.safeParse(r.payload.requestedSchema).success) return null;
  const parsed = metadata.safeParse(r.payload._meta);
  if (!parsed.success) return null;
  const m = parsed.data, binding = m["x-codex-turn-metadata"];
  if (!m.persist.includes("session") || new Set(m.persist).size !== m.persist.length ||
      binding.thread_id !== r.threadId || binding.turn_id !== r.turnId) return null;
  const detail = [m.riskLevel === "high" ? "Elevated risk" : "Computer Use",
    `Allow ChatGPT to use ${m.tool_params_display[0]!.value}?`, `Application: ${m.tool_params.app}`,
    "Allow access to this app for this conversation, including later actions. This is not a one-action approval. No permanent access.",
    "Computer Use may take screenshots of this app's contents while working.", m.subtitle].join("\n\n");
  return detail.length <= 3500 ? { detail, scope: "conversation" } : null;
}

export const nativeAppApprovalContract: ElicitationContract = (r, d) =>
  exactNativeAppApproval(r) !== null && (d.action === "accept"
    ? d.content !== null && typeof d.content === "object" && !Array.isArray(d.content) && Object.keys(d.content).length === 0 &&
      d._meta?.persist === "session" && Object.keys(d._meta).length === 1
    : d.content === null && d._meta === null);
