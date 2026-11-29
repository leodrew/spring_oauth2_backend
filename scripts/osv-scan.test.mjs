// Exit-code contract of scripts/osv-scan.mjs, tested at its CLI seam.
//
//   node --test scripts/
//
// The script runs as a child process against a local stub of the OSV API
// (OSV_API_URL) and a pre-resolved dependency list (--deps-file), so no network
// and no Maven are needed. What this catches: a gate that exits 0 when it must
// not (an unrated advisory, a failure to look). What it misses: OSV changing
// its real response shape — only the live scan sees that.

import { test, after } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { execFile } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'osv-scan.mjs');
const work = mkdtempSync(join(tmpdir(), 'osv-scan-test-'));

// Stub OSV: package name -> advisories; /vulns/<id> serves the advisory.
let advisories = {};      // { 'g:a': [ { id, database_specific?, ... } ] }
let failWith = null;      // HTTP status to answer every request with, or null
const server = createServer((req, res) => {
  let body = '';
  req.on('data', (c) => { body += c; });
  req.on('end', () => {
    if (failWith) { res.writeHead(failWith); res.end(); return; }
    res.setHeader('content-type', 'application/json');
    if (req.url === '/querybatch') {
      const { queries } = JSON.parse(body);
      res.end(JSON.stringify({ results: queries.map((q) => ({
        vulns: (advisories[q.package.name] || []).map((v) => ({ id: v.id })),
      })) }));
      return;
    }
    const id = decodeURIComponent(req.url.replace('/vulns/', ''));
    const v = Object.values(advisories).flat().find((a) => a.id === id);
    if (!v) { res.writeHead(404); res.end(); return; }
    res.end(JSON.stringify(v));
  });
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const api = `http://127.0.0.1:${server.address().port}`;
after(() => server.close());

function depsFile(lines) {
  const f = join(work, `deps-${Math.random().toString(36).slice(2)}.txt`);
  writeFileSync(f, lines.map((l) => `   ${l}`).join('\n'));
  return f;
}

const ONE_DEP = ['org.example:lib:jar:1.0.0:compile'];

function scan(args, { deps = ONE_DEP } = {}) {
  return new Promise((resolve) => {
    execFile(process.execPath, [SCRIPT, `--deps-file=${depsFile(deps)}`, ...args],
      { env: { ...process.env, OSV_API_URL: api } },
      (err, stdout, stderr) => resolve({ code: err ? err.code : 0, out: stdout + stderr }));
  });
}

function given(vulns, status = null) { advisories = { 'org.example:lib': vulns }; failWith = status; }
const adv = (id, severity) => ({
  id, aliases: [`CVE-${id}`],
  ...(severity ? { database_specific: { severity } } : {}),
});

test('no advisories: exit 0', async () => {
  given([]);
  const r = await scan([]);
  assert.equal(r.code, 0, r.out);
});

test('a CRITICAL advisory: exit 1', async () => {
  given([adv('GHSA-crit', 'CRITICAL')]);
  const r = await scan([]);
  assert.equal(r.code, 1, r.out);
});

test('a HIGH advisory passes the default gate but fails --fail-on=high', async () => {
  given([adv('GHSA-high', 'HIGH')]);
  assert.equal((await scan([])).code, 0);
  assert.equal((await scan(['--fail-on=high'])).code, 1);
});

test('an advisory with no severity rating fails closed: exit 1', async () => {
  given([adv('GHSA-unrated', null)]);
  const r = await scan([]);
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /UNKNOWN/);
});

test('OSV answering an error is never clean: exit 2', async () => {
  given([], 503);
  const r = await scan([]);
  assert.equal(r.code, 2, r.out);
});

test('an empty dependency list is never clean: exit 2', async () => {
  given([]);
  const r = await scan([], { deps: [] });
  assert.equal(r.code, 2, r.out);
});
