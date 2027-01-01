// What network.ts asks of Docker, with a stand-in for its command. isolation-check.ts shows that Docker then keeps two
// repositories apart.
import { HOME } from "./check-home.ts";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import * as fs from "node:fs";
import * as path from "node:path";
import { beforeEach, test } from "node:test";
import type { BindMountSandboxHandle, BindMountSandboxProvider, BindMountSandboxProviderConfig } from "@ai-hero/sandcastle";
import type { Image, Network, Repository } from "./contract.ts";
import { openRepository } from "./folders.ts";
import { EGRESS_NETWORK, END_LEFTOVERS, dockerMemoryGb, ensureNetwork, gatewayOf, networkOf, sandboxFor } from "./network.ts";
import { ENV_FILE } from "../paths.ts";

// It keeps each network and gateway as a file, whose text is what `docker inspect` prints of a gateway, and logs every
// command but an inspect. A file `down` holds the error of a Docker that does not answer. Asked about Docker itself, it
// gives the field a template names, and as Docker does an empty line and an error for one there is not.
const DOCKER = path.join(HOME, "docker");
fs.mkdirSync(path.join(DOCKER, "bin"), { recursive: true });
fs.writeFileSync(path.join(DOCKER, "bin/docker"), `#!/bin/sh
cd '${DOCKER}'
[ -f down ] && { cat down >&2; exit 1; }
for last; do :; done
case "$1 $2" in
  "network inspect") exec cat "net-$last" ;;
  "inspect "*) exec cat "$last" ;;
  "image inspect") echo 1000; exit ;;
  "info --format") case "$3" in "{{.MemTotal}}") echo 17179869184; exit ;; *) echo; exit 1 ;; esac ;;
  "network create") touch "net-$last" ;;
  "rm "*) rm -f "$last" ;;
  "cp "*) case "$2" in *:/link) ln -s /etc/hosts "$3" ;; *:/folder) mkdir -p "$3/in" ;; *) echo text > "$3" ;; esac ;;
  "run "*) [ "$3" = --label ] && printf 'running %s\\n' "\${4#factory.config=}" > "$6" ;;
esac
printf '%s\\n' "$*" >> log
`, { mode: 0o755 });
process.env.PATH = `${DOCKER}/bin:${process.env.PATH}`;
const asked = () => {
  const log = path.join(DOCKER, "log");
  const lines = fs.existsSync(log) ? fs.readFileSync(log, "utf8").trim().split("\n") : [];
  fs.rmSync(log, { force: true });
  return lines;
};
beforeEach(() => {
  for (const file of fs.readdirSync(DOCKER)) if (file !== "bin") fs.rmSync(path.join(DOCKER, file));
});

const repository = (name: string, hosts: string[]): Repository => {
  const checkout = newRepo(name);
  commit(checkout, "main", { "code.txt": name });
  const opened = openRepository({
    name,
    checkout,
    settings: {
      baseBranch: "main", container: ".devcontainer/devcontainer.json", setup: "true", check: "true", tests: [{ name: "tests", run: "true", reports: "junit.xml" }],
      sensitivePaths: [], hosts, limits: { memoryGb: 1.5, cpus: 2, commandMinutes: 1 }, tickets: { source: "jira", project: "LF" },
    },
  });
  assert.ok(!("notReady" in opened), JSON.stringify(opened));
  return opened;
};
const one = repository("one", ["one.example.com", ".cdn.example.com"]);
const two = repository("two", ["two.example.com"]);
const gateway = gatewayOf("one");
const stateOf = (name: string) => fs.readFileSync(path.join(DOCKER, name), "utf8").trim();
const setState = (state: string) => fs.writeFileSync(path.join(DOCKER, gateway), `${state}\n`);
const env = {
  HTTPS_PROXY: "http://factory-gateway:3128", HTTP_PROXY: "http://factory-gateway:3128", https_proxy: "http://factory-gateway:3128", http_proxy: "http://factory-gateway:3128",
  NO_PROXY: "localhost,127.0.0.1,::1,factory-gateway", no_proxy: "localhost,127.0.0.1,::1,factory-gateway",
  ANTHROPIC_BASE_URL: "http://factory-gateway:8080", ANTHROPIC_AUTH_TOKEN: "factory-gateway-injects",
};

