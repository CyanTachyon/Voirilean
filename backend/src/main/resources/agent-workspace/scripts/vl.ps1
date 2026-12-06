param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ArgsList
)
$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$PyScript = Join-Path $ScriptDir "voirilean.py"
function Resolve-Python {
    foreach ($name in @("python3", "python")) {
        $cmds = Get-Command $name -All -ErrorAction SilentlyContinue
        foreach ($cmd in $cmds) {
            if ($cmd -and $cmd.Source -and ($cmd.Source -notlike "*\Microsoft\WindowsApps\*")) {
                return @($cmd.Source)
            }
        }
    }
    $py = Get-Command py -ErrorAction SilentlyContinue
    if ($py -and $py.Source) {
        return @($py.Source, "-3")
    }
    Write-Error "Python 3 not found in PATH (skipped WindowsApps Store stub)."
    exit 1
}
$PyCmd = @(Resolve-Python)
if ($PyCmd.Count -gt 1) {
    & $PyCmd[0] $PyCmd[1] $PyScript @ArgsList
} else {
    & $PyCmd[0] $PyScript @ArgsList
}
exit $LASTEXITCODE
