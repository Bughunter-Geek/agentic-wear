import { z } from "zod";

const label = z.string().trim().min(1).max(128);
const time = z.number().int().nonnegative();
export const cloudEffortChoiceSchema = z.object({
  value: z.string().min(1).max(64).regex(/^[a-z0-9_.:-]+$/u),
  label: label.max(64), index: z.number().int().min(0).max(9),
}).strict();
export const cloudPickerScopeSchema = z.object({
  threadId: z.string().min(1).max(128), host: z.literal("chatgpt.com"),
  // The browser UI does not expose the serving provider. Never substitute a local catalog.
  provider: z.null(), sourceId: z.string().uuid(), model: label,
}).strict();
export const cloudCapabilityRefSchema = z.object({
  revision: z.string().min(1).max(128), scope: cloudPickerScopeSchema,
}).strict();
export const browserPickerSchema = z.object({
  revision: z.string().min(1).max(128), model: label,
  modelsObservedAt: time, effortsObservedAt: time,
  modelsComplete: z.boolean(), effortsComplete: z.boolean(),
  efforts: z.array(cloudEffortChoiceSchema).max(10),
}).strict();
export const cloudCapabilitiesSchema = cloudCapabilityRefSchema.extend({
  observedAt: time,
  modelsObservedAt: time, effortsObservedAt: time,
  modelsComplete: z.boolean(), effortsComplete: z.boolean(),
  fastModels: z.array(label).max(24).optional(),
  models: z.array(label).max(24), efforts: z.array(cloudEffortChoiceSchema).max(10),
  modelEfforts: z.array(z.object({ model: label, values: z.array(z.string().regex(/^[a-z0-9_.:-]{1,64}$/u)).max(10) }).strict()).max(24).optional(),
}).strict();
export const cloudSelectionRequestSchema = z.object({
  capability: cloudCapabilityRefSchema,
  model: label.optional(), effort: cloudEffortChoiceSchema.optional(),
}).strict().refine(value => value.model !== undefined || value.effort !== undefined, "An explicit selection is required");
export type CloudCapabilities = z.infer<typeof cloudCapabilitiesSchema>;
export type CloudSelectionRequest = z.infer<typeof cloudSelectionRequestSchema>;
export const CLOUD_PICKER_MAX_AGE_MS = 60_000;
/** Canonical display of a backend-advertised effort; values remain unchanged on the wire. */
export function cloudEffortLabel(value: string): string {
  const labels: Record<string,string> = { none:"None", minimal:"Minimal", low:"Low", medium:"Medium", high:"High", xhigh:"Extra High", max:"Max", ultra:"Ultra" };
  return labels[value] ?? value;
}


/** Validation never edits the request. An index is only a checked browser adapter detail. */
export function validateCloudSelection(threadId: string, request: CloudSelectionRequest,
  capabilities: CloudCapabilities | undefined, now = Date.now()): { model: string; effortIndex?: number; effortLabel?: string; effortValue?: string } {
  const fail = (reason: string): never => { throw new Error(`${reason} Nothing was sent. Your Watch draft and requested settings are kept.`); };
  if (!capabilities || request.capability.scope.threadId !== threadId || capabilities.scope.threadId !== threadId)
    return fail("This chat has no matching picker observation. Refresh its model settings.");
  const sameScope = (Object.keys(capabilities.scope) as (keyof CloudCapabilities["scope"])[])
    .every(key => request.capability.scope[key] === capabilities.scope[key]);
  if (!sameScope || request.capability.revision !== capabilities.revision)
    return fail("This chat's model choices changed. Review and select the requested settings again.");
  const fresh = (at: number) => at > 0 && at <= now + 5_000 && now - at < CLOUD_PICKER_MAX_AGE_MS;
  const model = request.model ?? request.capability.scope.model;
  if (!fresh(capabilities.modelsObservedAt)) return fail("This chat's model observation is stale. Refresh its picker.");
  if (!capabilities.models.includes(model)) return fail(`The browser has not advertised ${model} for this chat.`);
  if (!request.effort) return { model };
  if (!fresh(capabilities.effortsObservedAt)) return fail("This chat's reasoning observation is stale. Refresh its picker.");
  const available = capabilities.modelEfforts?.find(item => item.model === model);
  if (!available && model !== capabilities.scope.model) return fail(`Reasoning choices for ${model} have not been observed. Select that model in the browser and refresh.`);
  const choices = available ? available.values.map((value,index)=>({value,label:cloudEffortLabel(value),index})) : capabilities.efforts;
  const effort = choices.find(value => value.value === request.effort!.value && value.label === request.effort!.label);
  if (!effort || effort.index !== request.effort.index) return fail(`The browser has not advertised the requested ${request.effort.label} reasoning choice for ${model}.`);
  return { model, effortIndex: effort.index, effortLabel: effort.label, effortValue: effort.value };
}
