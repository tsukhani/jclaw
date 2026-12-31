// Whether the factory that wrote a lock file still runs. Both factories ask it of either's file.
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";

// The process whose number `file` holds, or undefined when that one is gone. Another program can have the number of a
// factory that was killed, but it started after that factory wrote the file.
export const runningOf = (file: string): number | undefined => {
  try {
    const pid = parseInt(fs.readFileSync(file, "utf8"), 10);
    // In English and in UTC, or the time could not be read back.
    const started = execFileSync("ps", ["-o", "lstart=", "-p", String(pid)], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"], env: { ...process.env, TZ: "UTC", LC_ALL: "C" } });
    return Date.parse(`${started.trim()} UTC`) <= fs.statSync(file).mtimeMs ? pid : undefined;
  } catch {
    // No file, no number in it, or no such process.
    return undefined;
  }
};
