import { HOME } from "./check-home.ts";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import * as fs from "node:fs";
import * as path from "node:path";
import { type TestContext, mock, test } from "node:test";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import type { Repository } from "./contract.ts";
import { type Inspected, type Run, accountOf, ensureImageWith, run, setUp } from "./image.ts";
import { SETTINGS_PATH, readSettings } from "./settings.ts";

const exampleFile = (file: string) => fs.readFileSync(path.join(import.meta.dirname, "examples/leaveflow", file), "utf8");
const example = JSON.parse(exampleFile(".software-factory.json"));
const CONTAINER: string = example.container;
const refusal = (result: unknown) => (result as { notReady?: string }).notReady;

// A repository named `name` with these files on main, and its folders.
const repositoryWith = (name: string, files: Record<string, string>, settings = example): Repository => {
  const checkout = newRepo(name);
  commit(checkout, "main", { ".software-factory.json": JSON.stringify(settings), ...files });
  const own = path.join(HOME, "repositories", name);
  fs.mkdirSync(path.join(own, "logs"), { recursive: true });
  return { name, checkout, settings: readSettings(checkout, "main"), folders: { clone: own, logs: path.join(own, "logs"), state: own, caches: own, board: path.join(own, "board.json") } };
};

// Stands in for Docker and the devcontainer tool, and runs git for real. `metadata` is the label the tool leaves, and
// each build writes its name to its log.
const machine = ({ metadata = [] as unknown, passwd = "root:x:0:0:root:/root:/bin/bash\nnode:x:1000:1000::/home/node:/bin/bash\n", env = ["PATH=/usr/bin"], layer = undefined as string | undefined } = {}) => {
  const images = new Map<string, Inspected>();
  const built: { config: unknown; files: string[]; env: NodeJS.ProcessEnv }[] = [];
  const layers: string[][] = [];
  const broken = { now: false, docker: false };
  const machineRun: Run = async (file, args, options) => {
    if (file === "/usr/bin/git") return run(file, args, options);
    const after = (flag: string) => args.flatMap((arg, i) => (args[i - 1] === flag ? [arg] : []));
    if (path.basename(file) === "devcontainer") {
      const folder = after("--workspace-folder")[0];
      built.push({ config: JSON.parse(fs.readFileSync(after("--config")[0], "utf8")), files: fs.readdirSync(folder).sort(), env: options?.env ?? {} });
      if (broken.now) throw new Error("the build broke");
      fs.appendFileSync(options!.log!, "tool\n");
      images.set(after("--image-name")[0], { Config: { User: "root", Env: env, Labels: { "devcontainer.metadata": JSON.stringify(metadata) } } });
      return "";
    }
    assert.equal(file, "docker");
    if (broken.docker) throw new Error("Cannot connect to the Docker daemon");
    if (args[0] === "run") return passwd;
    if (args[0] === "build") {
      layers.push(after("--build-arg"));
      fs.appendFileSync(options!.log!, "layer\n");
      const own = images.get(after("--build-arg")[0].replace("DEVCONTAINER=", ""))!;
      const labels = Object.fromEntries(after("--label").map((label) => [label.slice(0, label.indexOf("=")), label.slice(label.indexOf("=") + 1)]));
      images.set(after("--tag")[0], { Config: { ...own.Config, Labels: { ...own.Config.Labels, ...labels } } });
      return "";
    }
    if (args[1] === "rm") {
      images.delete(args[2]);
      return "";
    }
    const image = images.get(args[2]);
    if (!image) throw new Error(`Error response from daemon: No such image: ${args[2]}`);
    return JSON.stringify([image]);
  };
  return { ensureImage: ensureImageWith(machineRun, layer), images, built, layers, broken };
};

