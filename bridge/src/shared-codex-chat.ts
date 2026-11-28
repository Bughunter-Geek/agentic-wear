import { lstat, open, readFile } from "node:fs/promises";
import { dirname, join } from "node:path";

const nativeId = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;

/** An empty, owner-only receipt enrolls exactly one ordinary Watch-created native chat. */
export async function registerSharedCodexChat(configFile: string, id: string, cwd: string): Promise<void> {
  if (!nativeId.test(id)) return;
  const directory = join(dirname(configFile), "t3-native-chats");
  const uid = process.getuid?.();
  const ownerOnly = (entry: Awaited<ReturnType<typeof lstat>>) =>
    entry.uid === uid && (Number(entry.mode) & 0o077) === 0;
  try {
    const root = await lstat(directory);
    if (!root.isDirectory() || !ownerOnly(root)) return;
    const settingsFile = join(directory, "settings.json");
    const entry = await lstat(settingsFile);
    if (!entry.isFile() || !ownerOnly(entry) || entry.size > 4096) return;
    const settings = JSON.parse(await readFile(settingsFile, "utf8"));
    if (settings?.version !== 1 || settings.workspaceRoot !== cwd ||
        typeof settings.projectId !== "string" || !nativeId.test(settings.projectId)) return;
    const project = join(directory, settings.projectId);
    const projectEntry = await lstat(project);
    if (!projectEntry.isDirectory() || !ownerOnly(projectEntry)) return;
    const receipt = await open(join(project, id), "wx", 0o600);
    await receipt.close();
  } catch (error) {
    const code = (error as NodeJS.ErrnoException).code;
    if (code !== "ENOENT" && code !== "EEXIST") throw error;
  }
}
