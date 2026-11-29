#Requires -Version 5.1
# Ralph Wiggum - Long-running AI agent loop (Windows port of ralph.sh)
# Usage: .\ralph.ps1 [--tool claude|amp] [--model <alias|id>] [--effort <level>] [--dry-run] [max_iterations]
#
#   --model    passed through to `claude --model` (e.g. opus, sonnet, fable, or a full model id)
#   --effort   passed through to `claude --effort`: low | medium | high | xhigh | max
#   --dry-run  print the resolved command line and exit without running anything
#
# Usage limits: when an iteration ends with "You've hit your ... limit <dot> resets <time>",
# the loop waits until the reset (+ margin) and repeats that iteration; it does not
# count toward max_iterations. A ralph/.interrupted marker carries the review BASE
# to the repeated iteration (see ralph/CLAUDE.md step 3).
#   --limit-margin-minutes N  wait N min past the announced reset (default 3)
#   --recheck-minutes N       reset time not understood -> retry every N min (default 15)
#   --max-wait-hours N        stop (exit 2) if a single wait is longer (default 168)
#   --max-limit-hits N        stop (exit 2) after N limit hits in a row (default 20)
#   --self-test               run the limit-parsing tests and exit
# Exit codes: 0 all stories complete, 1 max iterations reached, 2 usage-limit wait cap hit.
#
# Example: .\ralph.ps1 --model opus --effort high 30

# Emulate `set -e`. Relaxed around the AI tool invocation below.
$ErrorActionPreference = 'Stop'

# --- Helpers ---------------------------------------------------------------

# Windows PowerShell 5.1 writes a BOM with `Set-Content -Encoding utf8` and
# defaults `Add-Content` to the ANSI code page. progress.txt is appended to by
# every iteration, so pin everything to UTF-8 without BOM.
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

# The same shell pipes text to native commands as ASCII by default (non-ASCII
# prompt text would reach the AI CLI as "?") and decodes the CLI's output with
# the OEM code page. Pin both directions to UTF-8. (PowerShell still prepends a
# BOM to the piped stdin; that is unavoidable here and harmless to the CLI.)
$OutputEncoding = $Utf8NoBom
try { [Console]::OutputEncoding = $Utf8NoBom } catch { }

function Write-TextFile {
  param([string]$Path, [string]$Text)
  [System.IO.File]::WriteAllText($Path, $Text, $Utf8NoBom)
}

# Equivalent of: jq -r '.branchName // empty' "$PRD_FILE" 2>/dev/null || echo ""
function Get-BranchName {
  param([string]$Path)
  try {
    $json = Get-Content -Raw -Encoding UTF8 -LiteralPath $Path -ErrorAction Stop | ConvertFrom-Json
    if ($json.branchName) { return [string]$json.branchName }
  } catch { }
  return ''
}

function Reset-ProgressFile {
  param([string]$Path)
  # Invariant culture so the log reads the same regardless of system locale
  $stamp = (Get-Date).ToString('ddd MMM d HH:mm:ss yyyy', [System.Globalization.CultureInfo]::InvariantCulture)
  Write-TextFile -Path $Path -Text "# Ralph Progress Log`r`nStarted: $stamp`r`n---`r`n"
}

# --- Usage-limit handling ----------------------------------------------------
#
# The plan's usage limit ends a `claude --print` run with a line like
#   You've hit your session limit <dot> resets 3:45pm
#   You've hit your weekly limit <dot> resets Mon 12:00am
# where <dot> is a middle dot (U+00B7). This file must stay ASCII: Windows
# PowerShell 5.1 reads a BOM-less .ps1 in the ANSI code page, so non-ASCII
# characters below are written as regex \u escapes or [char] codes.
# (wording from https://code.claude.com/docs/en/errors.md). There is no
# documented exit code or JSON field for it, and no headless way to query
# usage, so the loop matches the text, waits until the reset, and repeats the
# same iteration. The exact --print output is not guaranteed by the docs: the
# raw line is always printed so it can be checked after the first real hit.

# Only the tail is scanned: an agent that quotes this sentence while working
# (e.g. editing this very script) must not make the loop think it was limited.
$LimitScanTailLines = 40
# Character classes built from [char] codes so this file stays ASCII:
# apostrophe = ASCII ' or U+2019; separator = U+00B7 middle dot, U+2022 bullet,
# U+2013/U+2014 dashes, colon or hyphen.
$LimitApos = "['" + [char]0x2019 + ']'
$LimitSep  = '[' + [char]0x00B7 + [char]0x2022 + [char]0x2013 + [char]0x2014 + ':-]'

