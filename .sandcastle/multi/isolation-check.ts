// Live check that two repositories stay apart: containers of both run at once behind gateways of their own, and each
// reaches its own hosts, code and caches and none of the other's. Then one repository breaks, and the other goes on.
// Needs Docker, the internet and macOS, whose disk images make a full folder. No model call.
// `pnpm exec tsx multi/isolation-check.ts`
import { HOME } from "./check-home.ts";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { after, test } from "node:test";
import * as sandcastle from "@ai-hero/sandcastle";
import type { Image, ListedRepository, Network, Repository } from "./contract.ts";
import { gate } from "./gate.ts";

// Docker's names start with the home folder's, and these are the same at every run: one that was cut off leaves nothing
// the next does not clear.
const PREFIX = "jf1753-jf1755-check";
process.env.FACTORY_HOME = path.join(HOME, PREFIX);
fs.mkdirSync(process.env.FACTORY_HOME);
const { openRepository } = await import("./folders.ts");
const { EGRESS_NETWORK, END_LEFTOVERS, dockerMemoryGb, ensureNetwork, gatewayOf, networkOf, sandboxFor } = await import("./network.ts");
const { ENV_FILE } = await import("../paths.ts");
fs.writeFileSync(ENV_FILE, "ANTHROPIC_API_KEY=made-up\n");

