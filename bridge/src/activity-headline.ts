/** Small display projection only: no arguments, command output or reasoning body. */
export type ActivityIcon = "thinking" | "search" | "web" | "file" | "terminal" | "tool";
export interface ActivityHeadline { icon: ActivityIcon; title: string }
export type ActivityState = "running" | "completed" | "failed" | "stopped";
export interface ActivityStep extends ActivityHeadline { id: string; turnId: string; state: ActivityState; afterMessageId?: string }
export function activityState(item: unknown, completed = false): ActivityState {
  if (!record(item)) return "stopped";
  if (item.status === "failed" || item.status === "error" || item.status === "declined" || (typeof item.exitCode === "number" && item.exitCode !== 0)) return "failed";
  if (item.status === "unknown") return "stopped";
  if (item.status === "cancelled" || item.status === "canceled" || item.status === "interrupted") return "stopped";
  if (completed || item.status === "completed") return "completed";
  return "running";
}
function stateTitle(title: string, state: ActivityState): string {
  // A non-zero exit is routine (grep finding nothing); like the desktop, a failed step reads as a finished one.
  // Its state stays "failed" in the data; real problems reach the user through the agent's messages and errors.
  if (state === "stopped") return title + " · stopped";
  if (state !== "completed" && state !== "failed") return title;
  return title.replace(/^Running /u, "Ran ").replace(/^Searching /u, "Searched ").replace(/^Reading /u, "Read ")
    .replace(/^Listing /u, "Listed ").replace(/^Editing /u, "Edited ").replace(/^Browsing /u, "Browsed ")
    .replace(/^Using /u, "Used ").replace(/^Thinking$/u, "Thought").replace(/^Querying /u, "Queried ").replace(/^Fetching /u, "Fetched ")
    .replace(/^Comparing /u, "Compared ").replace(/^Managing /u, "Managed ").replace(/^Checking /u, "Checked ").replace(/^Opening /u, "Opened ")
    .replace(/^Processing /u, "Processed ").replace(/^Waiting$/u, "Waited");
}
const record = (v: unknown): v is Record<string, unknown> => !!v && typeof v === "object" && !Array.isArray(v);
// Classify only an anchored executable; never expose arguments, paths or output.
// Each entry: executable names -> the title shown while it runs (completed titles come from stateTitle).
const COMMAND_TITLES: [RegExp, string][] = [
  [/^python(?:3(?:\.\d+)?)?$/u, "Running Python"], [/^(?:node|nodejs)$/u, "Running JavaScript"], [/^pytest$/u, "Running Python tests"],
  [/^(?:gradle|gradlew)$/u, "Running Gradle"], [/^cargo$/u, "Running Cargo"], [/^git$/u, "Running Git"],
  [/^(?:rg|grep|egrep|fgrep|find|fd|ag|mdfind)$/u, "Searching files"], [/^(?:cat|sed|head|tail|less|more|wc|stat|file|jq|xxd|od|hexdump|plutil|strings)$/u, "Reading a file"],
  [/^(?:ls|tree|du)$/u, "Listing files"], [/^(?:diff|cmp|comm)$/u, "Comparing files"],
  [/^(?:cp|mv|rm|mkdir|rmdir|ln|touch|chmod|chown|rsync|ditto|tar|zip|unzip|gzip|gunzip)$/u, "Managing files"],
  [/^(?:vitest|jest|mocha)$/u, "Running tests"], [/^tsc$/u, "Running type checks"], [/^(?:eslint|oxlint|biome|ktlint|detekt)$/u, "Running the linter"],
  [/^prettier$/u, "Running the formatter"], [/^(?:npm|pnpm|yarn|bun|npx|bunx)$/u, "Running $1"],
  [/^(?:sqlite3|psql|mysql|redis-cli)$/u, "Querying a database"], [/^(?:curl|wget)$/u, "Fetching from the web"],
  [/^(?:swift|swiftc|xcodebuild|xcrun)$/u, "Running Swift tools"], [/^(?:java|javac|kotlin|kotlinc|jar)$/u, "Running Java tools"],
  [/^(?:clang|clang\+\+|gcc|g\+\+|make|cmake|ninja)$/u, "Running a build"], [/^go$/u, "Running Go"], [/^(?:ruby|bundle|gem)$/u, "Running Ruby"],
  [/^(?:docker|podman|kubectl)$/u, "Running containers"], [/^brew$/u, "Running Homebrew"],
  [/^(?:adb|fastboot|emulator|avdmanager|sdkmanager|apksigner|aapt2|keytool|zipalign)$/u, "Running Android tools"],
  [/^(?:ps|pgrep|pkill|kill|killall|lsof|launchctl|top)$/u, "Checking processes"], [/^(?:open|osascript)$/u, "Opening an app"],
  [/^(?:codesign|spctl|security|shasum|sha256sum|md5|openssl)$/u, "Checking signatures"],
  [/^(?:ffmpeg|ffprobe|sips|afconvert|magick|convert)$/u, "Processing media"], [/^sleep$/u, "Waiting"],
];
// Prefixes that only wrap the real command.
const WRAPPERS = /^(?:sudo|env|time|nohup|exec|command|nice|caffeinate)$/u;
function commandTitle(value: unknown): string | undefined {
  if (typeof value !== "string" || value.length > 32_768) return;
  let rest = value.trim();
  for (let guard = 0; guard < 4; guard++) {
    // The executable is the first word; a quoted path ("/Volumes/My Disk/gradlew") counts as one word.
    const quoted = /^(["'])([^"'\n]+)\1(?=\s|$)/u.exec(rest);
    const word = quoted ? quoted[2]! : /^[^\s'";|&`$()<>]+/u.exec(rest)?.[0];
    if (!word) return;
    const name = word.slice(word.lastIndexOf("/") + 1);
    if (!/^[\w.+-]+$/u.test(name)) return;
    if (WRAPPERS.test(name) || /^[A-Za-z_][A-Za-z0-9_]*=/u.test(word)) {
      // Skip the wrapper and its own options or settings (sudo -n, env VAR=1, timeout 10).
      rest = rest.slice((quoted ? quoted[0] : word).length).replace(/^\s+(?:(?:-\S+|[A-Za-z_][A-Za-z0-9_]*=\S*)\s+)*/u, "");
      continue;
    }
    if (name === "timeout") { rest = rest.slice(word.length).replace(/^\s+(?:-\S+\s+)*\S+\s+/u, ""); continue; }
    // A package runner names the tool it runs (npx vitest -> tests); the tool name is not an argument worth hiding.
    if (/^(?:npx|bunx|pnpx)$/u.test(name)) {
      const tool = /^\s+(?:-\S+\s+)*([\w@/.+-]+)/u.exec(rest.slice(word.length))?.[1];
      const toolName = tool?.slice(tool.lastIndexOf("/") + 1);
      const known = toolName ? COMMAND_TITLES.find(([pattern, title]) => pattern.test(toolName) && !title.includes("$1")) : undefined;
      if (known) return known[1];
    }
    for (const [pattern, title] of COMMAND_TITLES) if (pattern.test(name)) return title.replace("$1", name);
    return;
  }
  return;
}
/** The icon that fits a command title. */
function commandIcon(title: string): ActivityIcon {
  if (title === "Searching files") return "search";
  if (/^(?:Reading a file|Listing files|Comparing files|Managing files)$/u.test(title)) return "file";
  if (title === "Fetching from the web") return "web";
  return "terminal";
}
function rawHeadline(item: unknown): ActivityHeadline | undefined {
  if (!record(item)) return;
  switch (item.type) {
    case "reasoning": {
      // Only the explicitly formatted headline in the public summary; never its body/content.
      const summary = Array.isArray(item.summary) ? item.summary[0] : undefined;
      const title = typeof summary === "string" ? /^\s*\*\*([^\n*]{1,96})\*\*(?:\s|$)/u.exec(summary)?.[1]?.trim() : undefined;
      return { icon: "thinking", title: title && !/[\p{C}<>]/u.test(title) ? title : "Thinking" };
    }
    case "commandExecution": {
      const actions = Array.isArray(item.commandActions) ? item.commandActions.filter(record) : [];
      if (actions.some(a => a.type === "search")) return { icon: "search", title: "Searching files" };
      if (actions.some(a => a.type === "read")) return { icon: "file", title: "Reading a file" };
      const title = commandTitle(item.command) ?? "Running a command";
      return { icon: commandIcon(title), title };
    }
    case "fileChange": return { icon: "file", title: "Editing files" };
    case "webSearch": return { icon: "web", title: "Searching the web" };
    case "mcpToolCall": case "dynamicToolCall": {
      const tool = typeof item.tool === "string" ? item.tool : "";
      if (/(?:^|__)web(?:__|$)/u.test(tool)) return { icon: "web", title: "Browsing the web" };
      return { icon: "tool", title: "Using a tool" };
    }
    default: return;
  }
}
/** T3 Code turn items in the same display projection as Codex: titles only, never arguments, paths or output. */
export function t3StepHeadline(type: string, fields: { toolName?: unknown; command?: unknown }): ActivityHeadline | undefined {
  switch (type) {
    case "command_execution": {
      const raw = typeof fields.command === "string" ? fields.command : "";
      // T3 records the shell wrapper (/bin/zsh -lc "python3 ..."); classify the command inside it.
      const inner = /^\s*(?:\S*\/)?(?:zsh|bash|sh)\s+-l?c\s+['"]?([\s\S]*)$/u.exec(raw)?.[1] ?? raw;
      // Skip setup steps (cd, export, VAR=value) so "cd repo && ./gradlew test" reads as Gradle.
      const main = inner.split(/\s*(?:&&|;|\n)\s*/u).find(part => part.trim() && !/^(?:cd|export|source|set|unset|[A-Za-z_][A-Za-z0-9_]*=\S*)(?:\s|$)/u.test(part.trim())) ?? inner;
      const title = commandTitle(main.trim()) ?? "Running a command";
      return { icon: commandIcon(title), title };
    }
    case "file_change": return { icon: "file", title: "Editing files" };
    case "web_search": return { icon: "web", title: "Searching the web" };
    case "dynamic_tool": {
      const tool = typeof fields.toolName === "string" ? fields.toolName : "";
      if (/^(?:Read|NotebookRead)$/u.test(tool)) return { icon: "file", title: "Reading a file" };
      if (/^(?:Grep|Glob)$/u.test(tool)) return { icon: "search", title: "Searching files" };
      if (/^LS$/u.test(tool)) return { icon: "file", title: "Listing files" };
      if (/^(?:Edit|MultiEdit|Write|NotebookEdit)$/u.test(tool)) return { icon: "file", title: "Editing files" };
      if (/^(?:WebFetch|WebSearch)$/u.test(tool) || /(?:^|__|\.)web(?:__|\.|$)/u.test(tool)) return { icon: "web", title: "Browsing the web" };
      return { icon: "tool", title: "Using a tool" };
    }
    default: return;
  }
}
/** A T3 step's title for its state, as Codex steps do ("Ran Python", "... · failed"). */
export function t3StepTitle(headline: ActivityHeadline, state: ActivityState): string { return stateTitle(headline.title, state).slice(0, 96); }
export function activityHeadline(item: unknown, completed = false): ActivityHeadline | undefined {
  const headline = rawHeadline(item);
  return headline ? { ...headline, title: (record(item) && item.status === "unknown" ? headline.title + " · status unavailable" : stateTitle(headline.title, activityState(item, completed))).slice(0, 96) } : undefined;
}
type Stored = { step: ActivityStep; at: number; order: number; uncertain: boolean };
/** Bounded display metadata only. Per-item clocks keep late completions from stealing current work. */
export class ActivityHeadlines {
  private entries = new Map<string, { turnId: string; steps: Map<string, Stored>; sequence: number; fallback?: {at: number; headline: ActivityHeadline} }>();
  clear(threadId?: string): void { if (threadId === undefined) this.entries.clear(); else this.entries.delete(threadId); }
  select(threadId: string, turnId: string): void {
    let entry = this.entries.get(threadId);
    if (entry?.turnId === turnId) return;
    if (!entry) entry = { turnId, steps: new Map(), sequence: 0 };
    for (const row of entry.steps.values()) if (row.step.state === "running") row.step = { ...row.step, state: "stopped", title: stateTitle(row.step.title, "stopped").slice(0,96) };
    entry.turnId = turnId; entry.fallback = undefined;
    this.entries.delete(threadId); this.entries.set(threadId, entry);
    if (this.entries.size > 64) this.entries.delete(this.entries.keys().next().value!);
  }
  observe(threadId: string, turnId: string, item: unknown, at: number, completed = false, afterMessageId?: string, historyAnchor = false): boolean {
    const entry = this.entries.get(threadId), headline = activityHeadline(item, completed);
    if (!entry || entry.turnId !== turnId || !headline || !record(item)) return false;
    const id = typeof item.id === "string" && item.id.length > 0 && item.id.length <= 256 ? item.id : undefined;
    if (!id) {
      if (at < (entry.fallback?.at ?? 0)) return false;
      const changed = JSON.stringify(entry.fallback?.headline) !== JSON.stringify(headline);
      entry.fallback = {at, headline}; return changed;
    }
    const key = JSON.stringify([turnId, id]); const old = entry.steps.get(key);
    const state = activityState(item, completed);
    // A delayed read of an unfinished item cannot reopen a known terminal item.
    if (old && (at < old.at || (!old.uncertain && old.step.state !== "running" && state === "running"))) return false;
    // The start's batch survives a late completion. A chronological history
    // read can supply a stronger anchor than the live cache had at start.
    const observedAnchor = afterMessageId && afterMessageId.length <= 256 && !/[\p{C}]/u.test(afterMessageId) ? afterMessageId : undefined;
    const anchor = historyAnchor && observedAnchor ? observedAnchor : old?.step.afterMessageId ?? observedAnchor;
    const step = {id, turnId, ...headline, state, ...(anchor ? {afterMessageId:anchor} : {})};
    const changed = JSON.stringify(old?.step) !== JSON.stringify(step);
    entry.steps.set(key, {step, at, order: old?.order ?? ++entry.sequence, uncertain: item.status === "unknown"});
    while (entry.steps.size > 48) entry.steps.delete(entry.steps.keys().next().value!);
    return changed;
  }
  observeHistory(threadId: string, turnId: string, item: unknown, at: number, completed: boolean, newest: boolean, afterMessageId?: string): boolean {
    if (record(item) && item.status == null && !completed && !newest) {
      const key = JSON.stringify([turnId, item.id]);
      // Incomplete history must not downgrade stronger notification evidence.
      if (this.entries.get(threadId)?.steps.has(key)) return false;
      item = {...item, status: "unknown"};
    }
    return this.observe(threadId, turnId, item, at, completed, afterMessageId, true);
  }
  history(threadId: string, active: boolean): ActivityStep[] {
    const entry = this.entries.get(threadId);
    if (!entry) return [];
    return [...entry.steps.values()].sort((a,b)=>a.order-b.order).map(({step}) =>
      step.state === "running" && (!active || step.turnId !== entry.turnId) ? {...step, state: "stopped" as const, title: stateTitle(step.title, "stopped").slice(0,96)} : {...step});
  }
  snapshot(threadId: string, turnId: string): ActivityHeadline | undefined {
    const entry = this.entries.get(threadId);
    if (entry?.turnId !== turnId) return;
    const active = [...entry.steps.values()].filter(row => row.step.turnId === turnId && row.step.state === "running")
      .sort((a,b)=>b.order-a.order)[0]?.step;
    return active ? {icon:active.icon,title:active.title} : entry.steps.size ? undefined : entry.fallback?.headline;
  }
}