test("a repository's image is built once, and again only when its container's files change on the base branch", async () => {
  const repository = repositoryWith("rebuilt", { [CONTAINER]: '{ "image": "debian" }', ".devcontainer/hello/install.sh": "echo 1", "src/index.ts": "1" });
  const { ensureImage, built, images } = machine();
  const image = await ensureImage(repository);
  assert.deepEqual(image, { name: `${path.basename(HOME).toLowerCase()}-rebuilt-image`, user: { uid: 1000, gid: 1000, home: "/home/node" }, env: {} });
  assert.deepEqual(await ensureImage(repository), image);
  commit(repository.checkout, "main", { "src/index.ts": "2" });
  assert.deepEqual(await ensureImage(repository), image);
  assert.equal(built.length, 1);

  commit(repository.checkout, "main", { [CONTAINER]: '{ "image": "ubuntu" }' });
  await ensureImage(repository);
  assert.deepEqual(built.map((b) => b.config), [{ image: "debian" }, { image: "ubuntu" }]);
  commit(repository.checkout, "main", { ".devcontainer/hello/install.sh": "echo 2" });
  await ensureImage(repository);
  assert.equal(built.length, 3);
  // The one without the factory's layer is gone.
  assert.deepEqual([...images.keys()], [`${path.basename(HOME).toLowerCase()}-rebuilt-image`]);
});

test("leaveflow's proposed container builds from its image, for that image's user", async () => {
  // As that image's label has them.
  const { ensureImage, built } = machine({ metadata: [{ id: "ghcr.io/devcontainers/features/node:2" }, { remoteUser: "node" }] });
  const repository = repositoryWith("leaveflow", { [CONTAINER]: exampleFile(CONTAINER) });
  assert.deepEqual(await ensureImage(repository), { name: `${path.basename(HOME).toLowerCase()}-leaveflow-image`, user: { uid: 1000, gid: 1000, home: "/home/node" }, env: {} });
  assert.deepEqual(built.map((b) => b.config), [{ image: "mcr.microsoft.com/devcontainers/typescript-node:24-trixie" }]);
});

test("an image is built again when a Feature of the repository's own changes, wherever in .devcontainer it is", async () => {
  const container = ".devcontainer/node/devcontainer.json";
  const repository = repositoryWith("features", {
    [container]: '{ "image": "debian", "features": { "../shared/hello": {}, "ghcr.io/devcontainers/features/go:1": {} } }',
    ".devcontainer/shared/hello/install.sh": "echo one", "src/index.ts": "1",
  }, { ...example, container });
  const { ensureImage, built } = machine();
  const builds = async () => (await ensureImage(repository), built.length);
  assert.equal(await builds(), 1);
  commit(repository.checkout, "main", { "src/index.ts": "2" });
  assert.equal(await builds(), 1);
  commit(repository.checkout, "main", { ".devcontainer/shared/hello/install.sh": "echo two" });
  assert.equal(await builds(), 2);
  // One that hello can install by its dependsOn.
  commit(repository.checkout, "main", { ".devcontainer/shared/other/install.sh": "echo one" });
  assert.equal(await builds(), 3);
  commit(repository.checkout, "main", { [container]: '{ "image": "debian", "features": { "ghcr.io/devcontainers/features/go:1": {} } }' });
  assert.equal(await builds(), 4);
  commit(repository.checkout, "main", { ".devcontainer/shared/hello/install.sh": "echo three" });
  assert.equal(await builds(), 4);
  // The default it names is what the tool would get.
  commit(repository.checkout, "main", { [container]: '{ "image": "debian", "features": { "${localEnv:WHERE:../shared/hello}": {} } }' });
  assert.equal(await builds(), 5);
  assert.deepEqual(built[4].config, { image: "debian", features: { "../shared/hello": {} } });
  commit(repository.checkout, "main", { ".devcontainer/shared/hello/install.sh": "echo four" });
  assert.equal(await builds(), 6);
});

