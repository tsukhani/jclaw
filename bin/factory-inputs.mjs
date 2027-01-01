// The files the software factory's own checks read, `pnpm run check` in .sandcastle/, as git pathspecs: a change to one
// can turn a check, so `./jclaw.sh land` runs them for it. A file that only has to be there, such as jclaw.sh, is none:
// land-checks.mjs finds those by what is deleted. settings.check.ts fails when a check names a file to read that is missing
// here.
export const FACTORY_INPUTS = [
  ".sandcastle",
  ".software-factory.json",
  // Must not be there: an agent on the operator's machine would start what it names.
  ".mcp.json",
  // What it copies into the image must be among the settings file's sensitive paths.
  ".devcontainer/Dockerfile",
  // What first-repositories.json runs around a merge, all it imports, and the Jenkins it is run against.
  "bin/main-build.mjs",
  "bin/candidate-vouch.mjs",
  "bin/jenkins-results.mjs",
  "bin/jenkins-stub.mjs",
  // The gate's command finds each test in bin/ by itself, but none in a folder there.
  ":(glob)bin/*/**/*.test.mjs",
  "bin/factory-inputs.mjs",
];
