#Requires -Version 7.0
<# Retired unsafe entrypoint. Typed Java component is tested separately on isolated copies. #>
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
# No path inspection, file copy, Java launch or database mutation occurs here.
# A future wrapper must reuse backup-jiuwen-outbox.py v2, then requeue a new
# isolated copy with the reviewed whitelist and separate create-only audit files.
throw 'STRICT_REQUEUE_ENTRYPOINT_DISABLED: complete whitelist and coherent backup wrapper required'
