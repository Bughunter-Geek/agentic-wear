import { describe, expect, it, vi } from "vitest";
import { AppServerClient } from "../src/app-server-client.js";
import { parseWatchSidebarMetadata } from "../src/watch-sidebar-metadata.js";

const thread = (id: string, extra = {}) => ({ id, name: id, updatedAt: 1, status: { type: "idle" }, ...extra });
function setup(pages: unknown[]) {
  const client = new AppServerClient(new Set(), async () => {}, async () => {});
  const request = vi.fn(async () => pages.shift());
  (client as unknown as { request: typeof request }).request = request;
  return { client, request };
}
describe("Watch priority inventory", () => {
  it("fetches beyond the first page, deduplicates, and excludes delegated children", async () => {
    const f = setup([
      { data: [thread("recent"), thread("child", {parentThreadId:"recent"})], nextCursor:"older" },
      { data: [thread("recent"), thread("old-pin", { pinned:true })], nextCursor:null },
    ]);
    const sessions = await f.client.listSessions();
    expect(sessions.map(s => s.id)).toEqual(["recent", "old-pin"]);
    expect(sessions[1]?.pinned).toBe(true);
    expect(f.request).toHaveBeenLastCalledWith("thread/list", expect.objectContaining({cursor:"older",archived:false}));
  });
  it("fails instead of replacing the Watch list with an incomplete repeated page", async () => {
    const f = setup([{data:[thread("one")],nextCursor:"again"},{data:[],nextCursor:"again"}]);
    await expect(f.client.listSessions()).rejects.toThrow("existing Watch list retained");
  });
  it("keeps longer explicit titles without deriving priorities from titles", async () => {
    const title = "A complete descriptive chat title ".repeat(6).trim();
    const f = setup([{data:[thread("named",{name:title,pinned:false})],nextCursor:null}]);
    expect((await f.client.listSessions())[0]).toMatchObject({title,pinned:false});
  });
  it("reads only recorded pins and custom titles, tolerating missing or malformed metadata", () => {
    const raw = {"pinned-thread-ids":["chosen",null,2,""],"thread-titles":{titles:{chosen:"A chosen title",noise:23}}};
    const result = parseWatchSidebarMetadata(raw);
    expect([...result.pinned]).toEqual(["chosen"]);
    expect(result.titles).toEqual({chosen:"A chosen title"});
    expect(parseWatchSidebarMetadata(null).pinned.size).toBe(0);
    expect(raw["pinned-thread-ids"]).toHaveLength(4);
  });
});
