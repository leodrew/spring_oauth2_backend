#!/usr/bin/env node
// CVE gate for the shipped (runtime-scope) Maven dependencies, using OSV.dev.
//
//   node scripts/osv-scan.mjs [--fail-on=critical|high] [--offline] [--deps-file=<path>]
//
// --deps-file reads a pre-resolved `mvn dependency:list` output instead of
// running Maven; OSV_API_URL overrides the OSV base URL. Both exist so the
// exit-code contract can be tested offline (scripts/osv-scan.test.mjs,
// `node --test scripts/osv-scan.test.mjs`).
//
// Why this exists: `mvn -P security-scan verify` (OWASP dependency-check)
// needs an NVD API key, which not every machine has — so it cannot be the gate
// that every story must pass. OSV.dev needs no key and indexes the GitHub
// Advisory Database, whose `database_specific.severity` is what we gate on.
//
// Exit codes (the contract callers rely on):
//   0  clean: no finding at or above --fail-on
//   1  at least one finding at or above --fail-on (default: CRITICAL), or an
//      advisory with no severity rating (UNKNOWN). Unrated fails CLOSED: an
//      advisory we cannot rank might be critical, so it must be triaged by
//      hand, never waved through.
//   2  Maven or OSV could not be reached / answered garbage. A failure to
//      LOOK is never reported as clean — "no data" and "no vulns" must not
//      share an exit code, or a network blip silently passes the gate.
//
// Privacy: the only thing sent anywhere is public Maven coordinates
// (group:artifact + version). No tokens, env vars or repo content.
//
// Node 18+ (global fetch), no npm dependencies.

import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const OSV = process.env.OSV_API_URL || 'https://api.osv.dev/v1';
const SEVERITIES = ['CRITICAL', 'HIGH', 'MODERATE', 'LOW', 'UNKNOWN'];
const RANK = Object.fromEntries(SEVERITIES.map((s, i) => [s, i]));

class ScanError extends Error {}

function parseArgs(argv) {
  const opts = { failOn: 'CRITICAL', offline: false, depsFile: null };
  for (const arg of argv) {
    if (arg === '--offline') opts.offline = true;
    else if (arg.startsWith('--deps-file=')) opts.depsFile = arg.slice('--deps-file='.length);
    else if (arg.startsWith('--fail-on=')) {
      const level = arg.slice('--fail-on='.length).toUpperCase();
      if (level !== 'CRITICAL' && level !== 'HIGH') {
        throw new ScanError(`--fail-on must be critical or high, got "${level.toLowerCase()}"`);
      }
      opts.failOn = level;
    } else {
      throw new ScanError(`unknown argument "${arg}" (usage: node scripts/osv-scan.mjs [--fail-on=critical|high] [--offline] [--deps-file=<path>])`);
    }
  }
  return opts;
}

// --- 1. Resolve the shipped dependency set via Maven ----------------------

function listRuntimeDependencies(backendDir, offline) {
  const tmp = mkdtempSync(join(tmpdir(), 'osv-scan-'));
  const outFile = join(tmp, 'deps.txt');
  try {
    const args = ['-B', '-q', ...(offline ? ['-o'] : []),
      'dependency:list', '-DincludeScope=runtime', `-DoutputFile=${outFile}`];
    // mvn is a .cmd on Windows, which spawn can only run through a shell —
    // and a shell gets ONE pre-quoted command line (args + shell is deprecated).
    const opts = { cwd: backendDir, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] };
    const res = process.platform === 'win32'
      ? spawnSync(['mvn.cmd', ...args].map(quoteForCmd).join(' '), { ...opts, shell: true })
      : spawnSync('mvn', args, opts);
    if (res.error) throw new ScanError(`could not run Maven: ${res.error.message}`);
    if (res.status !== 0) {
      throw new ScanError(`Maven dependency:list failed (exit ${res.status}):\n${(res.stdout || '') + (res.stderr || '')}`.trim());
    }
    return parseDependencyList(readFileSync(outFile, 'utf8'));
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
}

// Quote only what needs it: mvn.cmd's own argument handling breaks when plain
// flags like "-B" arrive quoted (exit 1, no output at all).
function quoteForCmd(arg) {
  return /[\s"&|<>^()]/.test(arg) ? `"${arg}"` : arg;
}

// Lines look like "   group:artifact:type[:classifier]:version:scope[ -- module x]".
export function parseDependencyList(text) {
  const deps = new Map();
  for (const raw of text.split(/\r?\n/)) {
    const line = raw.replace(/ -- .*$/, '').trim();
    const parts = line.split(':');
    if (parts.length < 5 || line.includes(' ')) continue;
    const [group, artifact] = parts;
    const version = parts[parts.length - 2];
    deps.set(`${group}:${artifact}@${version}`, { name: `${group}:${artifact}`, version });
  }
  return [...deps.values()];
}

// --- 2. Ask OSV ------------------------------------------------------------

async function osvJson(url, init) {
  let res;
  try {
    res = await fetch(url, init);
  } catch (e) {
    throw new ScanError(`OSV unreachable (${url}): ${e.cause?.message || e.message}`);
  }
  if (!res.ok) throw new ScanError(`OSV answered HTTP ${res.status} for ${url}`);
  try {
    return await res.json();
  } catch (e) {
    throw new ScanError(`OSV returned invalid JSON for ${url}: ${e.message}`);
  }
}

const postJson = (url, body) => osvJson(url, {
  method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body),
});

