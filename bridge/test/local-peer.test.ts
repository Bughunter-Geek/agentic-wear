import { expect, it } from "vitest";
import { connectedPeerPid } from "../src/speech-socket.js";

it("requires exactly one owner of the server side of this specific connection", () => {
  const server = "p42\nf5\nn127.0.0.1:47733->127.0.0.1:57001\n";
  const other = "p7\nf8\nn127.0.0.1:57001->127.0.0.1:47733\nn127.0.0.1:47733->127.0.0.1:57002\n";
  expect(connectedPeerPid(other + server, 47733, 57001)).toBe("42");
  expect(() => connectedPeerPid(other, 47733, 57001)).toThrow();
  expect(() => connectedPeerPid(server + server.replace("p42", "p43"), 47733, 57001)).toThrow();
});