const sh = (file: string, ...args: string[]) => execFileSync(file, args, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
const WEB = `${PREFIX}-web`;
const image: Image = { name: `${PREFIX}-image:local`, user: { uid: 1000, gid: 1000, home: "/home/node" }, env: { FROM_IMAGE: "yes" } };
const clear = () => {
  const removals = [["rm", "-f", WEB, gatewayOf("one"), gatewayOf("two")], ["network", "rm", networkOf("one"), networkOf("two"), EGRESS_NETWORK], ["image", "rm", image.name]];
  for (const args of removals) {
    try {
      sh("docker", ...args);
    } catch {
      // Not there.
    }
  }
};
clear();
const boxes: sandcastle.Sandbox[] = [];
const disks: string[] = [];
after(async () => {
  await Promise.all(boxes.map((box) => box.close()));
  for (const disk of disks) sh("hdiutil", "detach", "-force", disk);
  clear();
});

const listed = (name: string, hosts: string[]): ListedRepository => {
  const checkout = newRepo(name);
  commit(checkout, "main", { "code.txt": `the code of ${name}\n` });
  return {
    name,
    checkout,
    settings: {
      baseBranch: "main", container: ".devcontainer/devcontainer.json", setup: "true", check: "true", tests: [{ name: "tests", run: "true", reports: "junit.xml" }],
      sensitivePaths: [], hosts, limits: { memoryGb: 0.5, cpus: 1, commandMinutes: 1 }, tickets: { source: "jira", project: name.toUpperCase() },
    },
  };
};
const ready = <T extends object>(value: T | { notReady: string }): T => {
  assert.ok(!("notReady" in value), JSON.stringify(value));
  return value as T;
};
const open = (repository: ListedRepository): Repository => ready(openRepository(repository));
const start = async (repository: Repository, network: Network, ticket: number) => {
  const box = await sandcastle.createSandbox({ cwd: repository.folders.clone, branch: `agent/${repository.name}-T-${ticket}`, sandbox: sandboxFor(repository, image, network) });
  boxes.push(box);
  return box;
};
const run = async (box: sandcastle.Sandbox, command: string) => (await box.exec(command)).stdout.trim();
// The proxy's answer, then the web server's: "200 200" is a host reached, "403 000" one the gateway refused, and
// "000 000" no way there at all.
const reach = (box: sandcastle.Sandbox, url: string, ...flags: string[]) => run(box, `curl -sk -m 5 -o /dev/null -w '%{http_connect} %{http_code}' ${flags.join(" ")} ${url}`);
const addressOf = (container: string, network: string) => sh("docker", "inspect", "-f", `{{(index .NetworkSettings.Networks "${network}").IPAddress}}`, container);

// One web server is every host here. It is on the gateways' network, so both gateways can reach all of it, and what
// stops one is its list alone.
execFileSync("docker", ["build", "-t", image.name, "-"], {
  // As many images made for development have it: a user who needs no password to be root.
  input: "FROM node:26-alpine\nRUN apk add --no-cache git curl sudo && echo 'node ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/node\nUSER node\nCMD [\"sleep\", \"infinity\"]\n",
  stdio: ["pipe", "ignore", "pipe"],
});
const web = path.join(HOME, "web");
fs.mkdirSync(web);
sh("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=example.com", "-keyout", path.join(web, "key.pem"), "-out", path.join(web, "cert.pem"));
fs.writeFileSync(path.join(web, "server.cjs"), `require("https").createServer({ key: require("fs").readFileSync("/web/key.pem"), cert: require("fs").readFileSync("/web/cert.pem") }, (q, s) => s.end(q.headers.host)).listen(443);\n`);

const one = open(listed("one", ["one.example.com"]));
const two = open(listed("two", [".two.example.com"]));
const [netOne, netTwo] = [ready(await ensureNetwork(one, true)), ready(await ensureNetwork(two, true))];
sh("docker", "run", "-d", "--name", WEB, "--user", "0", "--cpus", "1", "--memory", "200m", "--network", `name=${EGRESS_NETWORK},alias=one.example.com,alias=www.two.example.com`, "-v", `${web}:/web:ro`, image.name, "node", "/web/server.cjs");
const boxOne = await start(one, netOne, 1);
const [boxTwo, secondOfTwo] = [await start(two, netTwo, 1), await start(two, netTwo, 2)];

test("each container reaches its own repository's host, and the gateway refuses it the other's", async () => {
  assert.equal(await reach(boxOne, "https://one.example.com/"), "200 200");
  assert.equal(await reach(boxTwo, "https://www.two.example.com/"), "200 200");
  assert.equal(await reach(boxOne, "https://www.two.example.com/"), "403 000");
  assert.equal(await reach(boxTwo, "https://one.example.com/"), "403 000");
});

test("a container has no way out but the gateway", async () => {
  const direct = `https://${addressOf(WEB, EGRESS_NETWORK)}/`;
  await Promise.all([boxOne, boxTwo].map(async (box) => {
    assert.equal(await reach(box, direct, "--noproxy '*'"), "000 000");
    assert.equal(await run(box, "ip route | grep default; getent hosts registry.npmjs.org; ls /var/run/docker.sock 2>/dev/null; echo end"), "end");
  }));
});

test("the model route takes a model call with the gateway's credential, and nothing else", async () => {
  // Anthropic itself refuses the made-up key; a call with no key gets another answer.
  assert.equal(await run(boxOne, "curl -s -m 20 -X POST -H 'content-type: application/json' -H 'anthropic-version: 2023-06-01' -d '{}' $ANTHROPIC_BASE_URL/v1/messages | grep -o 'invalid x-api-key'"), "invalid x-api-key");
  assert.equal(await reach(boxOne, "$ANTHROPIC_BASE_URL/v1/messages"), "000 403");
  assert.equal(await reach(boxOne, "$ANTHROPIC_BASE_URL/v1/files", "-X POST"), "000 403");
  assert.equal(await reach(boxOne, "https://api.anthropic.com/v1/models"), "403 000");
  assert.equal(await run(boxOne, "env | grep -c made-up"), "0");
});

test("a container cannot reach the other repository's containers or its gateway", async () => {
  await boxTwo.exec("node -e 'require(\"http\").createServer((q, s) => s.end()).listen(8123)' > /dev/null 2>&1 &");
  const theirs = [`http://${await run(boxTwo, "hostname -i")}:8123/`, `http://${addressOf(gatewayOf("two"), networkOf("two"))}:8080/v1/models`];
  assert.deepEqual(await Promise.all(theirs.map((url) => reach(secondOfTwo, url, "--retry 5 --retry-connrefused --noproxy '*'"))), ["000 200", "000 403"]);
  assert.deepEqual(await Promise.all(theirs.map((url) => reach(boxOne, url, "--noproxy '*'"))), ["000 000", "000 000"]);
});

test("a container reads its own repository's code and caches, and none of the other's", async () => {
  await boxTwo.exec("echo two > $FACTORY_CACHE/cache-of-two");
  const code = gitIn(two.folders.clone, "rev-parse", "main:code.txt").trim();
  const looks = `cat code.txt; git cat-file -p ${code} 2>/dev/null; grep -c '/repositories/two/' /proc/self/mountinfo; find / -name cache-of-two -not -path '/proc/*' 2>/dev/null; echo end`;
  const seen = (await run(secondOfTwo, looks)).split("\n");
  assert.deepEqual([...seen.slice(0, 2), Number(seen[2]) > 0, ...seen.slice(3)], ["the code of two", "the code of two", true, "/opt/factory-cache/cache-of-two", "end"]);
  assert.equal(await run(boxOne, looks), "the code of one\n0\nend");
});

test("a container has its limits: no root, its memory, processors and processes, and nothing else of .git to write", async () => {
  assert.equal(await run(boxOne, "id -u; echo $HOME; echo $FROM_IMAGE; git config user.name; cat /sys/fs/cgroup/memory.max /sys/fs/cgroup/pids.max /sys/fs/cgroup/cpu.max; grep -E 'NoNewPrivs|CapEff|CapBnd' /proc/self/status | tr -d '\\t'"),
    ["1000", "/home/node", "yes", "software-factory-agent", 512 * 1024 ** 2, 8192, "100000 100000", "CapEff:0000000000000000", "CapBnd:0000000000000000", "NoNewPrivs:1"].join("\n"));
  assert.equal(sh("docker", "run", "--rm", "--name", `${PREFIX}-sudo`, "--network", "none", image.name, "sudo", "-n", "id", "-u"), "0");
  assert.equal(await run(boxOne, "sudo -n id -u 2>/dev/null; echo end"), "end");
  const before = gitIn(one.folders.clone, "rev-parse", "main");
  const probes = ["hooks/post-checkout", "config", "info/attributes", "refs/heads/main", "packed-refs", "commondir", "worktrees/other/commondir"]
    .map((file) => `(mkdir -p "$(dirname "$git/${file}")" && echo x >> "$git/${file}") 2>/dev/null && echo "writable: ${file}"`);
  assert.equal(await run(boxOne, [`git=$(git rev-parse --path-format=absolute --git-common-dir)`, ...probes, "git branch -f main HEAD 2>/dev/null && echo 'writable: main'",
    "echo more >> code.txt && git commit -qam 'a commit' && git switch -q --detach main && git switch -q agent/one-T-1 && git log -1 --format='%an: %s'"].join("; ")), "software-factory-agent: a commit");
  assert.equal(gitIn(one.folders.clone, "log", "-1", "--format=%s", "agent/one-T-1").trim(), "a commit");
  assert.equal(gitIn(one.folders.clone, "rev-parse", "main"), before);
});

test("what a command left running is ended, and the container and the command that ends it go on", async () => {
  const count = "ps -o args | grep -c '987[6]'";
  // One started plainly, one in a session of its own as a daemon is, and one whose name holds what ends a name in /proc.
  await boxOne.exec("ln -s \"$(command -v node)\" '/tmp/a) b'; sleep 9876 > /dev/null 2>&1 & setsid sleep 9876 > /dev/null 2>&1 & '/tmp/a) b' -e 'setTimeout(() => {}, 9876000)' > /dev/null 2>&1 &");
  assert.equal(await run(boxOne, count), "3");
  assert.equal(await run(boxOne, `${END_LEFTOVERS}; echo done; sleep 0.2; ${count}`), "done\n0");
  await new Promise((resolve) => setTimeout(resolve, 2500));
  assert.equal(await run(boxOne, "echo still here"), "still here");
});

test("a gate whose command ran out of memory says so, by the container's own count", async () => {
  const settings = { ...one.settings, check: "node -e 'const a = []; for (;;) a.push(Buffer.alloc(1e7, 1))'" };
  await assert.rejects(gate(settings, (command) => boxOne.exec(command), async (body) => body()), /^Error: the container ran out of its 0\.5 GB of memory while "node -e /);
  assert.ok(dockerMemoryGb()! > 1);
});

test("a client that breaks off, or a request that is not one, leaves the gateway up", async () => {
  const startedAt = () => sh("docker", "inspect", "-f", "{{.State.StartedAt}} {{.RestartCount}}", gatewayOf("one"));
  const before = startedAt();
  await boxOne.exec(`node -e '
    const raw = (port, text, then) => { const s = require("net").connect(port, "factory-gateway", () => { s.write(text + " HTTP/1.1\\r\\nHost: x\\r\\n\\r\\n"); then(s); }); s.on("error", () => {}); };
    for (const host of ["refused.example.com", "one.example.com"]) for (let i = 0; i < 40; i++) raw(3128, "CONNECT " + host + ":443", (s) => setTimeout(() => s.resetAndDestroy(), i / 4));
    raw(8080, "POST //", (s) => setTimeout(() => s.destroy(), 200));'`);
  assert.equal(await reach(boxOne, "https://one.example.com/"), "200 200");
  assert.equal(startedAt(), before);
});

test("a gateway whose hosts changed is replaced only when idle, and one the operator stopped stays stopped", async () => {
  const id = () => sh("docker", "inspect", "-f", "{{.Id}}", gatewayOf("one"));
  const changed = { ...one, settings: { ...one.settings, hosts: ["www.two.example.com"] } };
  const first = id();
  assert.deepEqual([await ensureNetwork(changed, false), await ensureNetwork(one, true), id()], [netOne, netOne, first]);
  ready(await ensureNetwork(changed, true));
  assert.notEqual(id(), first);
  // A gateway takes a moment to listen.
  assert.equal(await reach(boxOne, "https://www.two.example.com/", "--retry 5 --retry-connrefused"), "200 200");
  assert.equal(await reach(boxOne, "https://one.example.com/"), "403 000");
  sh("docker", "stop", gatewayOf("one"));
  const gateway = gatewayOf("one");
  assert.deepEqual(await ensureNetwork(one, true), { notReady: `its gateway is exited: docker start ${gateway} resumes one you stopped, and docker logs ${gateway} says why another did` });
  assert.equal(await reach(boxTwo, "https://www.two.example.com/"), "200 200");
  sh("docker", "start", gateway);
  ready(await ensureNetwork(one, true));
  assert.equal(await reach(boxOne, "https://one.example.com/", "--retry 5 --retry-connrefused"), "200 200");
});

test("one repository's full log folder and missing clone leave the other's stories running, and new ones starting", async () => {
  const disk = path.join(HOME, "logs.dmg");
  sh("hdiutil", "create", "-size", "2m", "-fs", "HFS+", "-volname", PREFIX, disk);
  sh("hdiutil", "attach", "-nobrowse", "-mountpoint", one.folders.logs, disk);
  disks.push(one.folders.logs);
  assert.throws(() => sh("dd", "if=/dev/zero", `of=${one.folders.logs}/filler`, "bs=4k"), /No space left on device/);
  const refused = openRepository(one);
  assert.ok("notReady" in refused && refused.notReady.startsWith(`cannot write in ${one.folders.logs}: ENOSPC: no space left on device`), JSON.stringify(refused));
  await assert.rejects(boxOne.run({ name: "story", agent: sandcastle.claudeCode("none"), prompt: "none", logging: { type: "file", path: path.join(one.folders.logs, "story.log") } }), /ENOSPC|no space left/i);
  // Docker Desktop keeps a folder a container has mounted from being removed.
  await boxOne.close();
  fs.rmSync(one.folders.clone, { recursive: true });

  assert.equal(await run(boxTwo, "echo more >> code.txt && git commit -qam 'still running' && git log -1 --format=%s"), "still running");
  const third = await start(open(two), ready(await ensureNetwork(two, false)), 3);
  assert.equal(await run(third, "cat code.txt"), "the code of two");
  assert.equal(await reach(third, "https://www.two.example.com/"), "200 200");
});