function Find-UsageLimit {
  param([string[]]$Lines)
  $tail = @($Lines | Where-Object { $_ -and $_.Trim() } | Select-Object -Last $LimitScanTailLines)
  for ($i = $tail.Count - 1; $i -ge 0; $i--) {
    $line = [string]$tail[$i]
    # Apostrophe may be ASCII or U+2019; separator may be a middle dot, bullet, dash, colon or hyphen.
    $m = [regex]::Match($line, "(?i)you${LimitApos}?ve hit your (.+?) limit\s*${LimitSep}?\s*resets\s+(.+?)\s*$")
    if ($m.Success) {
      return [pscustomobject]@{ Kind = $m.Groups[1].Value.Trim().ToLower(); ResetText = $m.Groups[2].Value; RawLine = $line.Trim() }
    }
    if ($line -match "(?i)(usage limit reached|you${LimitApos}?ve hit your .+ limit)") {
      return [pscustomobject]@{ Kind = 'unknown'; ResetText = ''; RawLine = $line.Trim() }
    }
  }
  return $null
}

# Returns the local DateTime of the reset, or $null when the text is not understood
# (the caller then falls back to --recheck-minutes instead of guessing).
# The docs do not state a time zone; local time is assumed and printed for checking.
function Get-ResetTime {
  param([string]$ResetText, [datetime]$Now)
  if (-not $ResetText) { return $null }
  $t = ($ResetText -replace '\s*\([^)]*\)\s*$', '').Trim().TrimEnd('.').Trim()

  # "in 2h 30m" / "in 45m"
  $rel = [regex]::Match($t, '(?i)^in\s+(?:(\d+)\s*h(?:ours?)?)?\s*(?:(\d+)\s*m(?:in(?:utes?)?)?)?$')
  if ($rel.Success -and ($rel.Groups[1].Success -or $rel.Groups[2].Success)) {
    $h = if ($rel.Groups[1].Success) { [int]$rel.Groups[1].Value } else { 0 }
    $mi = if ($rel.Groups[2].Success) { [int]$rel.Groups[2].Value } else { 0 }
    return $Now.AddHours($h).AddMinutes($mi)
  }

  # "[Mon ]3:45pm" / "[Mon ]15:45" / "3pm"
  $abs = [regex]::Match($t, '(?i)^(?:(mon|tue|wed|thu|fri|sat|sun)[a-z]*,?\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)?$')
  if (-not $abs.Success) { return $null }
  $hour = [int]$abs.Groups[2].Value
  $minute = if ($abs.Groups[3].Success) { [int]$abs.Groups[3].Value } else { 0 }
  $ampm = $abs.Groups[4].Value.ToLower()
  if ($ampm) {
    if ($hour -lt 1 -or $hour -gt 12) { return $null }
    if ($ampm -eq 'am' -and $hour -eq 12) { $hour = 0 }
    if ($ampm -eq 'pm' -and $hour -ne 12) { $hour += 12 }
  } elseif (-not $abs.Groups[3].Success) {
    return $null   # a bare "3" is too ambiguous to sleep on
  }
  if ($hour -gt 23 -or $minute -gt 59) { return $null }

  $target = $Now.Date.AddHours($hour).AddMinutes($minute)
  if ($abs.Groups[1].Success) {
    $days = @{ sun = 0; mon = 1; tue = 2; wed = 3; thu = 4; fri = 5; sat = 6 }
    $want = $days[$abs.Groups[1].Value.Substring(0, 3).ToLower()]
    $delta = ($want - [int]$Now.DayOfWeek + 7) % 7
    $target = $target.AddDays($delta)
    if ($target -le $Now) { $target = $target.AddDays(7) }
  } elseif ($target -le $Now) {
    $target = $target.AddDays(1)
  }
  return $target
}

# Keep Windows from sleeping while the loop runs or waits (cleared on exit).
$KeepAwakeLoaded = $false
function Set-KeepAwake {
  param([bool]$On)
  try {
    if (-not $script:KeepAwakeLoaded) {
      Add-Type -Namespace Ralph -Name Power -MemberDefinition '[DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint esFlags);' -ErrorAction Stop
      $script:KeepAwakeLoaded = $true
    }
    # ES_CONTINUOUS = 0x80000000, ES_SYSTEM_REQUIRED = 0x00000001
    $flags = if ($On) { [uint32]2147483649 } else { [uint32]2147483648 }
    [void][Ralph.Power]::SetThreadExecutionState($flags)
  } catch { }
}

