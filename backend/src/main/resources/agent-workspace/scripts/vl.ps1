param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ArgsList
)
$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$PyScript = Join-Path $ScriptDir "voirilean.py"
if (Get-Command python3 -ErrorAction SilentlyContinue) {
    & python3 $PyScript @ArgsList
} else {
    & python $PyScript @ArgsList
}
exit $LASTEXITCODE
