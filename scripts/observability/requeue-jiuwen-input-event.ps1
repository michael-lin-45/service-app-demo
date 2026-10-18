#Requires -Version 7.0
<# Offline recovery only. Stop owner first; never rewrite the event envelope or reset a database. #>
param(
 [Parameter(Mandatory)][string]$OutboxPath,
 [Parameter(Mandatory)][ValidateRange(1,2147483647)][int]$OwnerProcessId,
 [Parameter(Mandatory)][ValidatePattern('^[0-9a-f]{64}$')][string]$EventId,
 [Parameter(Mandatory)][ValidatePattern('^[A-Z0-9_.:-]{1,96}$')][string]$ExpectedReason,
 [Parameter(Mandatory)][ValidatePattern('^[0-9a-f]{64}$')][string]$ExpectedPayloadSha256,
 [Parameter(Mandatory)][string]$ClasspathManifest,
 [Parameter(Mandatory)][string]$BackupDirectory
)
$ErrorActionPreference='Stop'
if(Get-Process -Id $OwnerProcessId -ErrorAction SilentlyContinue){throw 'Stop the declared owner before maintenance'}
$db=Get-Item -LiteralPath $OutboxPath
if($db.PSIsContainer -or $db.Attributes -band [IO.FileAttributes]::ReparsePoint){throw 'An existing regular outbox file is required'}
$backupParent=Get-Item -LiteralPath $BackupDirectory
if(!$backupParent.PSIsContainer){throw 'An existing explicit backup directory is required'}
$manifest=Get-Content -LiteralPath $ClasspathManifest -Raw | ConvertFrom-Json
$classpath=@()
foreach($row in @($manifest.classpath)) {
 if(!$row.file -or $row.sha256 -notmatch '^[0-9a-f]{64}$'){throw 'Invalid pinned classpath manifest'}
 $item=Get-Item -LiteralPath $row.file
 if($item.PSIsContainer -or $item.Extension -ne '.jar' -or (Get-FileHash -LiteralPath $item.FullName).Hash.ToLowerInvariant() -cne $row.sha256){throw 'Classpath artifact mismatch'}
 $classpath+=$item.FullName
}
if(!$classpath.Count){throw 'Pinned classpath must not be empty'}
$java=(Get-Command java -ErrorAction Stop).Source
# An exclusive read handle also rejects another process holding the SQLite database,
# even if the operator supplied a stale/wrong PID. No database is created or migrated.
$handle=[IO.File]::Open($db.FullName,[IO.FileMode]::Open,[IO.FileAccess]::Read,[IO.FileShare]::None)
try {
 $backup=Join-Path $backupParent.FullName ('p161-outbox-'+[datetime]::UtcNow.ToString('yyyyMMdd-HHmmss')+'-'+[guid]::NewGuid().ToString('N').Substring(0,6))
 New-Item -ItemType Directory -Path $backup | Out-Null
 $target=[IO.File]::Open((Join-Path $backup $db.Name),[IO.FileMode]::CreateNew,[IO.FileAccess]::Write,[IO.FileShare]::None)
 try {$handle.CopyTo($target)}finally{$target.Dispose()}
 foreach($suffix in @('-wal','-shm')) {
  if(Test-Path -LiteralPath ($db.FullName+$suffix)){Copy-Item -LiteralPath ($db.FullName+$suffix) -Destination (Join-Path $backup ($db.Name+$suffix))}
 }
} finally {$handle.Dispose()}
& $java '-cp' ($classpath -join [IO.Path]::PathSeparator) 'com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.SessionOutboxMaintenance' $db.FullName $EventId $ExpectedReason $ExpectedPayloadSha256
if($LASTEXITCODE -ne 0){throw ('Recovery refused or failed; original backup retained at '+$backup)}
Write-Output ('Requeued exactly one original event; backup='+$backup)
