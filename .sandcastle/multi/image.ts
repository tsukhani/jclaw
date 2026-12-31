// The image a repository's stories run in: its own dev container, built from the base branch, and the factory's layer on
// top (layer.Dockerfile). README.md, "The container", says what a devcontainer.json can ask for and what a build reaches.
import { execFile, spawn } from "node:child_process";
import { createHash } from "node:crypto";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { z } from "zod";
import { FACTORY_HOME, HERE } from "../paths.ts";
import type { EnsureImage, Image, Repository, SetUp } from "./contract.ts";
import { parseJson } from "./settings.ts";

export const TOOL = path.join(HERE, "node_modules/.bin/devcontainer");
const LAYER = path.join(import.meta.dirname, "layer.Dockerfile");
// Named after the factory's home, so a factory in another one, such as a check's, has images of its own.
const PREFIX = path.basename(FACTORY_HOME).replace(/^\W+/, "").toLowerCase();
const nameOf = (repository: string) => `${PREFIX}-${repository}-image`;

// The builds that are running, each by the process group it has of its own: the tool, when stopped, leaves the docker it
// started running, and what stops the factory's own group does not reach them.
const building = new Set<number>();
const stopBuild = (group: number) => {
  try {
    process.kill(-group, "SIGKILL");
  } catch {
    // It ended by itself.
  }
};
process.on("exit", () => building.forEach(stopBuild));
// By default a signal ends the process with no `exit`. Another handler of the same one, such as Sandcastle's, decides.
for (const signal of ["SIGHUP", "SIGINT", "SIGTERM"] as const) {
  process.on(signal, () => {
    building.forEach(stopBuild);
    if (process.listenerCount(signal) === 1) process.exit(128 + os.constants.signals[signal]);
  });
}

// Far more than a build takes, and there to end one whose download hangs.
const BUILD_MINUTES = 60;
// Standard output, or with `log` nothing: both outputs go to that file instead, and the command has a time limit.
export type Run = (file: string, args: string[], options?: { env?: NodeJS.ProcessEnv; log?: string; minutes?: number }) => Promise<string>;
export const run: Run = (file, args, { env, log, minutes = BUILD_MINUTES } = {}) =>
  new Promise((resolve, reject) => {
    if (log === undefined) {
      execFile(file, args, { env, maxBuffer: Infinity }, (error, stdout, stderr) => (error ? reject(new Error(stderr.trim() || error.message)) : resolve(stdout)));
      return;
    }
    const out = fs.openSync(log, "a");
    const command = spawn(file, args, { env, stdio: ["ignore", out, out], detached: true });
    fs.closeSync(out);
    // None when it could not be started.
    const group = command.pid;
    if (group !== undefined) building.add(group);
    let late = false;
    const limit = setTimeout(() => {
      late = true;
      stopBuild(group!);
    }, minutes * 60_000);
    command.on("error", reject).on("close", (code) => {
      clearTimeout(limit);
      building.delete(group!);
      if (code === 0) resolve("");
      else reject(new Error(late ? `its image did not build in ${minutes} minutes, and ${log} says how far it got` : `its image did not build, and ${log} says why`));
    });
  });

const refused = (why: string) => z.undefined(why).optional();
// All the factory takes from a devcontainer.json. The tool gets a file with these keys and no other, so what asks for a
// right on this machine (privileged, mounts, runArgs, capAdd, initializeCommand) is not in it.
const DevContainer = z.object({
  image: z.string().optional(),
  dockerFile: z.string().optional(),
  context: z.string().optional(),
  build: z
    .object({
      dockerfile: z.string().optional(),
      context: z.string().optional(),
      target: z.string().optional(),
      args: z.record(z.string(), z.string()).optional(),
      options: refused("would go to docker build as it is, where it could read this machine's files"),
    })
    .optional(),
  dockerComposeFile: refused("describes several containers, and a story has one"),
  features: z.record(z.string(), z.unknown()).optional(),
  overrideFeatureInstallOrder: z.array(z.string()).optional(),
  containerUser: z.string().optional(),
  remoteUser: z.string().optional(),
  containerEnv: z.record(z.string(), z.string()).optional(),
  remoteEnv: z.record(z.string(), z.string().nullable()).optional(),
});

