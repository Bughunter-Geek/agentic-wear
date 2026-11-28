import { CLOUD_MAX_AGE_MS } from "./desktop-cloud-protocol.js";

type Status = "active" | "idle" | "error" | "notLoaded";
type Kind = "page" | "directory" | "terminal";
type Evidence = { kind: Kind; status: Status; available: boolean; observedAt: number; changedAt: number; turnId?: string };

/** A heartbeat refreshes one source; it is never a transition between two tabs.
 * Initial sidebar discovery has no transition clock. Loaded page state and
 * terminal events are stronger evidence; history text is deliberately absent.
 */
export class CloudActivity {
  private readonly sources = new Map<string, Evidence>();
  private latestChange = 0;

  observe(source: string, kind: Kind, status: Status, observedAt: number, turnId?: string): boolean {
    const previous = this.sources.get(source);
    if (previous && observedAt < previous.observedAt) return false;
    if (status === "notLoaded") {
      if (previous) this.sources.set(source, { ...previous, available: false, observedAt });
      return false;
    }
    // One observation can contain an older completed turn and a newer active
    // turn. A terminal belonging to the old turn must not override that page.
    if (kind === "terminal" && turnId && [...this.sources.values()].some(value =>
      value.kind === "page" && value.available && value.status === "active" && value.turnId &&
      value.turnId !== turnId && value.observedAt >= observedAt)) return false;
    const changed = previous !== undefined && (previous.status !== status ||
      (kind === "page" && status === "active" && turnId !== undefined && turnId !== previous.turnId));
    const changedAt = kind === "terminal" || changed || (!previous && kind === "page")
      ? observedAt : previous?.changedAt ?? 0;
    this.sources.delete(source);
    this.sources.set(source, { kind, status, available: true, observedAt, changedAt, ...(turnId ? { turnId } : {}) });
    this.latestChange = Math.max(this.latestChange, changedAt);
    while (this.sources.size > 32) this.sources.delete(this.sources.keys().next().value!);
    return changed;
  }

  status(now: number): Status {
    // Retain the evidence floor even after expiry/eviction: an old, unchanged
    // Working sidebar must not spring back when the finishing page goes away.
    const latest = [...this.sources.values()].filter(value => value.changedAt === this.latestChange);
    const rank = (kind: Kind) => kind === "terminal" ? 2 : kind === "page" ? 1 : 0;
    const strongest = Math.max(...latest.map(value => rank(value.kind)));
    const fresh = (value: Evidence) => value.available && now - value.observedAt < CLOUD_MAX_AGE_MS;
    const decisive = latest.filter(value => rank(value.kind) === strongest &&
      (this.latestChange !== 0 || fresh(value)));
    const statuses = new Set(decisive.map(value => value.status));
    if (statuses.size !== 1) return "notLoaded";
    const status = decisive[0]!.status;
    // A terminal event is sent once. Fresh agreement from a page/sidebar keeps
    // that decision available after the event expires; disagreement still needs
    // a genuine transition and cannot resurrect an old Working indicator.
    return [...this.sources.values()].some(value => value.status === status && fresh(value) &&
      value.observedAt >= this.latestChange)
      ? status : "notLoaded";
  }
}