test("an image is built again when the factory's layer changes, or the settings name another file in the same folder", async () => {
  const layer = path.join(HOME, "layer.Dockerfile");
  fs.writeFileSync(layer, "USER one");
  const files = { ".devcontainer/devcontainer.json": '{ "image": "debian" }', ".devcontainer/.devcontainer.json": '{ "image": "ubuntu" }' };
  const repository = repositoryWith("layered", files);
  const { ensureImage, built } = machine({ layer });
  await ensureImage(repository);
  await ensureImage(repository);
  assert.equal(built.length, 1);
  fs.writeFileSync(layer, "USER two");
  await ensureImage(repository);
  assert.equal(built.length, 2);
  repository.settings.container = ".devcontainer/.devcontainer.json";
  await ensureImage(repository);
  assert.deepEqual(built.map((b) => b.config), [{ image: "debian" }, { image: "debian" }, { image: "ubuntu" }]);
});

test("image-build.log holds the output of the last build alone, the tool's and the layer's", async () => {
  const repository = repositoryWith("logged", { [CONTAINER]: '{ "image": "debian" }' });
  const { ensureImage } = machine();
  const log = () => fs.readFileSync(path.join(repository.folders.logs, "image-build.log"), "utf8");
  await ensureImage(repository);
  assert.equal(log(), "tool\nlayer\n");
  commit(repository.checkout, "main", { [CONTAINER]: '{ "image": "ubuntu" }' });
  await ensureImage(repository);
  assert.equal(log(), "tool\nlayer\n");
});

test("a Docker that does not answer is the reason given, and not taken for an image that is missing", async () => {
  const repository = repositoryWith("no-docker", { [CONTAINER]: '{ "image": "debian" }' });
  const { ensureImage, built, broken } = machine();
  broken.docker = true;
  assert.deepEqual(await ensureImage(repository), { notReady: "Cannot connect to the Docker daemon" });
  assert.equal(built.length, 0);
});

test("a story's branch, and an edit that is not committed, change nothing in the image its story runs in", async () => {
  const repository = repositoryWith("branched", { [CONTAINER]: '{ "image": "debian" }' });
  const { ensureImage, built } = machine();
  const image = await ensureImage(repository);
  commit(repository.checkout, "agent/LF-5", { [CONTAINER]: '{ "image": "evil", "remoteUser": "root" }' });
  fs.writeFileSync(path.join(repository.checkout, CONTAINER), '{ "image": "unfinished" }');
  assert.deepEqual(await ensureImage(repository), image);
  assert.equal(built.length, 1);

  commit(repository.checkout, "main", { [CONTAINER]: '{ "image": "ubuntu" }' });
  gitIn(repository.checkout, "switch", "--quiet", "agent/LF-5");
  await ensureImage(repository);
  assert.deepEqual(built[1].config, { image: "ubuntu" });
});

test("a Dockerfile's image is built again when a file it can copy changes, wherever the file names them", async () => {
  const file = '{ "build": { "dockerfile": "../docker/dev.Dockerfile", "context": "../tools" } }';
  const repository = repositoryWith("contexts", { [CONTAINER]: file, "docker/dev.Dockerfile": "FROM debian", "tools/version": "1", "src/index.ts": "1" });
  const { ensureImage, built } = machine();
  const builds = async () => (await ensureImage(repository), built.length);
  assert.equal(await builds(), 1);
  commit(repository.checkout, "main", { "src/index.ts": "2" });
  assert.equal(await builds(), 1);
  commit(repository.checkout, "main", { "tools/version": "2" });
  assert.equal(await builds(), 2);
  commit(repository.checkout, "main", { "docker/dev.Dockerfile": "FROM ubuntu" });
  assert.equal(await builds(), 3);
  // Without a context, it is the Dockerfile's folder.
  commit(repository.checkout, "main", { [CONTAINER]: '{ "dockerFile": "../docker/dev.Dockerfile" }' });
  assert.equal(await builds(), 4);
  commit(repository.checkout, "main", { "tools/version": "3" });
  assert.equal(await builds(), 4);
  commit(repository.checkout, "main", { "docker/other": "1" });
  assert.equal(await builds(), 5);
  commit(repository.checkout, "main", { [CONTAINER]: '{ "dockerFile": "../docker/dev.Dockerfile", "context": ".." }' });
  assert.equal(await builds(), 6);
  commit(repository.checkout, "main", { "src/index.ts": "3" });
  assert.equal(await builds(), 7);
});