// A devcontainer.json may hold comments and trailing commas. Each pattern skips strings, so a URL keeps its slashes.
const plainJson = (text: string) =>
  text.replace(/("(?:\\.|[^"\\])*")|\/\/.*|\/\*[^]*?\*\//g, "$1").replace(/("(?:\\.|[^"\\])*")|,(?=\s*[}\]])/g, "$1");

// `${localEnv:NAME}` would be a variable of this machine, which neither a build nor a container is given: it is empty, or
// the default it names, which can hold another.
const withoutLocal = (text: string): string => {
  const filled = text.replace(/\$\{(?:localEnv|env):[^:}]*(?::([^}]*))?\}/g, (_, other = "") => other);
  return filled === text ? text : withoutLocal(filled);
};

const git = (run: Run, repo: string, ...args: string[]) => run("/usr/bin/git", ["-C", repo, ...args]);

type Plan = { commit: string; config: z.infer<typeof DevContainer>; paths: string[]; key: string };
// What the image is built from on the base branch of the operator's checkout, as settings.ts reads the settings file. A
// story's branch is never read, so a story cannot change the container it runs in.
const planOf = async (run: Run, layer: string, { checkout, settings: { baseBranch, container } }: Repository): Promise<Plan> => {
  const commit = (await git(run, checkout, "rev-parse", "--verify", `refs/heads/${baseBranch}^{commit}`)).trim();
  const objectAt = async (file: string): Promise<string> => {
    try {
      return (await git(run, checkout, "rev-parse", "--verify", `${commit}:${file}`)).trim();
    } catch {
      throw new Error(`${file} is not committed on ${baseBranch}`);
    }
  };
  const file = `${container} on ${baseBranch}`;
  const text = plainJson(await git(run, checkout, "cat-file", "blob", await objectAt(container)));
  // Parsed first, since a variable's $ can be written as an escape, which text made from the parsed file never holds.
  const config = parseJson(DevContainer, withoutLocal(JSON.stringify(parseJson(z.unknown(), text, file, ""))), file, "");
  // From the repository's root, which is "".
  const fromRoot = (relative: string) => {
    // The tool would fill it in after this check.
    if (relative.includes("${")) throw new Error(`${file}: ${relative} holds a variable, so where it leads is not known`);
    const found = path.posix.relative("/repository", path.posix.resolve("/repository", path.posix.dirname(container), relative));
    if (/^\.\.(\/|$)/.test(found)) throw new Error(`${file}: ${relative} is outside the repository`);
    return found;
  };
  const dockerfile = config.dockerFile ?? config.build?.dockerfile;
  const context = config.dockerFile === undefined ? config.build?.context : config.context;
  const ownFeatures = Object.keys(config.features ?? {}).filter((feature) => /^\.\.?\//.test(feature));
  // The file's own folder holds the lock file.
  const paths = [".", ...(dockerfile === undefined ? [] : [dockerfile, context ?? path.posix.dirname(dockerfile)]), ...ownFeatures].map(fromRoot);
  // A Feature can install others by itself, and the tool takes a repository's own from this folder alone.
  if (ownFeatures.length > 0) paths.push(".devcontainer");
  const objects = await Promise.all(paths.map(objectAt));
  const key = createHash("sha256").update(JSON.stringify([fs.readFileSync(layer, "utf8"), container, objects])).digest("hex").slice(0, 12);
  return { commit, config, paths, key };
};

type Account = Image["user"] & { name: string };
// The user the dev container asks for, or for root the one with id 1000, which most images have. One that is not in the
// image's /etc/passwd is for the factory's layer to add.
export const accountOf = (passwd: string, wanted: string): Account => {
  const rows = passwd.split("\n").map((line) => line.split(":"));
  const [user, group] = wanted.split(":");
  const known = (id: string) => rows.find((row) => row[0] === id || row[2] === id);
  const asked = known(user);
  if (user !== "" && !asked && !/^\d+$/.test(user)) throw new Error(`its dev container has no user ${user}`);
  // As a number, since 00 is root too.
  const id = Number(asked?.[2] ?? user) === 0 ? "1000" : user;
  const found = known(id);
  if (!found) return { name: "agent", uid: Number(id), gid: Number(/^[1-9]\d*$/.test(group ?? "") ? group : id), home: "/home/agent" };
  return { name: found[0], uid: Number(found[2]), gid: Number(found[3]), home: found[5] };
};

export type Inspected = { Config: { User?: string; Env?: string[]; Labels?: Record<string, string> | null } };
const inspect = async (run: Run, image: string): Promise<Inspected | undefined> => {
  try {
    return (JSON.parse(await run("docker", ["image", "inspect", image])) as Inspected[])[0];
  } catch (error) {
    if (/no such image/i.test((error as Error).message)) return undefined;
    throw error;
  }
};

type Asked = { remoteUser?: string; containerUser?: string; containerEnv?: Record<string, string>; remoteEnv?: Record<string, string | null> };
// What the base image, its Features and the devcontainer.json ask for, in the label the tool leaves. The last one wins.
const askedOf = ({ Config }: Inspected): Asked[] => [JSON.parse(Config.Labels?.["devcontainer.metadata"] ?? "[]")].flat();

// Where Sandcastle mounts a story's worktree.
const WORKTREE = "/home/agent/workspace";
// `${containerEnv:NAME}` is the image's own variable.
const envOf = (image: Inspected): Record<string, string> => {
  const own = Object.fromEntries((image.Config.Env ?? []).map((line) => [line.slice(0, line.indexOf("=")), line.slice(line.indexOf("=") + 1)]));
  const asked = askedOf(image);
  const merged = Object.assign({}, ...asked.map((a) => a.containerEnv), ...asked.map((a) => a.remoteEnv)) as Record<string, string | null>;
  const filled = (value: string) =>
    withoutLocal(value)
      .replaceAll("${containerWorkspaceFolder}", WORKTREE)
      .replace(/\$\{containerEnv:([^:}]*)(?::([^}]*))?\}/g, (_, name, other = "") => own[name] ?? other);
  return Object.fromEntries(Object.entries(merged).flatMap(([name, value]) => (value === null ? [] : [[name, filled(value)]])));
};

