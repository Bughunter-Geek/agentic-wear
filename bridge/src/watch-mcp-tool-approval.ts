import { voiceReviewJson } from "./voice-chat-tools.js";
import type { ElicitationContract, ElicitationRecord } from "./watch-elicitation.js";

// Matched to the installed desktop's generic MCP confirmation handler. A plain
// accept carries {} with no persistence metadata; session/always are separate.
// Other form types, browser authentication and native app-access remain excluded.
export function exactMcpToolConfirmation(r: Readonly<ElicitationRecord>): string | null {
  if (r.provider !== "cua-driver" || r.mode !== "form" || !r.turnId) return null;
  const schema = r.payload.requestedSchema;
  if (!object(schema) || schema.type !== "object" || !object(schema.properties) || Object.keys(schema.properties).length ||
      Object.keys(schema).some(k => !["type", "properties"].includes(k))) return null;
  const meta = r.payload._meta;
  if (!object(meta) || meta.codex_approval_kind !== "mcp_tool_call" || !object(meta.tool_params) ||
      Object.keys(meta).some(k => !["codex_approval_kind", "persist", "tool_description", "tool_params", "tool_params_display"].includes(k))) return null;
  const scopes = meta.persist === undefined ? [] : Array.isArray(meta.persist) ? meta.persist : [meta.persist];
  if (scopes.some(v => v !== "session" && v !== "always")) return null;
  if (meta.tool_description !== undefined && typeof meta.tool_description !== "string") return null;
  if (typeof r.payload.message !== "string" || !r.payload.message.trim()) return null;
  const detail = `${r.payload.message}\n\nAllow this request once. No session or permanent grant.\n\nParameters:\n${JSON.stringify(meta.tool_params, null, 2)}`;
  // Never truncate an actionable request. Larger forms stay on the computer.
  return detail.length <= 3500 && !/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/u.test(detail) ? detail : null;
}
export const mcpToolConfirmationContract: ElicitationContract = (r, d) =>
  d._meta == null && exactMcpToolConfirmation(r) !== null && (d.action === "accept"
    ? object(d.content) && Object.keys(d.content).length === 0 : d.content === null);
function object(v: unknown): v is Record<string, unknown> { return v !== null && typeof v === "object" && !Array.isArray(v); }


// This reviewed form originates in Wear's call-scoped MCP server. The displayed JSON
// is also the immutable destination and text submitted after a one-time acceptance.
export function exactVoiceSendConfirmation(r: Readonly<ElicitationRecord>): string | null {
  if (r.provider !== "agentic_wear_voice_chats" || r.mode !== "form" || !r.turnId) return null;
  const schema = r.payload.requestedSchema;
  const message = r.payload.message;
  const prefix = "Queue this exact message?\n";
  if (!object(schema) || schema.type !== "object" || !object(schema.properties) ||
      Object.keys(schema.properties).length || Object.keys(schema).some(k => k !== "type" && k !== "properties") ||
      typeof message !== "string" || /[\p{Cf}\p{Cs}]/u.test(message) || !message.startsWith(prefix) || message.length > 3400) return null;
  try {
    const fields: unknown = JSON.parse(message.slice(prefix.length));
    if (!object(fields) || Object.keys(fields).length !== 3 ||
        ![fields.destinationId, fields.destinationTitle, fields.message].every(v => typeof v === "string" && v.trim()) ||
        voiceReviewJson(fields) !== message.slice(prefix.length)) return null;
    return message;
  } catch { return null; }
}
export const voiceSendConfirmationContract: ElicitationContract = (r, d) =>
  d._meta == null && exactVoiceSendConfirmation(r) !== null && (d.action === "accept"
    ? object(d.content) && Object.keys(d.content).length === 0 : d.content === null);
