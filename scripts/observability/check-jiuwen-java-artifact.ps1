#Requires -Version 7.0
param([Parameter(Mandatory)][string]$DemoJar, [Parameter(Mandatory)][string]$ExtensionJar, [string]$AppJar, [string]$SpecJar, [string]$AgentCoreAdaptersJar)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression
$archive = [IO.Compression.ZipFile]::OpenRead([IO.Path]::GetFullPath($DemoJar))
try {
  $entries = @($archive.Entries | Where-Object { $_.FullName -match '^BOOT-INF/lib/agent-service-adapters-agentcore-ext-[^/]+\.jar$' })
  if ($entries.Count -ne 1) { throw 'MISSING_EXTENSION: Demo must contain exactly one extension.' }
  $stream = $entries[0].Open()
  try { $embedded = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($stream)).ToLowerInvariant() }
  finally { $stream.Dispose() }
  $installed = (Get-FileHash -LiteralPath $ExtensionJar -Algorithm SHA256).Hash.ToLowerInvariant()
  if ($embedded -ne $installed) { throw 'STALE_EXTENSION: force-create/repackage the original Demo with the current installed extension.' }
  $provenance = [ordered]@{ demoSha256=(Get-FileHash -LiteralPath $DemoJar -Algorithm SHA256).Hash.ToLowerInvariant(); extensionSha256=$embedded; nestedEntry=$entries[0].FullName }
  if ($AppJar) {
    $appEntries = @($archive.Entries | Where-Object { $_.FullName -match '^BOOT-INF/lib/agent-service-app-[^/]+\.jar$' })
    if ($appEntries.Count -ne 1) { throw 'MISSING_APP: Demo must contain exactly one runtime app.' }
    $appStream = $appEntries[0].Open()
    try { $appHash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($appStream)).ToLowerInvariant() }
    finally { $appStream.Dispose() }
    $installedApp = (Get-FileHash -LiteralPath $AppJar -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($appHash -ne $installedApp) { throw 'STALE_APP: rebuild/repackage Demo with the current installed runtime app.' }
    $provenance.appSha256 = $appHash
    $provenance.appNestedEntry = $appEntries[0].FullName
  }
  if ($SpecJar) {
    $specEntries = @($archive.Entries | Where-Object { $_.FullName -match '^BOOT-INF/lib/agent-service-spec-[0-9][^/]*\.jar$' })
    if ($specEntries.Count -ne 1) { throw 'MISSING_SPEC: Demo must contain exactly one runtime spec.' }
    $specStream = $specEntries[0].Open()
    try { $specHash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($specStream)).ToLowerInvariant() }
    finally { $specStream.Dispose() }
    $installedSpec = (Get-FileHash -LiteralPath $SpecJar -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($specHash -ne $installedSpec) { throw 'STALE_SPEC: rebuild/repackage Demo with the current installed request carrier ABI.' }
    $provenance.specSha256 = $specHash
    $provenance.specNestedEntry = $specEntries[0].FullName
  }
  if ($AgentCoreAdaptersJar) {
    $adapterEntries = @($archive.Entries | Where-Object { $_.FullName -match '^BOOT-INF/lib/agent-service-adapters-agentcore-[0-9][^/]*\.jar$' })
    if ($adapterEntries.Count -ne 1) { throw 'MISSING_AGENTCORE_ADAPTERS: Demo must contain exactly one base adapters module.' }
    $adapterStream = $adapterEntries[0].Open()
    try { $adapterHash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($adapterStream)).ToLowerInvariant() }
    finally { $adapterStream.Dispose() }
    $installedAdapter = (Get-FileHash -LiteralPath $AgentCoreAdaptersJar -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($adapterHash -ne $installedAdapter) { throw 'STALE_AGENTCORE_ADAPTERS: rebuild/repackage Demo with the current registrar hook ABI.' }
    $provenance.agentCoreAdaptersSha256 = $adapterHash
    $provenance.agentCoreAdaptersNestedEntry = $adapterEntries[0].FullName
  }
  [pscustomobject]$provenance | ConvertTo-Json -Compress
} finally { $archive.Dispose() }
