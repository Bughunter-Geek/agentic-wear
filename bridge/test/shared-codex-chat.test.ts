import { chmod, lstat, mkdir, mkdtemp, readdir, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { expect, it } from "vitest";
import { registerSharedCodexChat } from "../src/shared-codex-chat.js";

it("only registers the exact chat for its private, opted-in project and workspace", async () => {
  const root = await mkdtemp(join(tmpdir(), "wear-share-"));
  const id = "12345678-1234-4321-aaaa-112233445566";
  const project = "22222222-1234-4321-bbbb-112233445566";
  const settings = {version:1, projectId:project, workspaceRoot:root};
  const directory = join(root, "t3-native-chats");
  const register = (chat = id, cwd = root) => registerSharedCodexChat(join(root,"config.json"),chat,cwd);
  try {
    await register();
    expect(await readdir(root)).toEqual([]);
    await mkdir(directory,{mode:0o700});
    await writeFile(join(directory,"settings.json"),JSON.stringify(settings),{mode:0o600});
    const folder=join(directory,project);
    await symlink(root,folder);
    await register();
    expect(await readdir(root)).toEqual(["t3-native-chats"]);
    await rm(folder);
    await mkdir(folder,{mode:0o700});
    await register("../x");
    await register(id,"/other");
    expect(await readdir(folder)).toEqual([]);
    await Promise.all([register(),register()]);
    expect(await readdir(folder)).toEqual([id]);
    expect((await lstat(join(folder,id))).size).toBe(0);
    await chmod(directory,0o755);
    await register("33333333-1234-4321-bbbb-112233445566");
    expect(await readdir(folder)).toEqual([id]);
  } finally { await rm(root,{recursive:true,force:true}); }
});
