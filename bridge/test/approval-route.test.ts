import { expect, it } from "vitest";
import { AppServerClient } from "../src/app-server-client.js";

it("refreshes route metadata from exact connection ownership without creating a permission request", async () => {
  const client = new AppServerClient(new Set(), async () => {}, async () => {});
  const state = client as unknown as {
    chatCaches: Map<string, unknown>; approvalTurnOwners: Map<string, string>; controlledTurnIds: Map<string, string>;
  };
  state.chatCaches.set("t", { threadId: "t", title: "Test", status: "active", messages: [] });
  expect(await client.chatSnapshot("t")).toMatchObject({ approvalRoute: "computer", messages: [] });
  state.approvalTurnOwners.set("t", "turn-1"); state.controlledTurnIds.set("t", "turn-1");
  expect(await client.chatSnapshot("t")).toMatchObject({ approvalRoute: "watch", messages: [] });
  state.controlledTurnIds.set("t", "turn-2");
  expect(await client.chatSnapshot("t")).toMatchObject({ approvalRoute: "computer", messages: [] });
});
