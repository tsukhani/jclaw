import { git } from "./settings.ts";

// A repair round answers a red gate, so a test it changes can be one it made easier to pass. The factory cannot tell that
// from a repair the test needed: it names each such test on the ticket, and leaves the merge to the operator.

// The names test runners look for by default, and the folders tests are kept in. Tests kept in the file they test, as
// Rust's can be, have no name of their own and are missed.
const NAMES = [
  /(^|\/)([^/]*[._-])?(tests?|__tests__|e2e)\//i,
  /(^|\/)spec\//i,
  /[a-z0-9]Tests?\//,
  /(^|\/)(test_[^/]*|tests?\.[^/]+)$/i,
  /[._-](test|spec)\.[^/]+$/i,
  /[a-z0-9](Tests?|Spec)\.[^/.]+$/,
];
export const isTest = (file: string): boolean => NAMES.some((name) => name.test(file));

// The branch's head before a repair round and after it, which has none while the round runs or when it was cut off.
export type Repair = { from: string; to?: string };

// Tests of `base` that a repair round changed or deleted and that `commit` does not have as `base` does.
export const repairedTests = (clone: string, base: string, commit: string, repairs: Repair[]): string[] => {
  const files = (...args: string[]) => git(clone, "diff", "--name-only", "--no-renames", "-z", ...args).split("\0").filter(isTest);
  const inRepairs = new Set(repairs.flatMap(({ from, to }) => files(from, to ?? commit)));
  return files("--diff-filter=a", `${base}...${commit}`).filter((file) => inRepairs.has(file));
};
