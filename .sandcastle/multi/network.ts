// What a story's container can reach: its repository's own Docker network, whose only way out is a gateway that lets
// through that repository's hosts and holds the model credential, and the one way a container starts. README.md,
// "Folders and network"; gateway.mjs is what runs in the gateway.
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import * as fs from "node:fs";
import * as path from "node:path";
import { createBindMountSandboxProvider, type BindMountCreateOptions, type BindMountSandboxProvider, type BindMountSandboxProviderConfig } from "@ai-hero/sandcastle";
import { docker } from "@ai-hero/sandcastle/sandboxes/docker";
import { filesOnly } from "../container-files.ts";
import { ENV_FILE, FACTORY_HOME } from "../paths.ts";
import { BMAD_MOUNT } from "./bmad.ts";
import type { EnsureNetwork, Repository, SandboxFor } from "./contract.ts";
import { reasonOf } from "./folders.ts";

// Sandcastle and every docker call here inherit this: a shell that exports another platform makes Docker emulate the
// images or fail to find them.
process.env.DOCKER_DEFAULT_PLATFORM = `linux/${process.arch === "x64" ? "amd64" : process.arch}`;

// Named after the factory's home, so a factory in another one, such as a check's, never takes this one's for its own.
const PREFIX = path.basename(FACTORY_HOME).replace(/^\W+/, "");
// What it is comes before whose it is, or a repository named gateways would get the gateways' network.
export const networkOf = (name: string) => `${PREFIX}-net-${name}`;
export const gatewayOf = (name: string) => `${PREFIX}-gateway-${name}`;
// The gateways' way out. On Docker's default bridge any container could have the credential attached to its own model
// calls; only gateways join this one.
export const EGRESS_NETWORK = `${PREFIX}-gateways`;
// What the gateway is called on its repository's network, and there alone.
const GATEWAY = "factory-gateway";
const PROXY = `http://${GATEWAY}:3128`;
const NO_PROXY = `localhost,127.0.0.1,::1,${GATEWAY}`;

// It runs Node and nothing else: no shell, no package manager, no root. Pinned by digest, which Renovate moves
// (renovate.json5).
const GATEWAY_IMAGE = "gcr.io/distroless/nodejs24-debian13:nonroot@sha256:bb6b03d81066993293a10feda7250e8e1cc034035fe9b61cfceededa7c8bf04d";
const GATEWAY_CODE = path.join(import.meta.dirname, "gateway.mjs");
// --mount, since -v makes a folder of a file that is missing. The credential is a file and not a variable, which
// `docker inspect` would show.
const gatewayRun = ({ name, settings }: Repository) => [
  "--name", gatewayOf(name), "--network", EGRESS_NETWORK, "--network", `name=${networkOf(name)},alias=${GATEWAY}`, "--restart", "unless-stopped",
  "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--memory", "256m", "--pids-limit", "64",
  "--mount", `type=bind,src=${GATEWAY_CODE},dst=/gateway.mjs,readonly`, "--mount", `type=bind,src=${ENV_FILE},dst=/run/factory/credential.env,readonly`,
  "--env", `ALLOWED_HOSTS=${settings.hosts.join(" ")}`,
  GATEWAY_IMAGE, "/gateway.mjs",
];

