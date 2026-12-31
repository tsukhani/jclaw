// A story's key inside the factory. contract.ts, StoryKey, says why a key splits in only one way.
import type { StoryKey } from "./contract.ts";

// `ticket` is the source's own key: LF-5, or GH-15 for a GitHub issue.
export const storyKey = (repository: string, ticket: string): StoryKey => `${repository}-${ticket}` as StoryKey;

// undefined for a key without a repository, such as OPS-7 of a project no repository names.
export const splitKey = (key: string): { repository: string; ticket: string } | undefined => {
  const parts = key.match(/^([a-z][a-z0-9-]*)-([A-Z][A-Z0-9_]*-\d+)$/);
  return parts ? { repository: parts[1], ticket: parts[2] } : undefined;
};