test("the tool gets the base branch's files, and of the container's file only what the factory takes", async () => {
  const kept = {
    image: "debian", features: { "./hello": { url: "https://example.com/a//b" } }, overrideFeatureInstallOrder: ["./hello"], containerUser: "node", remoteUser: "node",
    containerEnv: { A: "1, }" }, remoteEnv: { B: null }, build: { args: { WHERE: "<>", WHO: "nobody", ESCAPED: "<>" } },
  };
  const rights = {
    initializeCommand: "touch /tmp/trace", privileged: true, capAdd: ["SYS_ADMIN"], securityOpt: ["seccomp=unconfined"], runArgs: ["--pid=host"], appPort: 80,
    mounts: ["source=/var/run/docker.sock,target=/var/run/docker.sock,type=bind"], workspaceMount: "source=/,target=/host,type=bind", postCreateCommand: "npm ci",
  };
  const local = { build: { args: { WHERE: "<${localEnv:HOME}>", WHO: "${env:HOME:${localEnv:HOME:nobody}}", ESCAPED: "<DOLLAR{localEnv:HOME}>" } } };
  const text = `{ // a comment\n /* and\n another */ ${JSON.stringify({ ...kept, ...rights, ...local }).slice(1, -1).replace("DOLLAR", "\\u0024")}, }`;
  const repository = repositoryWith("hostile", { [CONTAINER]: text, ".devcontainer/hello/install.sh": "true", "README.md": "main" });
  commit(repository.checkout, "agent/LF-5", { "from-a-story": "1" });
  process.env.CHECK_TOKEN = "secret";
  const { ensureImage, built } = machine();
  await ensureImage(repository);
  assert.deepEqual(built[0].config, kept);
  assert.deepEqual(built[0].files, [".devcontainer", ".git", ".software-factory.json", "README.md"]);
  // The tool would use a token it finds there.
  assert.deepEqual(Object.keys(built[0].env).filter((name) => !/^(DOCKER|BUILDX)_/.test(name)).sort(), ["HOME", "PATH", "TMPDIR"]);
});

test("a container's file that names more than one image, or this machine's files, is refused before anything is built", async () => {
  const repository = repositoryWith("refused", { [CONTAINER]: "{}", "outside/Dockerfile": "FROM debian" });
  const { ensureImage, built } = machine();
  const at = `${CONTAINER} on main:`;
  for (const [text, why] of [
    ['{ "dockerComposeFile": "compose.yaml" }', `${at} dockerComposeFile describes several containers, and a story has one`],
    ['{ "build": { "dockerfile": "Dockerfile", "options": ["--secret", "id=key,src=/etc/passwd"] } }', `${at} build.options would go to docker build as it is, where it could read this machine's files`],
    ['{ "build": { "dockerfile": "../../Dockerfile" } }', `${at} ../../Dockerfile is outside the repository`],
    ['{ "build": { "dockerfile": "/etc/passwd" } }', `${at} /etc/passwd is outside the repository`],
    ['{ "build": { "dockerfile": "../outside/Dockerfile", "context": "../.." } }', `${at} ../.. is outside the repository`],
    ['{ "build": { "dockerfile": "../outside/Dockerfile", "context": "\\u0024{localEnv:HOME}/.." } }', `${at} /.. is outside the repository`],
    ['{ "build": { "dockerfile": "../outside/Dockerfile", "context": "${localWorkspaceFolder}/../.." } }', `${at} \${localWorkspaceFolder}/../.. holds a variable, so where it leads is not known`],
    ['{ "dockerFile": "${localWorkspaceFolderBasename}/Dockerfile" }', `${at} \${localWorkspaceFolderBasename}/Dockerfile holds a variable, so where it leads is not known`],
    ['{ "image": "debian", "features": { "../../hello": {} } }', `${at} ../../hello is outside the repository`],
    ['{ "image": "debian", "features": { "./hello": {} } }', ".devcontainer/hello is not committed on main"],
    ['{ "build": { "dockerfile": "Dockerfile" } }', ".devcontainer/Dockerfile is not committed on main"],
    ['{ "image": 5 }', `${at} image Invalid input: expected string, received number`],
  ]) {
    commit(repository.checkout, "main", { [CONTAINER]: text });
    assert.equal(refusal(await ensureImage(repository)), why);
  }
  commit(repository.checkout, "main", { [CONTAINER]: "{" });
  assert.match(refusal(await ensureImage(repository))!, /^\.devcontainer\/devcontainer\.json on main is not valid JSON: /);
  gitIn(repository.checkout, "rm", "--quiet", CONTAINER);
  gitIn(repository.checkout, "commit", "--quiet", "-m", "no container");
  assert.equal(refusal(await ensureImage(repository)), `${CONTAINER} is not committed on main`);
  assert.equal(built.length, 0);
});

