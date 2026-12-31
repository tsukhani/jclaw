// Live check of image.ts with Docker and the pinned devcontainer tool: what a build runs on this machine, what a container
// file that asks for rights gets, and the setup command. It pulls debian:stable-slim and installs the agent's CLI.
// `pnpm exec tsx multi/image-check.ts`
import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import * as fs from "node:fs";
import * as path from "node:path";
import { after, test } from "node:test";
import { commit, newRepo } from "./check-repo.ts";
import type { Image, Repository } from "./contract.ts";
import { TOOL, ensureImage, setUp } from "./image.ts";
import { readSettings } from "./settings.ts";

const example = JSON.parse(fs.readFileSync(path.join(import.meta.dirname, "examples/leaveflow/.software-factory.json"), "utf8"));
const docker = (...args: string[]) => execFileSync("docker", args, { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }).trim();
const trace = path.join(HOME, "trace");
const socket = "source=/var/run/docker.sock,target=/var/run/docker.sock,type=bind";
const rights = { privileged: true, capAdd: ["SYS_ADMIN"], securityOpt: ["seccomp=unconfined"], mounts: [socket, `source=${HOME},target=/host,type=bind`] };
// `false` stops the tool's other command, `up`, right after it.
const asks = { ...rights, runArgs: ["--privileged", "--pid=host"], initializeCommand: `touch '${trace}' && false` };
const container = path.basename(HOME).toLowerCase();
const images = [`${container}-raw`];
after(() => {
  spawnSync("docker", ["rm", "--force", container]);
  for (const image of images) spawnSync("docker", ["image", "rm", image]);
});

test("the tool's build leaves initializeCommand alone, where its up runs it on this machine", () => {
  const folder = path.join(HOME, "raw");
  fs.mkdirSync(path.join(folder, ".devcontainer"), { recursive: true });
  fs.writeFileSync(path.join(folder, ".devcontainer/devcontainer.json"), JSON.stringify({ image: "debian:stable-slim", ...asks }));
  const tool = (...args: string[]) => spawnSync(TOOL, [...args, "--workspace-folder", folder], { env: { ...process.env, TMPDIR: HOME }, stdio: "ignore" }).status;
  assert.equal(tool("build", "--image-name", images[0]), 0);
  assert.equal(fs.existsSync(trace), false);
  assert.equal(tool("up"), 1);
  assert.equal(fs.existsSync(trace), true);
  fs.rmSync(trace);
});

test("a container whose file and Feature ask for rights gets none, and runs the setup command as a user that is not root", async () => {
  const checkout = newRepo("hostile");
  commit(checkout, "main", {
    ".software-factory.json": JSON.stringify(example),
    ".devcontainer/devcontainer.json": JSON.stringify({
      ...asks, build: { dockerfile: "Dockerfile", context: "..", args: { WHO: "${localEnv:GITHUB_TOKEN:nobody}" } },
      features: { "./hello": {} }, containerEnv: { GREETING: "hello from ${containerEnv:LANGUAGE_HOME}" },
    }),
    ".devcontainer/Dockerfile": "FROM debian:stable-slim\nARG WHO\nCOPY tools/version /opt/version\nRUN echo $WHO >> /opt/version\n",
    "tools/version": "1.2.3\n",
    ".devcontainer/hello/devcontainer-feature.json": JSON.stringify({ id: "hello", version: "1.0.0", name: "Hello", containerEnv: { LANGUAGE_HOME: "/opt/hello" }, ...rights }),
    ".devcontainer/hello/install.sh": "mkdir /opt/hello && id -u > /opt/hello/built-by",
  });
  const repository: Repository = { name: "hostile", checkout, settings: readSettings(checkout, "main"), folders: { clone: HOME, logs: HOME, state: HOME, caches: HOME, board: HOME } };
  process.env.GITHUB_TOKEN = "secret";
  const image = await ensureImage(repository);
  assert.ok(!("notReady" in image), JSON.stringify(image));
  images.push(image.name);
  assert.deepEqual(image, { name: `${container}-hostile-image`, user: { uid: 1000, gid: 1000, home: "/home/agent" }, env: { GREETING: "hello from /opt/hello" } } satisfies Image);
  assert.equal(fs.existsSync(trace), false);

  // Only what the image says, and none of the limits network.ts sets.
  docker("run", "--detach", "--name", container, "--memory", "1g", "--cpus", "1", "--user", `${image.user.uid}:${image.user.gid}`, "--env", `HOME=${image.user.home}`, "--env", `GREETING=${image.env.GREETING}`, image.name);
  const { HostConfig, Mounts } = JSON.parse(docker("inspect", container))[0];
  assert.deepEqual([HostConfig.Privileged, HostConfig.CapAdd, HostConfig.SecurityOpt, HostConfig.PidMode, HostConfig.Binds, Mounts], [false, null, null, "", null, []]);
  const exec = async (command: string) => {
    const { stdout, status } = spawnSync("docker", ["exec", container, "sh", "-c", command], { encoding: "utf8" });
    return { stdout, exitCode: status ?? 1 };
  };
  const lines = async (command: string) => (await exec(command)).stdout.trimEnd().split("\n");
  assert.deepEqual(await lines("id -u; id -un; grep CapEff /proc/self/status; ls /host /var/run/docker.sock 2>&1 | wc -l; cat /opt/hello/built-by /opt/version"), ["1000", "agent", "CapEff:\t0000000000000000", "2", "0", "1.2.3", "nobody"]);
  const versions = await lines("git --version; claude --version; touch ~/written && ls ~/written");
  assert.match(versions[0], /^git version /);
  assert.match(versions[1], /\(Claude Code\)$/);
  assert.equal(versions[2], "/home/agent/written");
  // A process its parent left behind is reaped, not kept as a zombie.
  await exec("(sleep 0.1 &)");
  await exec("sleep 2");
  assert.equal((await lines("cat /proc/[0-9]*/stat | grep -c ' Z '"))[0], "0");

  const setup = (command: string, commandMinutes = 1) => setUp({ ...repository, settings: { ...repository.settings, setup: command, limits: { memoryGb: 1, cpus: 1, commandMinutes } } }, exec);
  await setup("echo \"it's $GREETING\" > /tmp/greeting && test $(id -u) = 1000");
  assert.deepEqual(await lines("cat /tmp/greeting"), ["it's hello from /opt/hello"]);
  await assert.rejects(setup("seq 1 50; echo wrong >&2; exit 3"), new Error(`setup failed with exit code 3:\n${[...Array(39).keys()].map((i) => i + 12).join("\n")}\nwrong`));
  await assert.rejects(setup("echo started; sleep 30", 1 / 60), new Error(`setup ran past its ${1 / 60} minutes:\nstarted`));
  await assert.rejects(setup("trap '' TERM; echo started; while :; do sleep 1; done", 1 / 60), new Error(`setup ran past its ${1 / 60} minutes:\nstarted\nKilled`));
});
