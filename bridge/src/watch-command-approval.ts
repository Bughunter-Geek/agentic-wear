import { z } from "zod";
const text = (max: number) => z.string().min(1).max(max).refine(v => !/[\u0000-\u0008\u000b-\u001f\u007f\u202a-\u202e\u2066-\u2069]/u.test(v));
// Accept only authority we can show completely. Unknown authority extensions fail closed.
const exactCommand = z.object({
  threadId: text(128), turnId: text(128), itemId: text(128),
  approvalId: text(128).nullable().optional(), startedAtMs: z.number().int().positive(),
  command: text(1200), cwd: text(500).refine(v => v.startsWith("/")),
  reason: text(500).nullable().optional(),
  // Null/absent menus are ambiguous: never infer choices. Other advertised choices
  // may include objects, but we submit only the two explicit single-request strings.
  availableDecisions: z.array(z.unknown()).max(20).refine(v => v.includes("accept") && v.includes("decline")),
  kind: z.literal("command").optional(),
  environmentId: z.null().optional(),
  commandActions: z.array(z.unknown()).max(100).nullable().optional(),
  additionalPermissions: z.null().optional(),
  networkApprovalContext: z.null().optional(),
  proposedExecpolicyAmendment: z.null().optional(),
  proposedNetworkPolicyAmendments: z.null().optional(),
}).strict();
export const WATCH_COMMAND_APPROVAL_TTL_MS = 120_000;
export function exactWatchCommandApproval(method: string, raw: unknown, owned: boolean, activeTurn: string | undefined, now: number) {
  if (method !== "item/commandExecution/requestApproval" || !owned) return null;
  const p = exactCommand.safeParse(raw);
  if (!p.success || p.data.turnId !== activeTurn || p.data.startedAtMs > now + 5000 || now - p.data.startedAtMs >= WATCH_COMMAND_APPROVAL_TTL_MS) return null;
  return { ...p.data, expiresAt: Math.min(now, p.data.startedAtMs) + WATCH_COMMAND_APPROVAL_TTL_MS,
    detail: `Allow this command once?\nCommand:\n${p.data.command}\nDirectory:\n${p.data.cwd}\n${p.data.reason ? `Reason: ${p.data.reason}\n` : ""}Scope: this exact command in this turn only. No session or future permission.` };
}