# Compares against the wall clock instead of one long sleep, so a machine that
# sleeps and wakes up anyway still resumes at the right moment.
function Wait-Until {
  param([datetime]$Target)
  $lastReport = Get-Date
  while ($true) {
    $now = Get-Date
    $left = $Target - $now
    if ($left.TotalSeconds -le 0) { break }
    if (($now - $lastReport).TotalMinutes -ge 15) {
      Write-Host ("   still waiting: {0:N0} min left (until {1:yyyy-MM-dd HH:mm})" -f $left.TotalMinutes, $Target)
      $lastReport = $now
    }
    Start-Sleep -Seconds ([int][Math]::Ceiling([Math]::Min(60, [Math]::Max(1, $left.TotalSeconds))))
  }
}

function Invoke-SelfTest {
  $now = [datetime]'2026-11-25T10:00:00'   # a Wednesday
  $cases = @(
    @('3:45pm',               '2026-11-25T15:45:00'),
    @('15:45',                '2026-11-25T15:45:00'),
    @('9:00am',               '2026-11-26T09:00:00'),   # already past today -> tomorrow
    @('12:00am',              '2026-11-26T00:00:00'),
    @('Mon 12:00am',          '2026-11-30T00:00:00'),
    @('Wed 9:00am',           '2026-12-02T09:00:00'),   # same weekday, already past -> next week
    @('3:45pm (Asia/Taipei)', '2026-11-25T15:45:00'),
    @('3pm.',                 '2026-11-25T15:00:00'),
    @('in 2h 30m',            '2026-11-25T12:30:00'),
    @('soon',                 $null),
    @('3',                    $null),
    @('13:00pm',              $null)
  )
  $fail = 0
  foreach ($c in $cases) {
    $got = Get-ResetTime -ResetText $c[0] -Now $now
    $exp = if ($c[1]) { [datetime]$c[1] } else { $null }
    $ok = if ($null -eq $exp) { $null -eq $got } else { $got -eq $exp }
    if (-not $ok) { $fail++ }
    Write-Host ("{0}  Get-ResetTime '{1}' -> {2}" -f $(if ($ok) { 'PASS' } else { 'FAIL' }), $c[0], $(if ($got) { $got.ToString('s') } else { '(null)' }))
  }

  $dot = [string][char]0x00B7; $rsq = [string][char]0x2019
  $filler = @(1..50 | ForEach-Object { "work line $_" })
  $finds = @(
    @('session at end', @('doing work', "You've hit your session limit $dot resets 3:45pm"), 'session', '3:45pm'),
    @('opus model limit', @("You${rsq}ve hit your Opus limit $dot resets Mon 12:00am"), 'opus', 'Mon 12:00am'),
    @('quoted mid-output', (@("You've hit your session limit $dot resets 3:45pm") + $filler), $null, $null),
    @('hyphen separator', @("You've hit your weekly limit - resets Mon 12:00am"), 'weekly', 'Mon 12:00am'),
    @('no limit', @('all good', '<promise>COMPLETE</promise>'), $null, $null),
    @('fallback wording', @('Claude usage limit reached.'), 'unknown', '')
  )
  foreach ($f in $finds) {
    $r = Find-UsageLimit -Lines $f[1]
    $ok = if ($null -eq $f[2]) { $null -eq $r } else { $r -and $r.Kind -eq $f[2] -and $r.ResetText -eq $f[3] }
    if (-not $ok) { $fail++ }
    Write-Host ("{0}  Find-UsageLimit: {1}" -f $(if ($ok) { 'PASS' } else { 'FAIL' }), $f[0])
  }
  if ($fail) { Write-Host "$fail self-test case(s) FAILED"; exit 1 }
  Write-Host 'All self-test cases passed.'
  exit 0
}

# --- Parse arguments -------------------------------------------------------

$Tool = 'claude'
$MaxIterations = 10
$Model = ''
$Effort = ''
$DryRun = $false
$SelfTest = $false
$LimitMarginMinutes = 3     # wait this long past the announced reset before retrying
$RecheckMinutes = 15        # reset time not understood -> retry after this long
$MaxWaitHours = 168         # one wait longer than this stops the loop (exit 2)
$MaxLimitHits = 20          # this many limit hits in a row stops the loop (exit 2)
$ValidEfforts = @('low', 'medium', 'high', 'xhigh', 'max')