const build = async (run: Run, layer: string, repository: Repository, { commit, config, paths, key }: Plan): Promise<void> => {
  const name = nameOf(repository.name);
  const own = `${name}:devcontainer`;
  const log = path.join(repository.folders.logs, "image-build.log");
  fs.rmSync(log, { force: true });
  const work = fs.mkdtempSync(path.join(fs.realpathSync(os.tmpdir()), "factory-image-"));
  // Without the rest of this process's, such as a GITHUB_TOKEN the tool would use.
  const env = { ...Object.fromEntries(Object.entries(process.env).filter(([variable]) => /^(PATH|HOME|(DOCKER|BUILDX)_.*)$/.test(variable))), TMPDIR: work };
  try {
    const files = path.join(work, "repository");
    await git(run, repository.checkout, "clone", "--quiet", "--shared", "--no-checkout", ".", files);
    await git(run, files, "checkout", "--quiet", "--detach", commit);
    const file = path.join(files, repository.settings.container);
    const lock = path.join(path.dirname(file), `${path.basename(file).startsWith(".") ? "." : ""}devcontainer-lock.json`);
    // The tool writes into its copy of a Feature's folder, links and all, and a Feature can name others in this one.
    const local = path.join(files, ".devcontainer");
    const entries = config.features && fs.existsSync(local) ? fs.readdirSync(local, { recursive: true, withFileTypes: true }) : [];
    const links = entries.filter((entry) => entry.isSymbolicLink()).map((entry) => path.join(entry.parentPath, entry.name));
    // One could make any folder of this machine what the build copies from, or any file what the tool writes.
    for (const used of [file, ...paths.map((p) => path.join(files, p)), ...links, ...(fs.lstatSync(lock, { throwIfNoEntry: false }) ? [lock] : [])]) {
      if (!fs.existsSync(used) || fs.realpathSync(used) !== used) throw new Error(`${path.relative(files, used)} on ${repository.settings.baseBranch} goes through a symbolic link`);
    }
    fs.writeFileSync(file, JSON.stringify(config));
    await run(TOOL, ["build", "--workspace-folder", files, "--config", file, "--image-name", own], { env, log });
    const made = (await inspect(run, own))!;
    const asked = askedOf(made).reverse();
    const wanted = asked.find((a) => a.remoteUser)?.remoteUser ?? asked.find((a) => a.containerUser)?.containerUser ?? made.Config.User ?? "";
    const passwd = await run("docker", ["run", "--rm", "--name", `${name}-passwd`, "--network", "none", "--entrypoint", "cat", own, "/etc/passwd"]);
    const user = accountOf(passwd, wanted);
    const args = { DEVCONTAINER: own, USER_NAME: user.name, USER_ID: user.uid, GROUP_ID: user.gid, USER_HOME: user.home };
    const nothing = path.join(work, "empty");
    fs.mkdirSync(nothing);
    await run("docker", [
      "build", "--file", layer, "--tag", name, "--label", `factory.key=${key}`, "--label", `factory.user=${JSON.stringify(user)}`,
      ...Object.entries(args).flatMap(([arg, value]) => ["--build-arg", `${arg}=${value}`]), nothing,
    ], { env, log });
  } finally {
    fs.rmSync(work, { recursive: true, force: true });
    // The finished image holds its layers.
    await run("docker", ["image", "rm", own]).catch(() => undefined);
  }
};