test("Docker's names carry the factory's home, and no two of them are equal", () => {
  const home = path.basename(HOME);
  assert.deepEqual([networkOf("one"), gatewayOf("one"), EGRESS_NETWORK], [`${home}-net-one`, `${home}-gateway-one`, `${home}-gateways`]);
  const names = ["a", "a-gateway", "net-a", "gateway-a", "gateways", "egress"].flatMap((name) => [networkOf(name), gatewayOf(name)]);
  assert.equal(new Set([...names, EGRESS_NETWORK]).size, 13);
});

test("a repository gets an internal network and a gateway of its own, which holds its hosts and no other's", async () => {
  assert.deepEqual(await ensureNetwork(one, true), { name: networkOf("one"), env });
  const [inner, outer, run, ...rest] = asked();
  assert.deepEqual([inner, outer, rest], [`network create --internal ${networkOf("one")}`, `network create ${EGRESS_NETWORK}`, []]);
  assert.match(run, new RegExp(`^run -d --label factory\\.config=[0-9a-f]{12} --name ${gateway} --network ${EGRESS_NETWORK} --network name=${networkOf("one")},alias=factory-gateway --restart unless-stopped --read-only --cap-drop ALL --security-opt no-new-privileges `));
  assert.ok(run.includes(` --mount type=bind,src=${ENV_FILE},dst=/run/factory/credential.env,readonly --env ALLOWED_HOSTS=one.example.com .cdn.example.com gcr.io/distroless/`), run);

  assert.deepEqual(await ensureNetwork(two, true), { name: networkOf("two"), env });
  const second = asked();
  assert.equal(second[0], `network create --internal ${networkOf("two")}`);
  assert.ok(second.length === 2 && second[1].includes(" --env ALLOWED_HOSTS=two.example.com gcr.io/distroless/"), second.join("\n"));

  await ensureNetwork(one, true);
  assert.deepEqual(asked(), []);
});

test("a gateway whose hosts changed is replaced once the repository is idle, and not before", async () => {
  await ensureNetwork(one, true);
  const before = stateOf(gateway);
  asked();
  const changed = { ...one, settings: { ...one.settings, hosts: ["new.example.com"] } };
  assert.deepEqual(await ensureNetwork(changed, false), { name: networkOf("one"), env });
  assert.deepEqual([asked(), stateOf(gateway)], [[], before]);
  assert.deepEqual(await ensureNetwork(changed, true), { name: networkOf("one"), env });
  const [removed, run] = asked();
  assert.equal(removed, `rm -f ${gateway}`);
  assert.ok(run.includes(" --env ALLOWED_HOSTS=new.example.com gcr.io/"), run);
  assert.notEqual(stateOf(gateway), before);
});

test("a gateway that is not running holds its repository back, and one the operator stopped is left stopped", async () => {
  const notReady = (status: string) => ({ notReady: `its gateway is ${status}: docker start ${gateway} resumes one you stopped, and docker logs ${gateway} says why another did` });
  await ensureNetwork(one, true);
  const config = stateOf(gateway).split(" ")[1];
  asked();
  for (const state of ["exited", "restarting"]) {
    setState(`${state} ${config}`);
    assert.deepEqual(await ensureNetwork(one, true), notReady(state));
  }
  setState("exited old");
  assert.deepEqual([await ensureNetwork(one, true), asked()], [notReady("exited"), []]);
  assert.deepEqual(await ensureNetwork(two, true), { name: networkOf("two"), env });
  // What the operator put right, and one Docker made but could not start, is tried again.
  asked();
  for (const state of ["restarting old", `created ${config}`]) {
    setState(state);
    assert.deepEqual(await ensureNetwork(one, true), { name: networkOf("one"), env });
    assert.deepEqual([asked().map((line) => line.split(" ")[0]), stateOf(gateway)], [["rm", "run"], `running ${config}`]);
  }
});