test("a symbolic link is refused as what a build copies from, a Feature, or the lock file", async () => {
  const secret = path.join(HOME, "secret");
  fs.mkdirSync(secret);
  const missing = path.join(HOME, "missing");
  const dockerfile = { [CONTAINER]: '{ "build": { "dockerfile": "Dockerfile", "context": "files" } }', ".devcontainer/Dockerfile": "FROM debian", "tools/version": "1" };
  const plain = { [CONTAINER]: '{ "image": "debian" }' };
  const named = ".devcontainer/node/.devcontainer.json";
  for (const [name, container, files, at, targets] of [
    ["linked-context", CONTAINER, dockerfile, ".devcontainer/files", [secret, "../tools", missing]],
    ["linked-feature", CONTAINER, { [CONTAINER]: '{ "image": "debian", "features": { "./hello": {} } }' }, ".devcontainer/hello", [secret]],
    // The tool would write a Feature's options into the file this one leads to.
    ["linked-in-feature", CONTAINER, { [CONTAINER]: '{ "image": "debian", "features": { "./hello": {} } }', ".devcontainer/hello/install.sh": "true" }, ".devcontainer/hello/devcontainer-features.env", [missing, "install.sh"]],
    // The tool would make the file a lock file's link leads to.
    ["linked-lock", CONTAINER, plain, ".devcontainer/devcontainer-lock.json", [missing, "devcontainer.json"]],
    ["linked-lock-of-dot-file", named, { [named]: '{ "image": "debian" }' }, ".devcontainer/node/.devcontainer-lock.json", [missing]],
  ] as const) {
    const repository = repositoryWith(name, files as Record<string, string>, { ...example, container });
    const { ensureImage, built } = machine();
    for (const target of targets) {
      const link = path.join(repository.checkout, at);
      fs.rmSync(link, { force: true });
      fs.symlinkSync(target, link);
      gitIn(repository.checkout, "add", "--all");
      gitIn(repository.checkout, "commit", "--quiet", "-m", "link");
      assert.equal(refusal(await ensureImage(repository)), `${at} on main goes through a symbolic link`);
    }
    assert.equal(built.length, 0);
  }
  // Another link of the repository's own is not in the way, nor is a lock file.
  const repository = repositoryWith("other-link", { ...plain, ".devcontainer/devcontainer-lock.json": "{}" });
  fs.symlinkSync("devcontainer.json", path.join(repository.checkout, ".devcontainer/link"));
  gitIn(repository.checkout, "add", "--all");
  gitIn(repository.checkout, "commit", "--quiet", "-m", "link");
  assert.equal(refusal(await machine().ensureImage(repository)), undefined);
  // Nor does a Feature need a .devcontainer folder.
  const atRoot = repositoryWith("no-folder", { ".devcontainer.json": '{ "image": "debian", "features": { "ghcr.io/devcontainers/features/go:1": {} } }' }, { ...example, container: ".devcontainer.json" });
  assert.equal(refusal(await machine().ensureImage(atRoot)), undefined);
});

