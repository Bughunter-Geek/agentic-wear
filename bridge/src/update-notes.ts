import { z } from "zod";

/** Release notes from update.json, carried to the relay in one header so the Watch can show them before installing. */
const note = z.object({
  kind: z.enum(["BIG", "COOL", "POLISH"]),
  title: z.string().min(1).max(80),
  detail: z.string().min(1).max(300),
}).strict();
export const updateNotesSchema = z.array(z.object({
  build: z.number().int().positive(),
  items: z.array(note).min(1).max(12),
}).strict()).min(1).max(12);

/** Keep in sync with the relay's MAX_UPDATE_NOTES_HEADER. */
export const MAX_UPDATE_NOTES_HEADER = 12_000;

export function updateNotesHeader(notes: unknown): string | undefined {
  if (notes === undefined) return undefined;
  const header = Buffer.from(JSON.stringify(updateNotesSchema.parse(notes)), "utf8").toString("base64");
  if (header.length > MAX_UPDATE_NOTES_HEADER) throw new Error("Release notes exceed the relay limit");
  return header;
}