test("a Docker that does not answer is a reason, not an error", async () => {
  fs.writeFileSync(path.join(DOCKER, "down"), "Cannot connect to the Docker daemon.\n");
  assert.deepEqual(await ensureNetwork(one, true), { notReady: "its network is not ready: Cannot connect to the Docker daemon." });
});

test("Docker's memory is the total it reports, in GB, and not known when it does not answer", () => {
  assert.equal(dockerMemoryGb(), 16);
  fs.writeFileSync(path.join(DOCKER, "down"), "Cannot connect to the Docker daemon.\n");
  assert.equal(dockerMemoryGb(), undefined);
});

// On processes of this machine, and a folder in place of Linux's /proc that names no others. isolation-check.ts runs the
// same script in a container.
test("what earlier commands left running is ended, even what ignores a request to end, and the container's own processes and the command's go on", async () => {
  const proc = path.join(HOME, "proc");
  const stat = (pid: number | string, name: string, session: number) => `${pid} (${name}) S 1 ${pid} ${session} 0 -1`;
  const started = async (name: string, session: number) => {
    const child = spawn("/bin/sh", ["-c", "trap '' TERM; echo ready; read -r line; exit 0"], { stdio: ["pipe", "pipe", "ignore"] });
    const ended = once(child, "exit");
    await once(child.stdout, "data");
    fs.mkdirSync(path.join(proc, String(child.pid)), { recursive: true });
    fs.writeFileSync(path.join(proc, String(child.pid), "stat"), `${stat(child.pid!, name, session)}\n`);
    return { child, ended };
  };
  // A name can hold what ends one in that file.
  const all = await Promise.all([started("sleep", 40), started("a) b", 41), started("tini", 1), started("sh", 77)]);
  const itself = `mkdir "${proc}/$$"; echo "${stat("$$", "sh", 77)}" > "${proc}/$$/stat"`;
  const { stdout } = spawnSync("/bin/sh", ["-c", `${itself}\n${END_LEFTOVERS.replaceAll("/proc", proc)}\necho goes on`], { encoding: "utf8" });
  assert.equal(stdout, "goes on\n");
  // One that was not ended now ends by itself.
  for (const { child } of all) child.stdin.end();
  assert.deepEqual(await Promise.all(all.map(({ ended }) => ended)), [[null, "SIGKILL"], [null, "SIGKILL"], [0, null], [0, null]]);
});

const image: Image = { name: "check:local", user: { uid: 1000, gid: 1000, home: "/home/node" }, env: { FROM_IMAGE: "yes", HTTPS_PROXY: "http://elsewhere:1" } };
const network: Network = { name: networkOf("one"), env };
type Creates = BindMountSandboxProvider & Pick<BindMountSandboxProviderConfig, "create">;
// Sandcastle reads what comes out, and writes that back into the container.
const copiesOnlyFiles = async (handle: BindMountSandboxHandle) => {
  const out = path.join(HOME, "out");
  await handle.copyFileOut("/file", out);
  assert.equal(fs.readFileSync(out, "utf8"), "text\n");
  fs.rmSync(out);
  for (const other of ["/link", "/folder"]) {
    await assert.rejects(handle.copyFileOut(other, out), { message: `${other} is not a file in the container` });
    assert.deepEqual([fs.lstatSync(out, { throwIfNoEntry: false }), fs.existsSync("/etc/hosts")], [undefined, true]);
  }
};

test("a container never runs as root", () => {
  assert.throws(() => sandboxFor(one, { ...image, user: { uid: 0, gid: 0, home: "/root" } }, network), { message: "check:local runs as root, which no container of one may" });
});

