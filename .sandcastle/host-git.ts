// What every git on this machine inherits from a factory, Sandcastle's own calls included. A story's container writes to
// the story's folder and to parts of the clone's .git, and git here would run commands that it left there.
import * as fs from "node:fs";
import * as path from "node:path";

// No hooks and no fsmonitor, whatever a repository's config says.
const HOST_GIT = [["core.hooksPath", "/dev/null"], ["core.fsmonitor", "false"]];
const already = Number(process.env.GIT_CONFIG_COUNT ?? 0);
HOST_GIT.forEach(([key, value], i) => {
  process.env[`GIT_CONFIG_KEY_${already + i}`] = key;
  process.env[`GIT_CONFIG_VALUE_${already + i}`] = value;
});
process.env.GIT_CONFIG_COUNT = String(already + HOST_GIT.length);

// `git status` looks for changes inside a repository nested in the folder, with that repository's settings, and Sandcastle
// runs it on every folder it closes or takes up again. Only a flag keeps it out: the folder's .gitmodules overrules a
// setting. Sandcastle takes no git from inside the clone, and this folder is outside every clone.
const GIT = path.join(import.meta.dirname, "host-git");
fs.accessSync(path.join(GIT, "git"), fs.constants.X_OK);
process.env.PATH = `${GIT}${path.delimiter}${process.env.PATH ?? ""}`;