const dockerCli = (...args: string[]) => execFileSync("docker", args, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
// Undefined for what is not there. Any other failure looks the same, and making the thing then says why.
const inspect = (...args: string[]): string | undefined => {
  try {
    return dockerCli(...args);
  } catch {
    return undefined;
  }
};

// The gateway outlives the factory, and `unless-stopped` brings it back after a crash or a restart of Docker. One the
// operator stopped is never started here: stopping it is how they pause the repository.
export const ensureNetwork: EnsureNetwork = async (repository, idle) => {
  const [network, gateway, run] = [networkOf(repository.name), gatewayOf(repository.name), gatewayRun(repository)];
  try {
    for (const [name, ...flags] of [[network, "--internal"], [EGRESS_NETWORK]]) {
      if (inspect("network", "inspect", name) === undefined) dockerCli("network", "create", ...flags, name);
    }
    const config = createHash("sha256").update(JSON.stringify(run)).update(fs.readFileSync(GATEWAY_CODE)).digest("hex").slice(0, 12);
    const [status, running] = inspect("inspect", "--type", "container", "-f", '{{.State.Status}} {{index .Config.Labels "factory.config"}}', gateway)?.split(" ") ?? [];
    // `created` is one Docker made and could not start.
    const replace = status === undefined || status === "created" || (idle && config !== running && status !== "exited");
    if (replace) {
      if (status !== undefined) dockerCli("rm", "-f", gateway);
      dockerCli("run", "-d", "--label", `factory.config=${config}`, ...run);
    } else if (status !== "running") {
      return { notReady: `its gateway is ${status}: docker start ${gateway} resumes one you stopped, and docker logs ${gateway} says why another did` };
    }
  } catch (error) {
    return { notReady: `its network is not ready: ${reasonOf(error)}` };
  }
  return {
    name: network,
    env: {
      HTTPS_PROXY: PROXY, HTTP_PROXY: PROXY, https_proxy: PROXY, http_proxy: PROXY, NO_PROXY, no_proxy: NO_PROXY,
      ANTHROPIC_BASE_URL: `http://${GATEWAY}:8080`,
      // The gateway puts the real one in its place, which never enters a container.
      ANTHROPIC_AUTH_TOKEN: "factory-gateway-injects",
    },
  };
};

// Sandcastle mounts the clone's whole .git, and git on this machine obeys its hooks, config and info/attributes. Here it
// is read-only, except what a commit writes: objects, the agent branches and their reflogs, and this container's own
// worktree directory. The base branch and the other worktrees stay out of reach.
const lockGit = (clone: string, { worktreePath, mounts }: BindMountCreateOptions): BindMountCreateOptions["mounts"] => {
  const common = path.join(clone, ".git");
  const own = path.resolve(fs.readFileSync(path.join(worktreePath, ".git"), "utf8").match(/^gitdir:\s*(.+)$/m)?.[1].trim() ?? "");
  if (path.dirname(own) !== path.join(common, "worktrees")) throw new Error(`${worktreePath} is not a worktree of ${clone}`);
  if (!mounts.some((m) => path.resolve(m.hostPath) === common)) throw new Error(`Sandcastle no longer mounts ${common}; refusing to guess`);
  const writable = [...["objects", "refs/heads/agent", "logs/refs/heads/agent"].map((dir) => path.join(common, dir)), own];
  for (const dir of writable) fs.mkdirSync(dir, { recursive: true });
  const inCommon = (dir: string) => dir === common || dir.startsWith(common + path.sep);
  return [
    // Sandcastle adds mounts of its own inside .git, some of them writable.
    ...mounts.filter((m) => !writable.includes(path.resolve(m.hostPath))).map((m) => (inCommon(path.resolve(m.hostPath)) ? { ...m, readonly: true } : m)),
    ...writable.map((dir) => ({ hostPath: dir, sandboxPath: dir, readonly: false })),
  ];
};

const CACHE = "/opt/factory-cache";

// Docker's own memory in GB, which every container shares. Undefined when it does not say.
export const dockerMemoryGb = (): number | undefined => {
  const bytes = Number(inspect("info", "--format", "{{.MemTotal}}"));
  return bytes > 0 ? bytes / 1024 ** 3 : undefined;
};

// Ends what earlier commands left running in a container, such as an agent's server or what a killed test run had
// started. The container's own processes are in session 1, and each command run in it has a session of its own.
export const END_LEFTOVERS = `of() { read -r line < "/proc/$1/stat" || return 1; set -- \${line##*) }; session=$4; } 2>/dev/null
of $$; own=$session
for dir in /proc/[0-9]*; do
  of "\${dir#/proc/}" || continue
  case "$session" in 1 | "$own") ;; *) kill -9 "\${dir#/proc/}" 2>/dev/null ;; esac
done; true`;

export const sandboxFor: SandboxFor = ({ name, folders, settings: { limits } }, image, network, bmad) => {
  const { uid, gid, home } = image.user;
  if (uid === 0) throw new Error(`${image.name} runs as root, which no container of ${name} may`);
  // docker() is built by createBindMountSandboxProvider, which keeps `create` on the object without typing it.
  const inner = docker({
    imageName: image.name,
    containerUid: uid,
    containerGid: gid,
    network: network.name,
    cpus: limits.cpus,
    memory: `${Math.round(limits.memoryGb * 1024)}m`,
    pidsLimit: 8192,
    // Images made for development often have a sudo that asks for no password.
    capDrop: ["ALL"],
    runArgs: ["--security-opt", "no-new-privileges"],
    mounts: [{ hostPath: folders.caches, sandboxPath: CACHE }, ...(bmad ? [{ hostPath: bmad, sandboxPath: BMAD_MOUNT, readonly: true }] : [])],
    env: {
      ...image.env,
      ...network.env,
      FACTORY_CACHE: CACHE,
      CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
      DISABLE_AUTOUPDATER: "1",
      // Most of .git is read-only here, so gc could only fail.
      GIT_CONFIG_COUNT: "1",
      GIT_CONFIG_KEY_0: "gc.auto",
      GIT_CONFIG_VALUE_0: "0",
    },
  }) as unknown as BindMountSandboxProvider & Pick<BindMountSandboxProviderConfig, "create">;
  if (typeof inner.create !== "function") throw new Error("Sandcastle's docker() no longer exposes create; the .git lockdown cannot apply");
  return createBindMountSandboxProvider({
    name: inner.name,
    env: inner.env,
    sandboxHomedir: home,
    create: async (options) => {
      // Sandcastle adds what .sandcastle/.env on the base branch names, with this process's value where it has none.
      const handle = await inner.create({ ...options, env: inner.env, mounts: lockGit(folders.clone, options) });
      return {
        ...filesOnly(handle),
        // docker() sets HOME to /home/agent, whoever the image's user is.
        sandboxHomedir: home,
        exec: (command, opts) => handle.exec(`export HOME='${home}'\n${command}`, opts),
      };
    },
  });
};
