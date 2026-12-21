#Requires -Version 7.0
# Resolve only the current reactor output. Older jars can coexist in target/.
function Get-WorkflowBankJar([string]$AdapterDir) {
    $pom = [xml][IO.File]::ReadAllText((Join-Path $AdapterDir 'pom.xml'))
    $revision = $pom.project.properties.revision
    if ($revision -notmatch '^[A-Za-z0-9][A-Za-z0-9._-]*$') { throw 'Invalid workflow-bank revision in adapter/pom.xml' }
    Join-Path $AdapterDir "workflow-bank/target/workflow-bank-$revision.jar"
}

function Assert-WorkflowBankJar([string]$AdapterDir, [string]$Jar, [string]$Repository, [switch]$FromBuild) {
    $verify = @((Join-Path $AdapterDir 'owned-sdk/wp7/verify.py'), $Jar)
    if ($Repository) { $verify += @('--sdk-receipt', (Join-Path $Repository 'wp7-sdk.json')) }
    if ($FromBuild) { $verify += @('--reactor', $AdapterDir) }
    & python @verify | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Workflow Bank dependency verification failed: $Jar" }
}
