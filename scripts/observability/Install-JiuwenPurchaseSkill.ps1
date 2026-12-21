# Validate both dependencies before starting any services. Omitting BankRoot performs preflight only.
[CmdletBinding()]
param(
  [Parameter(Mandatory)][string]$StageRoot,
  [Parameter(Mandatory)][hashtable]$Artifacts,
  [string]$BankRoot
)
$ErrorActionPreference = 'Stop'
$required = @('scripts/wealth/db_helper.py', 'scripts/wealth/FUND_PURCHASE/fund_purchase.py')
foreach ($file in $required) {
  $sha = $Artifacts[$file].sha256
  $source = Join-Path $StageRoot $file
  if ($sha -notmatch '^[a-fA-F0-9]{64}$' -or !(Test-Path -LiteralPath $source -PathType Leaf) -or
      (Get-FileHash -LiteralPath $source).Hash -ne $sha) {
    throw "Missing or invalid Jiuwen purchase dependency: $file"
  }
}
if (!$BankRoot) { return }
foreach ($file in $required) {
  $target = Join-Path $BankRoot $file
  if (!(Test-Path -LiteralPath $target)) {
    [IO.Directory]::CreateDirectory((Split-Path -Parent $target)) | Out-Null
    [IO.File]::Copy((Join-Path $StageRoot $file), $target, $false)
  }
  if ((Get-FileHash -LiteralPath $target).Hash -ne $Artifacts[$file].sha256) {
    throw "Jiuwen purchase runtime file differs from the bank bundle: $file"
  }
}
