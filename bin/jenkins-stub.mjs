// A local HTTP stub of Jenkins for the bin/ tests that read one, so none reaches the real Jenkins or ~/.claude.json.

import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";

/**
 * Runs {@code body} against a Jenkins that answers each path of {@code routes} with its JSON, with the status when it
 * is a number, as text when it is a string, or with what it returns when it is a function, and any other with 404. A job's builds are cut to the range the request asks for, as Jenkins cuts
 * them. {@code body} gets the {@code config} file naming the stub and the urls it has {@code seen}.
 */
export async function withJenkins(routes, body) {
  const seen = [];
  const server = createServer((req, res) => {
    seen.push(req.url);
    const route = routes[req.url.split("?")[0]];
    const answer = typeof route === "function" ? route(req) : route;
    if (answer === undefined || typeof answer === "number") {
      res.writeHead(answer ?? 404).end();
      return;
    }
    if (typeof answer === "string") {
      res.writeHead(200, { "Content-Type": "text/plain" }).end(answer);
      return;
    }
    const count = req.url.match(/\{0,(\d+)\}$/)?.[1];
    const sent = answer.builds && count ? { ...answer, builds: answer.builds.slice(0, Number(count)) } : answer;
    res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(sent));
  });
  await new Promise((ready) => server.listen(0, "127.0.0.1", ready));
  const dir = mkdtempSync(join(tmpdir(), "jenkins-stub-"));
  try {
    const config = join(dir, "claude.json");
    const url = `http://127.0.0.1:${server.address().port}/mcp-server/mcp`;
    writeFileSync(config, JSON.stringify({ mcpServers: { jenkins: { args: ["mcp-remote", url, "--header", "Authorization: Basic dGVzdA=="] } } }));
    await body({ config, seen });
  } finally {
    await new Promise((closed) => server.close(closed));
    rmSync(dir, { recursive: true, force: true });
  }
}
