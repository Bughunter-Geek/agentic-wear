import type { ChatSnapshot } from "./app-server-client.js";

type View = { version: 1; kind: "live.task"; callId: string; phase: string;
  detail: string; approvalId?: string; approvalDetail?: string; approvalScope?: "conversation"; canControl: boolean };
type State = { sequence: number; signature: string; shown: boolean };

/** Presentation only. Decisions still use the existing authenticated approval.respond path. */
export class LiveApprovalView {
  private readonly calls = new Map<string, State>();

  forget(callId: string): void { this.calls.delete(callId); }

  project(callId: string, snapshot: ChatSnapshot, sequence: number, refresh = false): View | null {
    const prior = this.calls.get(callId);
    if (prior && sequence <= prior.sequence) return null;
    const permission = snapshot.messages.findLast(message => message.kind === "permission" &&
      !message.resolved && Boolean(message.approvalId));
    let view: View | null = null;
    if (permission) {
      const pending = permission.approvalState === "pending";
      view = { version: 1, kind: "live.task", callId, phase: "approval",
        detail: pending ? "Permission requested" : "Review permission status in the task",
        approvalId: permission.approvalId!, approvalDetail: permission.text,
        ...(permission.approvalScope ? { approvalScope: permission.approvalScope } : {}),
        canControl: pending && permission.canControl === true };
    } else if (prior?.shown) {
      // Legacy Watch UI clears on interrupted. This dismisses a vanished card;
      // it does not assert that a grant or the requested action succeeded.
      view = { version: 1, kind: "live.task", callId, phase: "interrupted",
        detail: "Permission is no longer pending. Open the task for its current status.", canControl: false };
    }
    const signature = JSON.stringify(view);
    this.calls.set(callId, { sequence, signature, shown: Boolean(permission) || prior?.shown === true });
    while (this.calls.size > 8) this.calls.delete(this.calls.keys().next().value!);
    return view && (refresh || signature !== prior?.signature) ? view : null;
  }
}
