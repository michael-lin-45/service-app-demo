#Requires -Version 7.0
# Run with -StageRoot pointing at a fresh build-bank-demo-bundle.ps1 -StageOnly result.
[CmdletBinding()]
param([Parameter(Mandatory)][string]$StageRoot)
$ErrorActionPreference = 'Stop'
$StageRoot = (Resolve-Path -LiteralPath $StageRoot).ProviderPath
$installer = Join-Path $PSScriptRoot '../../scripts/observability/Install-JiuwenPurchaseSkill.ps1'
$artifacts = ([IO.File]::ReadAllText((Join-Path $StageRoot 'stage-manifest.json')) | ConvertFrom-Json -AsHashtable).artifacts
& $installer -StageRoot $StageRoot -Artifacts $artifacts
foreach ($file in 'scripts/wealth/db_helper.py','scripts/wealth/FUND_PURCHASE/fund_purchase.py') {
  $invalid = $artifacts.Clone()
  $invalid.Remove($file)
  foreach ($failure in 'missing', 'drift') {
    if ($failure -eq 'drift') { $invalid[$file] = @{ sha256 = '0' * 64 } }
    try {
      & $installer -StageRoot $StageRoot -Artifacts $invalid
      throw "Unexpected success for $failure $file"
    } catch {
      if ($_.Exception.Message -ne "Missing or invalid Jiuwen purchase dependency: $file") { throw }
    }
  }
}
$bank = Join-Path ([IO.Path]::GetTempPath()) ("bank-purchase-" + [guid]::NewGuid().ToString('N'))
$prior = $env:WORKFLOW_BANK_ACCOUNT_DB
try {
  & $installer -StageRoot $StageRoot -Artifacts $artifacts -BankRoot $bank
  $env:WORKFLOW_BANK_ACCOUNT_DB = Join-Path $bank 'demo-customer.sqlite'
  [IO.File]::Copy((Join-Path $StageRoot 'demo-customer.sqlite'), $env:WORKFLOW_BANK_ACCOUNT_DB, $false)
  $script = Join-Path $bank 'scripts/wealth/FUND_PURCHASE/fund_purchase.py'
  $raw = & python -B -X utf8 $script --action resolve_fund --fund-code HTF-WJ
  if ($LASTEXITCODE) { throw "Isolated fund lookup failed ($LASTEXITCODE)" }
  $lookup = $raw | ConvertFrom-Json
  if (!$lookup.success -or $lookup.data.matches -ne 1 -or $lookup.data.fundCode -ne 'HTF-WJ') {
    throw 'HTF-WJ unavailable in the supplied demo seed'
  }
  Write-Output 'PASS: isolated Jiuwen purchase lookup and missing/hash rejection for both scripts'
} finally {
  $env:WORKFLOW_BANK_ACCOUNT_DB = $prior
  if (Test-Path -LiteralPath $bank) {
    $resolved = (Resolve-Path -LiteralPath $bank).ProviderPath
    if ($resolved -ne [IO.Path]::GetFullPath($bank) -or (Split-Path -Leaf $resolved) -notmatch '^bank-purchase-[a-f0-9]{32}$') {
      throw 'Unexpected temporary directory'
    }
    Remove-Item -LiteralPath $resolved -Recurse -Force
  }
}