# Accepts both `--name value` and `--name=value` (and the PowerShell-style `-Name`).
# Returns the value and how many args were consumed, or exits if the value is missing.
function Get-OptionValue {
  param([object[]]$AllArgs, [int]$Index, [string]$Name)
  $arg = [string]$AllArgs[$Index]
  if ($arg.Contains('=')) {
    return @($arg.Substring($arg.IndexOf('=') + 1), 1)
  }
  if ($Index + 1 -ge $AllArgs.Count) {
    Write-Host "Error: --$Name requires a value."
    exit 1
  }
  return @([string]$AllArgs[$Index + 1], 2)
}

$idx = 0
while ($idx -lt $args.Count) {
  $arg = [string]$args[$idx]
  $name = ($arg -replace '^-{1,2}', '') -replace '=.*$', ''

  if ($arg -match '^-{1,2}(tool|model|effort)(=.*)?$') {
    $value, $consumed = Get-OptionValue -AllArgs $args -Index $idx -Name $name.ToLower()
    switch ($name.ToLower()) {
      'tool'   { $Tool = $value }
      'model'  { $Model = $value }
      'effort' { $Effort = $value.ToLower() }
    }
    $idx += $consumed
  }
  elseif ($arg -match '^-{1,2}(limit-margin-minutes|recheck-minutes|max-wait-hours|max-limit-hits)(=.*)?$') {
    $value, $consumed = Get-OptionValue -AllArgs $args -Index $idx -Name $name.ToLower()
    if ($value -notmatch '^[0-9]+$') {
      Write-Host "Error: --$($name.ToLower()) must be a non-negative integer, got '$value'."
      exit 1
    }
    switch ($name.ToLower()) {
      'limit-margin-minutes' { $LimitMarginMinutes = [int]$value }
      'recheck-minutes'      { $RecheckMinutes = [Math]::Max(1, [int]$value) }
      'max-wait-hours'       { $MaxWaitHours = [int]$value }
      'max-limit-hits'       { $MaxLimitHits = [Math]::Max(1, [int]$value) }
    }
    $idx += $consumed
  }
  elseif ($arg -match '^-{1,2}dry-?run$') {
    $DryRun = $true
    $idx += 1
  }
  elseif ($arg -match '^-{1,2}self-?test$') {
    $SelfTest = $true
    $idx += 1
  }
  elseif ($arg -match '^[0-9]+$') {
    # Assume it's max_iterations if it's a number
    $MaxIterations = [int]$arg
    $idx += 1
  }
  else {
    # Silently ignoring a typo like `--modle` would run the whole loop on the wrong model
    Write-Host "Error: Unknown argument '$arg'."
    exit 1
  }
}

if ($SelfTest) { Invoke-SelfTest }

# Validate tool choice
if ($Tool -ne 'amp' -and $Tool -ne 'claude') {
  Write-Host "Error: Invalid tool '$Tool'. Must be 'amp' or 'claude'."
  exit 1
}

if ($Effort -and ($ValidEfforts -notcontains $Effort)) {
  Write-Host "Error: Invalid effort '$Effort'. Must be one of: $($ValidEfforts -join ', ')."
  exit 1
}

# amp has no equivalent flags; failing loudly beats running on a model nobody chose
if ($Tool -eq 'amp' -and ($Model -or $Effort)) {
  Write-Host "Error: --model / --effort are only supported with --tool claude."
  exit 1
}

# On Windows a missing CLI otherwise surfaces as a raw CommandNotFoundException
if (-not $DryRun -and -not (Get-Command $Tool -ErrorAction SilentlyContinue)) {
  $alternative = if ($Tool -eq 'amp') { 'claude' } else { 'amp' }
  Write-Host "Error: '$Tool' not found in PATH. Install it or use --tool $alternative."
  exit 1
}

