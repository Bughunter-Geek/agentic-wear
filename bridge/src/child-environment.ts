const COMMON_KEYS = ["HOME", "USER", "LOGNAME", "PATH", "TMPDIR", "TMP", "TEMP", "LANG", "LC_ALL", "LC_CTYPE", "TZ"] as const;

/**
 * Windows programs, PowerShell and Node itself fail without these (for example, no SystemRoot
 * means no Winsock and no crypto provider). They name system locations, not user secrets.
 */
const WINDOWS_KEYS = [
  "SystemRoot", "windir", "SystemDrive", "ComSpec", "PATHEXT", "PSModulePath",
  "USERPROFILE", "USERNAME", "USERDOMAIN", "HOMEDRIVE", "HOMEPATH", "APPDATA", "LOCALAPPDATA",
  "ProgramData", "ProgramFiles", "ProgramFiles(x86)", "ProgramW6432", "CommonProgramFiles",
  "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE", "OS",
] as const;

/** Child programs receive the OS and application settings used by their role. */
export function childEnvironment(additional: readonly string[] = [], source = process.env,
  platform: NodeJS.Platform = process.platform): NodeJS.ProcessEnv {
  const result: NodeJS.ProcessEnv = {};
  const keys = platform === "win32" ? [...COMMON_KEYS, ...WINDOWS_KEYS, ...additional] : [...COMMON_KEYS, ...additional];
  for (const key of keys) {
    const value = source[key];
    if (value !== undefined) result[key] = value;
  }
  return result;
}