// Exported for its check, which stands in for Docker, the tool and the factory's layer.
export const ensureImageWith = (run: Run, layer = LAYER): EnsureImage => async (repository) => {
  const name = nameOf(repository.name);
  try {
    const plan = await planOf(run, layer, repository);
    let image = await inspect(run, name);
    if (image?.Config.Labels?.["factory.key"] !== plan.key) {
      console.log(`[factory] ${repository.name}: building its image from ${repository.settings.baseBranch} at ${plan.commit.slice(0, 8)}`);
      await build(run, layer, repository, plan);
      image = (await inspect(run, name))!;
    }
    const { uid, gid, home } = JSON.parse(image.Config.Labels!["factory.user"]) as Account;
    return { name, user: { uid, gid, home }, env: envOf(image) };
  } catch (error) {
    return { notReady: (error as Error).message };
  }
};
export const ensureImage = ensureImageWith(run);

const quoted = (text: string) => `'${text.replaceAll("'", `'\\''`)}'`;

export const setUp: SetUp = async ({ settings: { setup, limits } }, exec) => {
  const seconds = Math.ceil(limits.commandMinutes * 60);
  const started = Date.now();
  const { stdout, exitCode } = await exec(`timeout -k 10 ${seconds} sh -c ${quoted(setup)} > /tmp/setup.log 2>&1; code=$?; tail -n 40 /tmp/setup.log; exit $code`);
  // Not by 124 alone: a command that ignores TERM ends with 137, as one stopped for its memory does.
  const late = exitCode === 124 || Date.now() - started >= seconds * 1000;
  if (exitCode !== 0) throw new Error(`setup ${late ? `ran past its ${limits.commandMinutes} minutes` : `failed with exit code ${exitCode}`}:\n${stdout.trimEnd()}`);
};
