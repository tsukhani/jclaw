// The one way a file leaves a container.
import * as fs from "node:fs";
import type { BindMountSandboxHandle } from "@ai-hero/sandcastle";

// docker cp copies a link as one, and Sandcastle would read the file it names on this machine and write that into the
// container.
export const filesOnly = <T extends BindMountSandboxHandle>(handle: T): T => ({
  ...handle,
  copyFileOut: async (from, to) => {
    await handle.copyFileOut(from, to);
    if (fs.lstatSync(to).isFile()) return;
    fs.rmSync(to, { recursive: true });
    throw new Error(`${from} is not a file in the container`);
  },
});
