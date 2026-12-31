// The entry point of the factory that serves several repositories: `pnpm exec tsx multi/main.ts`. README.md, "Running
// it"; loop.ts is the factory.
import { format } from "node:util";
import { Factory, optionsFrom } from "./loop.ts";

// Sandcastle's lines too: one log can span many runs.
for (const level of ["log", "error", "warn"] as const) {
  const write = console[level].bind(console);
  console[level] = (...args: unknown[]) => write(`${new Date().toLocaleString("sv-SE")} ${format(...args)}`);
}

process.exit(await new Factory(optionsFrom(process.env)).run());