# RALPH_DIR lets ralph/test-limit.ps1 point the loop at a scratch copy of
# prd.json / progress.txt / prompt; normal runs leave it unset.
$ScriptDir      = if ($env:RALPH_DIR) { $env:RALPH_DIR } else { $PSScriptRoot }
# Written when an iteration is cut off by a usage limit; ralph/CLAUDE.md step 3
# tells the next iteration to take BASE from it and delete it. Git-ignored.
$InterruptedFile = Join-Path $ScriptDir '.interrupted'
$PrdFile        = Join-Path $ScriptDir 'prd.json'
$ProgressFile   = Join-Path $ScriptDir 'progress.txt'
# Codebase Patterns live in their own file so each iteration reads only them, not the
# ever-growing progress log. Archived with the run but NOT reset: patterns carry over.
$PatternsFile   = Join-Path $ScriptDir 'patterns.md'
$ArchiveDir     = Join-Path $ScriptDir 'archive'
$LastBranchFile = Join-Path $ScriptDir '.last-branch'

# --- Resolve the command line -----------------------------------------------

if ($Tool -eq 'amp') {
  $PromptFile = Join-Path $ScriptDir 'prompt.md'
  $ToolArgs   = @('--dangerously-allow-all')
} else {
  # Claude Code: use --dangerously-skip-permissions for autonomous operation, --print for output
  $PromptFile = Join-Path $ScriptDir 'CLAUDE.md'
  $ToolArgs   = @('--dangerously-skip-permissions', '--print')
  if ($Model)  { $ToolArgs += @('--model', $Model) }
  if ($Effort) { $ToolArgs += @('--effort', $Effort) }
}

$ModelLabel  = if ($Model)  { $Model }  else { '(CLI default)' }
$EffortLabel = if ($Effort) { $Effort } else { '(CLI default)' }

# Exit before the archive step below: a dry run must not archive prd.json,
# reset progress.txt or rewrite .last-branch.
if ($DryRun) {
  Write-Host "Dry run - would pipe $PromptFile into:"
  Write-Host "  $Tool $($ToolArgs -join ' ')"
  Write-Host "  model: $ModelLabel  effort: $EffortLabel  max iterations: $MaxIterations"
  Write-Host "  usage limit: wait until reset + $LimitMarginMinutes min (unparsed reset: retry every $RecheckMinutes min); stop if one wait > $MaxWaitHours h or $MaxLimitHits hits in a row"
  exit 0
}

# --- Archive previous run if branch changed --------------------------------

if ((Test-Path -LiteralPath $PrdFile) -and (Test-Path -LiteralPath $LastBranchFile)) {
  $currentBranch = Get-BranchName -Path $PrdFile

  $lastBranch = ''
  try { $lastBranch = ((Get-Content -Raw -Encoding UTF8 -LiteralPath $LastBranchFile) -replace '\s+$', '') } catch { }

  if ($currentBranch -and $lastBranch -and ($currentBranch -ne $lastBranch)) {
    # Archive the previous run
    $date = Get-Date -Format 'yyyy-MM-dd'
    # Strip "ralph/" prefix from branch name for folder
    $folderName = $lastBranch -replace '^ralph/', ''
    $archiveFolder = Join-Path $ArchiveDir "$date-$folderName"

    Write-Host "Archiving previous run: $lastBranch"
    New-Item -ItemType Directory -Force -Path $archiveFolder | Out-Null
    if (Test-Path -LiteralPath $PrdFile)      { Copy-Item -LiteralPath $PrdFile      -Destination $archiveFolder }
    if (Test-Path -LiteralPath $ProgressFile) { Copy-Item -LiteralPath $ProgressFile -Destination $archiveFolder }
    if (Test-Path -LiteralPath $PatternsFile) { Copy-Item -LiteralPath $PatternsFile -Destination $archiveFolder }
    Write-Host "   Archived to: $archiveFolder"

    # Reset progress file for new run
    Reset-ProgressFile -Path $ProgressFile
  }
}

# Track current branch
if (Test-Path -LiteralPath $PrdFile) {
  $currentBranch = Get-BranchName -Path $PrdFile
  if ($currentBranch) {
    Write-TextFile -Path $LastBranchFile -Text "$currentBranch`r`n"
  }
}

# Initialize progress file if it doesn't exist
if (-not (Test-Path -LiteralPath $ProgressFile)) {
  Reset-ProgressFile -Path $ProgressFile
}

# --- Main loop -------------------------------------------------------------

Write-Host "Starting Ralph - Tool: $Tool - Model: $ModelLabel - Effort: $EffortLabel - Max iterations: $MaxIterations"

