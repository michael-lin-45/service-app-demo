#Requires -Version 7.0
# Read-only developer launcher checks. Never start/stop a stack or run Maven here.
param([Parameter(Mandatory)][string]$JiuwenMavenRepo)
$ErrorActionPreference = 'Stop'
$repo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$dev = Join-Path $repo 'scripts/dev'
$adapter = Join-Path $repo 'demo/mobile-bank-jiuwen-java/adapter'
. (Join-Path $dev 'workflow-bank.ps1')

foreach ($name in 'start-all.ps1','start-all-mvn.ps1','workflow-bank.ps1') {
    $errors = $null
    $null = [Management.Automation.Language.Parser]::ParseFile((Join-Path $dev $name), [ref]$null, [ref]$errors)
    if ($errors) { throw $errors[0] }
}
foreach ($name in 'start-all.ps1','start-all-mvn.ps1','start-all.sh') {
    $text = [IO.File]::ReadAllText((Join-Path $dev $name))
    if ($text -match 'workflow-bank-[0-9].*\.jar|GitHub[/\\]mobile-ai-bank-ui') { throw "Stale developer path in $name" }
}
$jar = Get-WorkflowBankJar $adapter
Assert-WorkflowBankJar $adapter $jar $JiuwenMavenRepo -FromBuild

$probe = Join-Path ([IO.Path]::GetTempPath()) ("wp7-launch-" + [guid]::NewGuid())
$null = [IO.Directory]::CreateDirectory($probe)
$pom = Join-Path $probe 'pom.xml'
try {
    [IO.File]::WriteAllText($pom, '<project><properties><revision>9.1-next</revision></properties></project>')
    if ((Split-Path (Get-WorkflowBankJar $probe) -Leaf) -cne 'workflow-bank-9.1-next.jar') { throw 'Ignored reactor revision' }
    [IO.File]::WriteAllText($pom, '<project/>')
    try {
        Get-WorkflowBankJar $probe
        throw 'Accepted missing revision'
    } catch {
        if ($_.Exception.Message -notlike 'Invalid workflow-bank revision*') { throw }
    }
    $result = & pwsh -NoProfile -File (Join-Path $dev 'start-all-mvn.ps1') -Only jiuwen -BuildOnly -JiuwenMavenRepo $probe 2>&1
    if (!$LASTEXITCODE -or "$result" -notmatch 'owned-sdk/wp7/README.md') { throw 'Missing receipt was not rejected at preflight' }
} finally {
    [IO.File]::Delete($pom)
    [IO.Directory]::Delete($probe)
}
Write-Host 'PASS developer launcher syntax (PowerShell), path selection, embedded dependencies and missing receipt rejection'
