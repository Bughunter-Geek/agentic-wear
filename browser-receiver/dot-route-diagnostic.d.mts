/** Type declaration for the existing JavaScript diagnostic validator, used by bridge tests. */
export function validDotRouteDiagnostic(
  raw: unknown,
  manifest: { content_scripts?: Array<{ js?: string[]; matches?: string[] }> },
  now?: number,
): boolean;