// Returns, per dependency, the list of advisory ids affecting it.
async function queryBatch(deps) {
  const query = (d, page_token) => ({
    package: { ecosystem: 'Maven', name: d.name }, version: d.version,
    ...(page_token ? { page_token } : {}),
  });
  const body = await postJson(`${OSV}/querybatch`, { queries: deps.map((d) => query(d)) });
  if (!Array.isArray(body.results) || body.results.length !== deps.length) {
    throw new ScanError('OSV querybatch returned an unexpected result shape');
  }
  const ids = [];
  for (let i = 0; i < deps.length; i++) {
    let result = body.results[i];
    const found = (result.vulns || []).map((v) => v.id);
    // Rare: a package with very many advisories is paginated.
    while (result.next_page_token) {
      const next = await postJson(`${OSV}/querybatch`, { queries: [query(deps[i], result.next_page_token)] });
      result = next.results?.[0] || {};
      found.push(...(result.vulns || []).map((v) => v.id));
    }
    ids.push([...new Set(found)]);
  }
  return ids;
}

async function mapLimit(items, limit, fn) {
  const out = new Array(items.length);
  let next = 0;
  const worker = async () => {
    while (next < items.length) {
      const i = next++;
      out[i] = await fn(items[i]);
    }
  };
  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, worker));
  return out;
}

function fixedVersions(vuln, pkgName) {
  const fixed = new Set();
  for (const aff of vuln.affected || []) {
    if (aff.package?.name !== pkgName) continue;
    for (const range of aff.ranges || []) {
      for (const ev of range.events || []) if (ev.fixed) fixed.add(ev.fixed);
    }
  }
  return fixed.size ? [...fixed].join(', ') : 'no fix';
}

function readDepsFile(path) {
  try {
    return readFileSync(path, 'utf8');
  } catch (e) {
    throw new ScanError(`cannot read --deps-file ${path}: ${e.message}`);
  }
}

function severityOf(vuln) {
  const s = String(vuln.database_specific?.severity || '').toUpperCase();
  return s in RANK ? s : 'UNKNOWN';
}

// --- 3. Report -------------------------------------------------------------

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
  const deps = opts.depsFile
    ? parseDependencyList(readDepsFile(opts.depsFile))
    : listRuntimeDependencies(join(repoRoot, 'backend'), opts.offline);
  if (deps.length === 0) throw new ScanError('Maven listed no runtime dependencies — refusing to report clean');

  const idsPerDep = await queryBatch(deps);
  const uniqueIds = [...new Set(idsPerDep.flat())];
  const vulns = new Map(
    (await mapLimit(uniqueIds, 8, (id) => osvJson(`${OSV}/vulns/${encodeURIComponent(id)}`)))
      .map((v, i) => [uniqueIds[i], v]));

  const findings = [];
  deps.forEach((dep, i) => {
    for (const id of idsPerDep[i]) {
      const v = vulns.get(id);
      const cve = [v.id, ...(v.aliases || [])].find((a) => a.startsWith('CVE-')) || '-';
      findings.push({ severity: severityOf(v), id, cve, pkg: `${dep.name}@${dep.version}`, fixed: fixedVersions(v, dep.name) });
    }
  });
  findings.sort((a, b) => RANK[a.severity] - RANK[b.severity] || a.pkg.localeCompare(b.pkg) || a.id.localeCompare(b.id));

  console.log(`Scanned ${deps.length} runtime dependencies against OSV.dev (fail-on: ${opts.failOn})`);
  for (const f of findings) console.log(`${f.severity} | ${f.id} | ${f.cve} | ${f.pkg} | fixed in ${f.fixed}`);
  const counts = Object.fromEntries(SEVERITIES.map((s) => [s, 0]));
  for (const f of findings) counts[f.severity]++;
  console.log(`Summary: ${SEVERITIES.map((s) => `${s}=${counts[s]}`).join(' ')}`);

  const failing = findings.filter((f) => RANK[f.severity] <= RANK[opts.failOn]).length;
  const unrated = counts.UNKNOWN;
  if (failing > 0 || unrated > 0) {
    if (failing > 0) console.log(`FAIL: ${failing} finding(s) at or above ${opts.failOn}`);
    if (unrated > 0) console.log(`FAIL: ${unrated} finding(s) with no severity rating (UNKNOWN) — triage them by hand`);
    return 1;
  }
  console.log(`OK: nothing at or above ${opts.failOn}`);
  return 0;
}

main().then(
  (code) => { process.exitCode = code; },
  (e) => {
    console.error(`osv-scan: ${e instanceof ScanError ? e.message : (e.stack || e)}`);
    process.exitCode = 2;
  },
);