test("a container starts with the repository's limits, cache and network, and may write to .git only what a commit does", async () => {
  const git = path.join(one.folders.clone, ".git");
  const worktreePath = path.join(one.folders.clone, ".sandcastle/worktrees/agent-one-T-1");
  gitIn(one.folders.clone, "worktree", "add", "--quiet", "-b", "agent/one-T-1", worktreePath);
  const provider = sandboxFor(one, image, network) as Creates;
  assert.deepEqual([provider.env.HTTPS_PROXY, provider.env.FROM_IMAGE, provider.env.FACTORY_CACHE], [env.HTTPS_PROXY, "yes", "/opt/factory-cache"]);
  // Sandcastle's own, one of them writable inside .git.
  const mounts = [{ hostPath: worktreePath, sandboxPath: "/home/agent/workspace" }, { hostPath: git, sandboxPath: git }, { hostPath: `${git}/worktrees`, sandboxPath: `${git}/worktrees`, readonly: false }];
  // As Sandcastle does with a .sandcastle/.env that the base branch holds.
  const handle = await provider.create({ worktreePath, hostRepoPath: one.folders.clone, mounts, env: { FROM_THIS_MACHINE: "a", ...provider.env } });
  assert.equal(handle.sandboxHomedir, "/home/node");
  const run = asked().find((line) => line.startsWith("run ")) ?? "";
  assert.deepEqual([...run.matchAll(/ -e (\w+)/g)].map((m) => m[1]).sort(), ["HOME", ...Object.keys(provider.env)].sort());
  assert.deepEqual([...run.matchAll(/ -v (\S+)/g)].map((m) => m[1]).sort(), [
    `${worktreePath}:/home/agent/workspace:z`, `${git}:${git}:ro,z`, `${git}/worktrees:${git}/worktrees:ro,z`,
    ...["objects", "refs/heads/agent", "logs/refs/heads/agent", "worktrees/agent-one-T-1"].map((dir) => `${git}/${dir}:${git}/${dir}:z`),
    `${one.folders.caches}:/opt/factory-cache:z`,
  ].sort());
  assert.ok(run.endsWith(` --user 1000:1000 --network ${networkOf("one")} --cap-drop ALL --cpus 2 --memory 1536m --memory-swap 1536m --pids-limit 8192 --security-opt no-new-privileges check:local`), run);

  await copiesOnlyFiles(handle);
  await handle.close();
});

test("a story that BMAD builds has the checkout's copy of BMAD in its container, which it cannot write to", async () => {
  const bmad = path.join(HOME, "bmad");
  fs.mkdirSync(bmad, { recursive: true });
  const worktreePath = path.join(one.folders.clone, ".sandcastle/worktrees/agent-one-T-2");
  gitIn(one.folders.clone, "worktree", "add", "--quiet", "-b", "agent/one-T-2", worktreePath);
  const git = path.join(one.folders.clone, ".git");
  const mounts = [{ hostPath: worktreePath, sandboxPath: "/home/agent/workspace" }, { hostPath: git, sandboxPath: git }];
  const handle = await (sandboxFor(one, image, network, bmad) as Creates).create({ worktreePath, hostRepoPath: one.folders.clone, mounts, env: {} });
  const run = asked().find((line) => line.startsWith("run ")) ?? "";
  assert.deepEqual([...run.matchAll(/ -v (\S+bmad\S*)/g)].map((m) => m[1]), [`${bmad}:/opt/factory-bmad:ro,z`]);
  await handle.close();
});

test("a folder that is no worktree of the repository's clone gets no container", async () => {
  const theirs = path.join(two.folders.clone, ".sandcastle/worktrees/agent-two-T-1");
  gitIn(two.folders.clone, "worktree", "add", "--quiet", "-b", "agent/two-T-1", theirs);
  const { create } = sandboxFor(one, image, network) as Creates;
  await assert.rejects(create({ worktreePath: theirs, hostRepoPath: two.folders.clone, mounts: [], env: {} }), { message: `${theirs} is not a worktree of ${one.folders.clone}` });
  assert.deepEqual(asked(), []);
});
