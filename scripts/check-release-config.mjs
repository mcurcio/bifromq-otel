// Checks .releaserc.json with the release tools themselves (usage: node scripts/check-release-config.mjs,
// after npm ci): each commit type gives the release CONTRIBUTING.md's table promises, and the release
// notes render. CI runs it on every pull request, so a broken rule or tool update fails there, not in the
// release job on main.
import { readFileSync } from "node:fs";
import { analyzeCommits } from "@semantic-release/commit-analyzer";
import { generateNotes } from "@semantic-release/release-notes-generator";

const { plugins } = JSON.parse(readFileSync(new URL("../.releaserc.json", import.meta.url), "utf8"));
const options = (name) => plugins.find((plugin) => plugin[0] === name)[1];
const cwd = process.cwd();
const logger = { log() {}, error: console.error };
const commit = (message) => ({ message, hash: "0".repeat(40), committerDate: "2000-01-01" });

const expected = [
  ["fix: x", "patch"],
  ["perf: x", "patch"],
  ["feat: x", "minor"],
  ["feat!: x", "major"],
  ["refactor!: x", "major"],
  ["fix: x\n\nBREAKING CHANGE: y", "major"],
  ["build(deps): x", "patch"],
  ["build(deps)!: x", "major"],
  ["build(deps): x\n\nBREAKING CHANGE: y", "major"],
  ...["docs", "test", "ci", "chore", "refactor"].map((type) => [`${type}: x`, null]),
];
let failed = false;
for (const [message, want] of expected) {
  const got = await analyzeCommits(options("@semantic-release/commit-analyzer"), { commits: [commit(message)], logger, cwd });
  if (got !== want) {
    failed = true;
    console.error(`FAIL: ${JSON.stringify(message)} releases ${got}, not ${want}`);
  }
}

const notes = await generateNotes(options("@semantic-release/release-notes-generator"), {
  commits: [commit("feat: a new metric"), commit("build(deps): a new library")],
  lastRelease: { gitTag: "v1.0.0", version: "1.0.0" },
  nextRelease: { gitTag: "v1.1.0", version: "1.1.0" },
  options: { repositoryUrl: "https://github.com/example/example" },
  cwd,
});
for (const want of ["Features", "a new metric", "Dependencies", "a new library"]) {
  if (!notes.includes(want)) {
    failed = true;
    console.error(`FAIL: the release notes lack ${JSON.stringify(want)}:\n${notes}`);
  }
}
if (failed) process.exit(1);
console.log("OK: the release rules and the release notes are as documented");
