---
name: committee-vote
description: "Use when a change (a Ralph story, branch, or PR) has already passed code-review and needs a final pass/fail gate before it is marked complete — e.g. before `node ralph/story.js pass`, before merging, or when asked to \"vote on\", \"run the committee\", or \"get a second opinion gate\" on the changes since a fixed point."
---

# Committee vote

Final gate: three reviewers with **different lenses** judge the same diff independently, each casts a
ballot, and a fixed rule counts the ballots. This is the *Voting* variant of the parallelization
workflow in Anthropic's [Building effective agents](https://www.anthropic.com/research/building-effective-agents)
("Running the same task multiple times to get diverse outputs"), applied to code review.

It is **not** a replacement for `code-review`. `code-review` finds problems and feeds a fix loop;
the committee answers one question once that loop is clean: *may this be marked done?*

## Inputs

- **Fixed point** `BASE` (commit before the change's first commit). Required.
- **Story / issue ID** and its acceptance criteria (for Ralph: `node ralph/story.js show <ID>`).
- **Spec file and ledger**, if the work has them (Ralph: named in the PRD `description`).

## Process

### 1. Pin the diff

```bash
git rev-parse <BASE>                 # must resolve
git diff --stat <BASE>...HEAD        # must be non-empty
git log --oneline <BASE>..HEAD
```

A bad ref or empty diff fails here — report it and stop; do not launch voters.

### 2. Launch three voters in parallel

Issue all three sub-agent calls in **one message**, foreground, each with a fresh context. Voters
must not see each other's output — independence is the point. Every prompt contains: the diff
command, the commit list, the acceptance criteria, the spec/ledger paths (or "none"), the voter's
lens below, and the **ballot contract** from step 3 pasted verbatim.

| Voter | Lens | Must actually do |
|---|---|---|
| **Spec** | Does the diff do what the story / spec / ledger rows ask — no less, no more? | For every ledger row the story lists, WebFetch its official URL and confirm the quoted text appears on the page, quoted only to a real sentence boundary. Each acceptance criterion: met / not met, with the hunk. |
| **Repo rules** | Does the diff follow this repo's written rules? | Read `CLAUDE.md` (repo root), `ralph/patterns.md`, and any `CLAUDE.md` in touched directories. Check the rules that apply to what changed — e.g. manifest change ⇒ `scripts/validate.sh` assertion in the same commit; ConfigMap assertions parse YAML, not grep; ConfigMap content change ⇒ `config-hash` re-synced. Run `bash scripts/validate.sh` and report its exit code. |
| **Adversary** | Assume the change should be rejected; find the evidence. | Look for what the other two lenses miss: a check that can never FAIL (reverse-test it mentally or for real, then restore), a claim not backed by a source, a silent behaviour change, a rule satisfied in letter but not in spirit. Approve only if the search comes up empty. |

### 3. Ballot contract (paste into every voter prompt)

> Reply with exactly this shape and nothing else:
>
> ```
> VOTE: APPROVE | REJECT
> FINDINGS:
> - [Important] <path>:<line> — <what is wrong> — evidence: "<verbatim quote from the diff, file, or fetched page>"
> - [Nit] <path>:<line> — <what is wrong>
> ```
>
> `FINDINGS: none` if there are none. **Important** = would break behaviour, misstate a source,
> breach a written repo rule, or fail an acceptance criterion. Everything else (style, wording,
> naming, "could be clearer") is a **Nit**. Under 300 words.

### 4. Count

For each ballot, an `[Important]` finding is **valid** only if it has a `path:line` **and** a quoted
`evidence:` string. Downgrade any other `[Important]` to a Nit — a veto must be checkable.

| Result | Rule |
|---|---|
| **PASS** | ≥ 2 of 3 ballots `APPROVE` **and** zero valid Important findings across all ballots |
| **FAIL** | anything else |

A ballot that does not follow the contract (no `VOTE:` line) counts as `REJECT` with no findings;
say which voter it was. Nits never change the result.

### 5. Report

Print the three ballots verbatim under `## Spec voter`, `## Repo-rules voter`, `## Adversary voter`.
Do not merge, dedupe, or rerank them. Then list the valid vetoes (voter, `path:line`, one line each),
then the final line exactly:

```
COMMITTEE: PASS (3/3 approve, 0 vetoes)
COMMITTEE: FAIL (2/3 approve, 1 veto)
```

## In the Ralph loop

Run after `code-review` is clean (`ralph/CLAUDE.md` step 11.5), with the same `BASE`.

- **PASS** → continue to `story.js pass`.
- **FAIL** → fix the valid vetoes only, `bash scripts/validate.sh`, commit
  `fix: <ID> - address committee`, vote again from the same `BASE`. **At most two votes.**
- **Still FAIL** → do not pass the story; write the vetoes into its notes
  (`node ralph/story.js note <ID> <<'EOF' ... EOF`), log it in `progress.txt`, end the iteration.

## Common mistakes

| Mistake | Why it breaks the vote |
|---|---|
| Launching voters one after another, or showing one voter another's ballot | Later voters anchor on earlier ones; you get one opinion three times. |
| Giving all three voters the same lens | That is re-sampling, not a committee — the three perspectives are what catches different failures. |
| Counting an Important finding with no `path:line` / quote | Lets a voter block on an impression the fixer cannot act on. Downgrade it. |
| Fixing Nits after a FAIL | Scope creep inside the gate; fix only the vetoes. |
| Running the committee instead of `code-review` | Ballots are terse by design; the review loop is where detailed findings come from. |
