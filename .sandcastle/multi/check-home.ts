// The first import of every check here. paths.ts reads FACTORY_HOME as it loads, and without one it takes the folder of
// the factory that is running.
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";

export const HOME = fs.mkdtempSync(path.join(os.tmpdir(), "factory-check-"));
process.env.FACTORY_HOME = HOME;
process.on("exit", () => fs.rmSync(HOME, { recursive: true, force: true }));