# NOTE: `for` rather than `1..$MaxIterations` - PowerShell's range operator
# counts DOWN when the upper bound is below 1, so `1..0` would run twice.
Set-KeepAwake -On $true
$limitHits = 0
try {
for ($iteration = 1; $iteration -le $MaxIterations; $iteration++) {
  Write-Host ''
  Write-Host '==============================================================='
  Write-Host "  Ralph Iteration $iteration of $MaxIterations ($Tool, model: $ModelLabel, effort: $EffortLabel)"
  Write-Host '==============================================================='

  # HEAD before this attempt: if a usage limit cuts it off, the next attempt
  # needs this as its review BASE (the agent may have left uncommitted work).
  $iterBase = 'unknown'
  $prevPref = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    $head = & git -C $ScriptDir rev-parse HEAD 2>$null
    if ($LASTEXITCODE -eq 0 -and $head) { $iterBase = ([string]$head).Trim() }
  } catch { } finally { $ErrorActionPreference = $prevPref }

  # Run the selected tool with the ralph prompt.
  # Merging a native command's stderr with 2>&1 wraps each line in an
  # ErrorRecord in Windows PowerShell 5.1, which would abort the loop under
  # 'Stop'. Relaxing the preference here is the equivalent of ralph.sh's `|| true`.
  $previousPreference = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'

  $lines = New-Object System.Collections.Generic.List[string]
  try {
    # `Get-Content -Raw | & tool` is the equivalent of both `cat f | tool` and `tool < f`
    Get-Content -Raw -Encoding UTF8 -LiteralPath $PromptFile | & $Tool @ToolArgs 2>&1 | ForEach-Object {
      $line = [string]$_
      $lines.Add($line)
      Write-Host $line
    }
  } catch {
    $lines.Add([string]$_)
    Write-Host ([string]$_)
  } finally {
    $ErrorActionPreference = $previousPreference
  }

  $output = $lines -join "`n"

  # Check for completion signal
  if ($output.Contains('<promise>COMPLETE</promise>')) {
    Write-Host ''
    Write-Host 'Ralph completed all tasks!'
    Write-Host "Completed at iteration $iteration of $MaxIterations"
    exit 0
  }

  # Usage limit: wait for the reset and repeat THIS iteration (it does not count
  # toward max_iterations). Retrying is also the check that the limit really
  # reset: a still-limited CLI refuses on its first request, costing almost nothing.
  $limit = Find-UsageLimit -Lines $lines
  if ($limit) {
    $limitHits++
    $stamp = (Get-Date).ToString('s')
    Write-TextFile -Path $InterruptedFile -Text ("base=$iterBase`r`nkind=$($limit.Kind)`r`nraw=$($limit.RawLine)`r`nat=$stamp`r`n")

    $now = Get-Date
    $reset = Get-ResetTime -ResetText $limit.ResetText -Now $now
    if ($reset) {
      $target = $reset.AddMinutes($LimitMarginMinutes)
      $how = "reset parsed as $($reset.ToString('yyyy-MM-dd HH:mm')) local + $LimitMarginMinutes min"
    } else {
      $target = $now.AddMinutes($RecheckMinutes)
      $how = "reset time not understood ('$($limit.ResetText)'); rechecking in $RecheckMinutes min"
    }

    Write-Host ''
    Write-Host "Usage limit hit ($($limitHits) in a row): $($limit.RawLine)"
    Write-Host "   $how"
    Write-Host "   marker written: $InterruptedFile (base=$iterBase)"

    if ($limitHits -ge $MaxLimitHits) {
      Write-Host "Stopping: $MaxLimitHits usage-limit hits in a row (--max-limit-hits)."
      exit 2
    }
    if (($target - $now).TotalHours -gt $MaxWaitHours) {
      Write-Host "Stopping: the wait ($([Math]::Round(($target - $now).TotalHours, 1)) h) exceeds --max-wait-hours $MaxWaitHours."
      exit 2
    }

    Write-Host "   waiting until $($target.ToString('yyyy-MM-dd HH:mm')), then repeating iteration $iteration"
    Wait-Until -Target $target
    $iteration--
    continue
  }
  $limitHits = 0

  Write-Host "Iteration $iteration complete. Continuing..."
  Start-Sleep -Seconds 2
}
} finally {
  Set-KeepAwake -On $false
}

Write-Host ''
Write-Host "Ralph reached max iterations ($MaxIterations) without completing all tasks."
Write-Host "Check $ProgressFile for status."
exit 1