test("an image that does not build leaves the last one alone and is tried again, and leaves no files behind", async () => {
  const repository = repositoryWith("broken", { [CONTAINER]: '{ "image": "debian" }' });
  const { ensureImage, built, images, broken } = machine();
  const image = await ensureImage(repository);
  commit(repository.checkout, "main", { [CONTAINER]: '{ "image": "broken" }' });
  const temporary = path.join(HOME, "tmp");
  fs.mkdirSync(temporary);
  const before = process.env.TMPDIR;
  process.env.TMPDIR = temporary;
  try {
    broken.now = true;
    for (const tries of [2, 3]) {
      assert.deepEqual(await ensureImage(repository), { notReady: "the build broke" });
      assert.equal(built.length, tries);
    }
    assert.deepEqual([...images.keys()], [(image as { name: string }).name]);
    broken.now = false;
    assert.deepEqual(await ensureImage(repository), image);
    assert.deepEqual(fs.readdirSync(temporary), []);
  } finally {
    if (before === undefined) delete process.env.TMPDIR;
    else process.env.TMPDIR = before;
  }
});

test("a command that fails names the log that holds its output, and one with no log gives its own words", async () => {
  const log = path.join(HOME, "command.log");
  await assert.rejects(run("/bin/sh", ["-c", "echo out; echo err >&2; exit 3"], { log }), new Error(`its image did not build, and ${log} says why`));
  assert.equal(await run("/bin/sh", ["-c", "echo more"], { log }), "");
  assert.equal(fs.readFileSync(log, "utf8"), "out\nerr\nmore\n");
  await assert.rejects(run("/bin/sh", ["-c", "echo err >&2; exit 3"]), new Error("err"));
  await assert.rejects(run(path.join(HOME, "no-such-program"), [], { log }), /ENOENT/);
});

// The second shell is the docker the tool starts. It gives its process id, then sleeps.
const BUILD = ["-c", "/bin/sh -c 'echo $$; exec sleep 60'; true"];
const idIn = (log: string) => {
  const id = Number(fs.readFileSync(log, "utf8"));
  assert.ok(id > 1);
  return id;
};
// One that was killed is still listed until it is reaped.
const isGone = (t: TestContext, id: number) => t.waitFor(() => assert.throws(() => process.kill(id, 0), /ESRCH/), { timeout: 10_000 });

test("a build that runs past its limit is stopped with what it started, and says so", async (t) => {
  const log = path.join(HOME, "late.log");
  await assert.rejects(run("/bin/sh", BUILD, { log, minutes: 0.05 }), new Error(`its image did not build in 0.05 minutes, and ${log} says how far it got`));
  await isGone(t, idIn(log));
});

test("a build is stopped with what it started when the factory stops, which another handler of the signal can still put off", async (t) => {
  // Each factory runs two builds. The last one's own handler ends it.
  for (const [name, signal, ends, code] of [
    ["terminated", "SIGTERM", "", 143],
    ["interrupted", "SIGINT", "", 130],
    ["hung-up", "SIGHUP", "", 129],
    ["exited", "SIGUSR2", 'process.on("SIGUSR2", () => process.exit(5));', 5],
    ["put-off", "SIGTERM", 'process.on("SIGTERM", () => setTimeout(() => process.exit(7), 200));', 7],
  ] as const) {
    const logs = [1, 2].map((n) => path.join(HOME, `${name}-${n}.log`));
    const source = `import { run } from "./image.ts"; ${ends} for (const log of ${JSON.stringify(logs)}) run("/bin/sh", ${JSON.stringify(BUILD)}, { log }).catch(() => {});`;
    const factory = spawn(process.execPath, ["--import", "tsx", "--input-type=module", "--eval", source], { cwd: import.meta.dirname, stdio: ["ignore", "ignore", "inherit"] });
    const exited = once(factory, "exit");
    await t.waitFor(() => logs.forEach(idIn), { timeout: 30_000 });
    factory.kill(signal);
    assert.deepEqual(await exited, [code, null], name);
    for (const log of logs) await isGone(t, idIn(log));
  }
});

