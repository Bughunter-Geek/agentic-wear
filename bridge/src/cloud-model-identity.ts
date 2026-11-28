/** Bind a browser label to one authenticated catalog identity without guessing through collisions. */
export function uniqueCloudModel<T extends { displayName: string; model: string }>(catalog: T[], label: string): T | undefined {
  const exact = catalog.filter(item => item.displayName === label);
  if (exact.length) return exact.length === 1 ? exact[0] : undefined;
  const normalize = (value: string) => value.toLowerCase().replace(/[^a-z0-9]/g, "");
  const key = normalize(label);
  if (!key) return undefined;
  const matches = catalog.filter(item => normalize(item.displayName) === key && normalize(item.model) === key);
  return matches.length === 1 ? matches[0] : undefined;
}
