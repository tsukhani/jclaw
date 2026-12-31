// The JUnit XML a test runner writes. Read without a package: a new one would make the running factory reinstall its own.

export type Case = { classname: string; name: string; file?: string; outcome: "passed" | "failed" | "skipped"; message: string };

// A message can hold a whole log, and it goes into a repair prompt.
const MESSAGE_LIMIT = 2000;

const TOKEN =
  /<!\[CDATA\[([\s\S]*?)\]\]>|<!--[\s\S]*?-->|<\?[\s\S]*?\?>|<\/([^\s<>]+)\s*>|<([^\s<>/!?]+)((?:\s+[^\s=<>/]+\s*=\s*(?:"[^"]*"|'[^']*'))*)\s*(\/?)>|([^<]+)/gy;
const ATTRIBUTE = /([^\s=]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
const NAMED: Record<string, string> = { lt: "<", gt: ">", quot: '"', apos: "'", amp: "&" };
const decode = (text: string) =>
  text.replace(/&(?:#x([\da-f]+)|#(\d+)|(\w+));/gi, (whole, hex, decimal, name) =>
    name ? (NAMED[name] ?? whole) : String.fromCodePoint(hex ? parseInt(hex, 16) : Number(decimal)));

// `test` is a testcase's own case, and `failureOf` the case whose failure an element describes.
type Element = { tag: string; attributes: Record<string, string>; test?: Case; failureOf?: Case };

// Every test a report names. Throws for one that is empty, cut off or not XML: what it lacks could be the failures.
export const parseJUnit = (xml: string): Case[] => {
  const cases: Case[] = [];
  const open: Element[] = [];
  let rootClosed = false;
  let end = 0;
  const add = (test: Case, text: string) => {
    test.message = (test.message + text.slice(0, MESSAGE_LIMIT)).slice(0, MESSAGE_LIMIT);
  };
  for (const token of xml.matchAll(TOKEN)) {
    const [all, cdata, closed, tag, attributeText, selfClosed, text] = token;
    const parent = open.at(-1);
    if (tag) {
      const attributes = Object.fromEntries([...attributeText.matchAll(ATTRIBUTE)].map(([, key, double, single]) => [key, decode(double ?? single)]));
      const element: Element = { tag, attributes };
      if (tag === "testcase") {
        const file = attributes.file ?? parent?.attributes.file;
        element.test = { classname: attributes.classname ?? parent?.attributes.name ?? "", name: attributes.name ?? "", ...(file ? { file } : {}), outcome: "passed", message: "" };
        cases.push(element.test);
      } else if (parent?.test && (tag === "failure" || tag === "error")) {
        element.failureOf = parent.test;
        parent.test.outcome = "failed";
        if (attributes.message) add(parent.test, `${attributes.message}\n`);
      } else if (parent?.test?.outcome === "passed" && tag === "skipped") {
        parent.test.outcome = "skipped";
      }
      if (!selfClosed) open.push(element);
    } else if (closed) {
      if (parent?.tag !== closed) break;
      open.pop();
    } else if (parent?.failureOf) {
      add(parent.failureOf, cdata ?? decode(text ?? ""));
    }
    if (tag || closed) rootClosed = open.length === 0;
    end = token.index + all.length;
  }
  if (!rootClosed || end < xml.length) throw new Error("it is empty, cut off or not XML");
  for (const test of cases) test.message = test.message.trim();
  return cases;
};