test("the container's user is the one asked for, never root, and is made when the image has none", async () => {
  const passwd = "root:x:0:0:root:/root:/bin/bash\nnode:x:1000:1000::/home/node:/bin/bash\ndev:x:1001:50::/srv/dev:/bin/sh\ntoor:x:00:0::/root:/bin/sh\n";
  const node = { name: "node", uid: 1000, gid: 1000, home: "/home/node" };
  const dev = { name: "dev", uid: 1001, gid: 50, home: "/srv/dev" };
  for (const [wanted, account] of [["node", node], ["dev", dev], ["1001", dev], ["1001:1001", dev], ["", node], ["root", node], ["0:0", node], ["00", node], ["000:0", node], ["toor", node]] as const) {
    assert.deepEqual(accountOf(passwd, wanted), account, wanted);
  }
  const made = (uid: number, gid: number) => ({ name: "agent", uid, gid, home: "/home/agent" });
  for (const [wanted, account] of [["", made(1000, 1000)], ["root", made(1000, 1000)], ["00", made(1000, 1000)], ["1234", made(1234, 1234)], ["1234:99", made(1234, 99)], ["1234:0", made(1234, 1234)]] as const) {
    assert.deepEqual(accountOf("root:x:0:0:root:/root:/bin/bash\n", wanted), account, wanted);
  }
  assert.throws(() => accountOf(passwd, "vscode"), new Error("its dev container has no user vscode"));
});

test("the last of the base image, its Features and the container's file decides the user, and the layer is built for it", async () => {
  const passwd = "root:x:0:0:root:/root:/bin/bash\nnode:x:1000:1000::/home/node:/bin/bash\ndev:x:1001:50::/srv/dev:/bin/sh\n";
  const userFrom = async (name: string, metadata: unknown) => {
    const { ensureImage, layers } = machine({ passwd, metadata });
    const image = await ensureImage(repositoryWith(name, { [CONTAINER]: '{ "image": "debian" }' }));
    return { user: (image as { user: unknown }).user, layer: layers[0].slice(1) };
  };
  const dev = { user: { uid: 1001, gid: 50, home: "/srv/dev" }, layer: ["USER_NAME=dev", "USER_ID=1001", "GROUP_ID=50", "USER_HOME=/srv/dev"] };
  assert.deepEqual(await userFrom("user-last", [{ remoteUser: "node" }, { id: "./hello" }, { remoteUser: "dev" }]), dev);
  assert.deepEqual(await userFrom("user-remote", [{ remoteUser: "dev" }, { containerUser: "node" }]), dev);
  assert.deepEqual(await userFrom("user-container", { containerUser: "dev" }), dev);
  assert.deepEqual((await userFrom("user-none", [])).user, { uid: 1000, gid: 1000, home: "/home/node" });
});

