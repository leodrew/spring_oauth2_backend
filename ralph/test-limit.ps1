#Requires -Version 5.1
# End-to-end test for ralph.ps1's usage-limit handling. Takes about 1-2 minutes.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File ralph\test-limit.ps1
#
# A fake `claude` (first on PATH) answers the first call with a usage-limit line
# whose reset is about a minute away, and the second call with the COMPLETE
# promise. ralph.ps1 runs with max_iterations = 1, so the test only passes if
# the limit hit did NOT use up that one iteration, the loop really waited, and
# the marker file was written. RALPH_DIR points ralph.ps1 at a scratch copy, so
# the real prd.json / progress.txt / .last-branch are never touched.
#
# This file must stay ASCII (Windows PowerShell 5.1 reads BOM-less .ps1 files in
# the ANSI code page), so the middle dot is built from its [char] code.

$ErrorActionPreference = 'Stop'
$ralph = Join-Path $PSScriptRoot 'ralph.ps1'
$work = Join-Path ([System.IO.Path]::GetTempPath()) ("ralph-limit-test-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
$bin = Join-Path $work 'bin'
$dir = Join-Path $work 'ralph'
New-Item -ItemType Directory -Force -Path $bin, $dir | Out-Null
$utf8 = New-Object System.Text.UTF8Encoding($false)
function Put([string]$path, [string]$text) { [System.IO.File]::WriteAllText($path, $text, $utf8) }

$fail = 0
function Check([bool]$ok, [string]$what) {
  if ($ok) { Write-Host "PASS  $what" } else { Write-Host "FAIL  $what"; $script:fail++ }
}

try {
  # --- scratch Ralph dir ------------------------------------------------------
  Put (Join-Path $dir 'prd.json') '{ "branchName": "ralph/limit-test", "userStories": [] }'
  Put (Join-Path $dir '.last-branch') "ralph/limit-test`r`n"      # same branch -> no archiving
  Put (Join-Path $dir 'progress.txt') "# Ralph Progress Log`r`n---`r`n"
  Put (Join-Path $dir 'CLAUDE.md') "fake prompt`r`n"

  # --- fake claude ------------------------------------------------------------
  $fakeJs = @'
const fs = require('fs'), path = require('path');
const counter = path.join(__dirname, 'calls.txt');
const n = (fs.existsSync(counter) ? Number(fs.readFileSync(counter, 'utf8')) : 0) + 1;
fs.writeFileSync(counter, String(n));
process.stdin.resume();                       // drain the piped prompt
process.stdin.on('end', () => {
  if (n === 1) {
    process.stdout.write('working on the story...\n' + process.env.FAKE_LIMIT_LINE + '\n');
    process.exit(1);
  }
  process.stdout.write('<promise>COMPLETE</promise>\n');
  process.exit(0);
});
'@
  Put (Join-Path $bin 'fake-claude.js') $fakeJs
  Put (Join-Path $bin 'claude.cmd') "@node `"%~dp0fake-claude.js`" %*`r`n"

  $reset = (Get-Date).AddMinutes(1)
  $resetText = $reset.ToString('h:mmtt', [System.Globalization.CultureInfo]::InvariantCulture).ToLower()
  $env:FAKE_LIMIT_LINE = "You've hit your session limit " + [char]0x00B7 + " resets $resetText"
  $env:RALPH_DIR = $dir
  $env:PATH = "$bin;$env:PATH"

  Write-Host "Fake limit line: $env:FAKE_LIMIT_LINE  (test takes ~1-2 min)"
  $started = Get-Date
  $ErrorActionPreference = 'Continue'
  $out = & powershell -NoProfile -ExecutionPolicy Bypass -File $ralph --limit-margin-minutes 0 1 2>&1 | Out-String
  $code = $LASTEXITCODE
  $ErrorActionPreference = 'Stop'
  $elapsed = (Get-Date) - $started
  Write-Host '----- ralph.ps1 output -----'
  Write-Host $out.TrimEnd()
  Write-Host '----------------------------'

  $counter = Join-Path $bin 'calls.txt'
  $calls = if (Test-Path $counter) { [int](Get-Content -Raw $counter) } else { 0 }
  $marker = Join-Path $dir '.interrupted'
  $resetMinute = $reset.Date.AddHours($reset.Hour).AddMinutes($reset.Minute)

  Check ($code -eq 0) "exit code 0 (got $code)"
  Check ($calls -eq 2) "fake claude called twice (got $calls)"
  Check (([regex]::Matches($out, 'Usage limit hit')).Count -eq 1) 'exactly one usage-limit wait reported'
  Check ($out -match 'repeating iteration 1') 'the cut-off iteration was repeated, not counted'
  Check ($out -match 'Ralph completed all tasks') 'loop completed within max_iterations = 1'
  Check ((Get-Date) -ge $resetMinute) 'did not retry before the announced reset time'
  Check (Test-Path $marker) 'marker .interrupted written (deleting it is the agent''s job)'
  if (Test-Path $marker) {
    $m = Get-Content -Raw $marker
    Check ($m -match '(?m)^base=') 'marker has a base= line'
    Check ($m -match '(?m)^kind=session') 'marker records kind=session'
  }
  Write-Host ("elapsed: {0:N0} s" -f $elapsed.TotalSeconds)
} finally {
  Remove-Item Env:FAKE_LIMIT_LINE, Env:RALPH_DIR -ErrorAction SilentlyContinue
  Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
}

if ($fail) { Write-Host "$fail check(s) FAILED"; exit 1 }
Write-Host 'All checks passed.'
exit 0
