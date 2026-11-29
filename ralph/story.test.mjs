// Contract of ralph/story.js, tested at its CLI seam:  node --test ralph/story.test.mjs
// RALPH_PRD points it at a scratch prd.json, so the real one is never touched.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'story.js');

function prd(stories) {
  const f = join(mkdtempSync(join(tmpdir(), 'story-test-')), 'prd.json');
  writeFileSync(f, JSON.stringify({ project: 'p', branchName: 'ralph/x', description: 'd', userStories: stories }, null, 2) + '\n');
  return f;
}
const s = (id, priority, passes = false) => ({
  id, title: `Title ${id}`, description: `Desc ${id}`,
  acceptanceCriteria: [`crit ${id}`, 'Tests pass'], priority, passes, notes: '',
});
function run(file, args, input) {
  const r = spawnSync(process.execPath, [SCRIPT, ...args], { env: { ...process.env, RALPH_PRD: file }, input, encoding: 'utf8' });
  return { code: r.status, out: r.stdout + r.stderr };
}

test('next picks the lowest priority number that has not passed', () => {
  const f = prd([s('US-002', 2), s('US-001', 1, true), s('US-003', 3)]);
  const r = run(f, ['next']);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /^US-002 Title US-002/);
});

test('next reports completion with exit 0 and the COMPLETE word', () => {
  const r = run(prd([s('US-001', 1, true)]), ['next']);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /ALL STORIES PASS/);
});

test('show prints title, description and every criterion', () => {
  const r = run(prd([s('US-001', 1)]), ['show', 'US-001']);
  assert.equal(r.code, 0, r.out);
  for (const want of ['US-001', 'Title US-001', 'Desc US-001', 'crit US-001', 'Tests pass']) assert.ok(r.out.includes(want), want);
});

test('pass flips only that story and keeps the file formatting', () => {
  const f = prd([s('US-001', 1), s('US-002', 2)]);
  assert.equal(run(f, ['pass', 'US-001']).code, 0);
  const text = readFileSync(f, 'utf8');
  const p = JSON.parse(text);
  assert.deepEqual(p.userStories.map((x) => x.passes), [true, false]);
  assert.ok(text.endsWith('}\n') && text.includes('\n  "userStories"'), 'two-space JSON with trailing newline');
});

test('note appends stdin to the story notes', () => {
  const f = prd([s('US-001', 1)]);
  assert.equal(run(f, ['note', 'US-001'], 'first\n').code, 0);
  assert.equal(run(f, ['note', 'US-001'], 'second\n').code, 0);
  assert.equal(JSON.parse(readFileSync(f, 'utf8')).userStories[0].notes, 'first\nsecond');
});

test('an unknown story id is an error, not a silent no-op', () => {
  const f = prd([s('US-001', 1)]);
  const r = run(f, ['pass', 'US-999']);
  assert.notEqual(r.code, 0);
  assert.equal(JSON.parse(readFileSync(f, 'utf8')).userStories[0].passes, false);
});