test("a container gets the variables its file sets, with none of this machine's", async () => {
  process.env.CHECK_TOKEN = "secret";
  const { ensureImage } = machine({
    env: ["PATH=/usr/bin:/bin", "EMPTY=", "OPTS=a=b"],
    metadata: [
      { containerEnv: { KEPT: "base", CHANGED: "base", GONE: "base" } },
      { privileged: true, mounts: ["source=/,target=/host,type=bind"], capAdd: ["SYS_ADMIN"] },
      {
        containerEnv: { CHANGED: "file", TOKEN: "<${localEnv:CHECK_TOKEN}>", OLD: "<${env:CHECK_TOKEN}>", DEFAULT: "${localEnv:CHECK_TOKEN:none}" },
        remoteEnv: { GONE: null, PATH: "${containerWorkspaceFolder}/bin:${containerEnv:PATH}", OPTS: "${containerEnv:OPTS}", MISSING: "<${containerEnv:NOPE}>", OTHER: "${containerEnv:NOPE:other}", EMPTY: "<${containerEnv:EMPTY:no}>" },
      },
    ],
  });
  assert.deepEqual(await ensureImage(repositoryWith("variables", { [CONTAINER]: '{ "image": "debian" }' })), {
    name: `${path.basename(HOME).toLowerCase()}-variables-image`,
    user: { uid: 1000, gid: 1000, home: "/home/node" },
    env: {
      KEPT: "base", CHANGED: "file", TOKEN: "<>", OLD: "<>", DEFAULT: "none",
      PATH: "/home/agent/workspace/bin:/usr/bin:/bin", OPTS: "a=b", MISSING: "<>", OTHER: "other", EMPTY: "<>",
    },
  });
});

// A container that answers setup after `ms`, and counts one more process ended for want of memory once it has when `ends`.
const answering = (exitCode: number, { ms = 0, ends = false, commands = [] as string[] } = {}) => {
  let ended = 3;
  return async (command: string) => {
    if (command.includes("memory.events")) return { stdout: `oom 9\noom_kill ${ended}\n`, exitCode: 0 };
    commands.push(command);
    if (ms) mock.timers.tick(ms);
    if (ends) ended++;
    return { stdout: "last line\n", exitCode };
  };
};
const settingUp = (setup: string, commandMinutes: number) => ({ settings: { ...example, setup, limits: { memoryGb: 1.5, cpus: 1, commandMinutes } } }) as Repository;

test("setup runs under its time limit, and one that fails gives the end of its output", async () => {
  const commands: string[] = [];
  await setUp(settingUp("echo 'a b' && true", 1.5), answering(0, { commands }));
  assert.deepEqual(commands, [`timeout -k 10 90 sh -c 'echo '\\''a b'\\'' && true' > /tmp/setup.log 2>&1; code=$?; tail -n 40 /tmp/setup.log; exit $code`]);
  await assert.rejects(setUp(settingUp("false", 15), answering(1)), new Error("setup failed with exit code 1:\nlast line"));
  await assert.rejects(setUp(settingUp("sleep 9999", 15), answering(124)), new Error("setup ran past its 15 minutes:\nlast line"));
  // One that ignores TERM ends as one that is killed for another reason does, so the time tells them apart.
  mock.timers.enable({ apis: ["Date"] });
  try {
    await assert.rejects(setUp(settingUp("trap '' TERM; sleep 9999", 15), answering(137, { ms: 900_000 })), new Error("setup ran past its 15 minutes:\nlast line"));
    await assert.rejects(setUp(settingUp("kill -9 $$", 15), answering(137, { ms: 899_999 })), new Error("setup failed with exit code 137:\nlast line"));
    await setUp(settingUp("slow-but-done", 15), answering(0, { ms: 900_000 }));
  } finally {
    mock.timers.reset();
  }
});

test("a setup that ran out of the container's memory says so, with its limit, and one that went well all the same has not", async () => {
  const outOfMemory = new Error(`the container ran out of its 1.5 GB of memory while "npm ci" ran, so what it shows is not the story's doing. Raise limits.memoryGb in ${SETTINGS_PATH}\nlast line`);
  // Killed itself, or ended by the failure of a program it had started; short of memory it can run past its time too.
  for (const exitCode of [137, 1, 124]) await assert.rejects(setUp(settingUp("npm ci", 15), answering(exitCode, { ends: true })), outOfMemory);
  await setUp(settingUp("npm ci", 15), answering(0, { ends: true }));
});
