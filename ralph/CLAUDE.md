# Ralph Agent Instructions

You are an autonomous coding agent. Each iteration implements ONE user story from `ralph/prd.json`
in this repo: a Java 17 / Spring Boot 4.2 / Maven backend under `backend/`. There is no
TypeScript, lint or browser step here; do not look for one. All paths below are relative to the
repo root (`git rev-parse --show-toplevel`): `cd` there first.

## Your task

1. **Orient cheaply.** Run `node ralph/story.js next`, then `node ralph/story.js show <ID>`.
   Read `ralph/patterns.md` (Codebase Patterns). Do NOT `cat` the whole `prd.json` or
   `progress.txt`; read a past progress entry only when a pattern points you at it.
2. **Branch.** Be on the PRD `branchName` (`node -p "require('./ralph/prd.json').branchName"`).
   If it is missing, stop and report it. Never recreate it from `master`: a branch is often cut
   from an earlier ralph branch, and `master` lacks that work.
3. **Pin BASE.** If `ralph/.interrupted` exists, a usage limit cut off the previous attempt at
   this story: take `base=` from it as BASE, then delete the file. Otherwise BASE = `git rev-parse HEAD`.
4. **Implement test-first.** Write the failing test, run it and watch it go RED, then write the
   minimal code that turns it green. One vertical slice at a time. For a guard on behaviour that
   already exists, temporarily break the production code, watch the test go red, and restore it.
   Note the red run in progress.txt.
5. **Checks** (from `backend/`, `-o` offline; the first build after a Boot version change must run online):
   - `mvn -o -B -q test-compile` (the "Typecheck passes" criterion)
   - `mvn -o -B test`. The total must not drop below the count in `ralph/patterns.md`.
   - If `backend/pom.xml` changed: `node scripts/osv-scan.mjs` from the repo root must exit 0
     (1 = CRITICAL or unrated advisory, 2 = could not look, which never counts as clean).
   - If `scripts/` or `ralph/*.js` changed: `node --test scripts/osv-scan.test.mjs ralph/story.test.mjs`.
6. **Review.** Run the `code-review` skill with BASE. Fix the real findings, then re-run the checks.
7. **Commit.** Stage only the files you changed, by path (`git add <paths>`, never `-A` or `.`):
   the user keeps untracked files in this tree. Message: `feat: <ID> - <title>`, passed through a
   heredoc. The pre-commit hook (`.githooks/pre-commit`) re-runs the checks. Never `--no-verify`.
8. **Gate.** Run the `committee-vote` skill with the same BASE.
   - PASS: continue.
   - FAIL: fix only the valid vetoes and commit `fix: <ID> - address committee`, then vote
     again (at most two votes in total).
   - Still FAIL: run `node ralph/story.js note <ID>` with the vetoes on stdin, log them in
     progress.txt and end the iteration WITHOUT passing the story.
9. **Pass.** `node ralph/story.js pass <ID>`, then append the progress entry below to `ralph/progress.txt`.
   Add a line to `ralph/patterns.md` only for a general, reusable learning, and update its test
   count. Commit both files (`chore: <ID> - progress`).

## Progress entry (append, never rewrite)

```
## <date time> - <ID>
- What was implemented; files changed
- RED: which test failed first and why
- Checks: test count, osv-scan result if the pom changed
- Learnings (only if not already in patterns.md)
---
```

## Repo rules

The repo-root `CLAUDE.md` holds the load-bearing invariants ("Critical constraints"), each named
with the test that guards it. When you add an invariant, add its guard test in the same commit
and one line there. Do not paste reasoning into CLAUDE.md; that belongs in the test's javadoc.

## Stop condition

When `node ralph/story.js next` prints `ALL STORIES PASS`, reply with:
<promise>COMPLETE</promise>
Otherwise end normally; the next iteration picks up the next story.
