#Requires -Version 7.0
# Run-owned artifact handling only; no installation into a shared Maven repository.
function Get-JiuwenSessionEventTokenFile([string]$RepositoryRoot,[string]$Requested) {
  if(!$Requested){return Join-Path $RepositoryRoot 'tmp/test/jiuwen-manual-durable/ingest.local.txt'}
  $item=Get-Item -LiteralPath $Requested -ErrorAction Stop
  if($item.PSIsContainer){throw 'Explicit session credential path must be a file'}
  return $item.FullName
}

function Get-JiuwenInputTurnArguments([bool]$Requested,[bool]$IsOwner,$Proof) {
  if(!$Requested){return}
  $closure=$Proof.inputTurnClosure
  if(!$closure -or $closure.schemaVersion -ne 1 -or $closure.runtimeCommit -notmatch '^[0-9a-f]{40}$' -or $closure.solutionCommit -notmatch '^[0-9a-f]{40}$') {
    throw 'Input-turn mode requires a committed complete closure attestation'
  }
  foreach($artifact in @('agent-service-spec','agent-service-app','agent-service-adapters-common','agent-service-adapters-agentcore')) {
    $row=$closure.runtimeArtifacts.$artifact
    if(!$row -or $row.bytes -le 0 -or $row.sha256 -notmatch '^[0-9a-f]{64}$'){throw 'Incomplete input-turn Runtime attestation'}
  }
  return '--openjiuwen.service.otel.session-events.input-turns.enabled='+$IsOwner.ToString().ToLowerInvariant()
}

function Assert-JiuwenInputTurnBankJar([string]$Jar,$Proof) {
  $null=Get-JiuwenInputTurnArguments $true $true $Proof
  $zip=[IO.Compression.ZipFile]::OpenRead($Jar)
  try {
    foreach($artifact in @('agent-service-spec','agent-service-app','agent-service-adapters-common','agent-service-adapters-agentcore')) {
      $entries=@($zip.Entries | Where-Object {$_.FullName -eq ('BOOT-INF/lib/'+$artifact+'-0.1.3.jar')})
      if($entries.Count -ne 1){throw 'Missing or duplicate embedded input-turn Runtime artifact'}
      $expected=$Proof.inputTurnClosure.runtimeArtifacts.$artifact
      $stream=$entries[0].Open()
      try {$hash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($stream)).ToLowerInvariant()}
      finally {$stream.Dispose()}
      if($entries[0].Length -ne $expected.bytes -or $hash -cne $expected.sha256){throw 'Embedded Runtime differs from input-turn closure'}
    }
  } finally {$zip.Dispose()}
}

function Start-JiuwenIsolatedFixture([string]$Executable, [string[]]$Arguments, [string]$WorkingDirectory) {
  $info=[Diagnostics.ProcessStartInfo]::new()
  $info.FileName=$Executable; $info.WorkingDirectory=$WorkingDirectory
  $info.UseShellExecute=$false; $info.CreateNoWindow=$true
  $info.RedirectStandardOutput=$true; $info.RedirectStandardError=$true
  $info.Environment.Clear()
  foreach($name in @('SystemRoot','WINDIR','PATH','PATHEXT','TEMP','TMP','ComSpec','LOCALAPPDATA')) {
    $value=[Environment]::GetEnvironmentVariable($name,'Process')
    if($value){$info.Environment[$name]=$value}
  }
  $info.Environment['PYTHONIOENCODING']='utf-8'
  foreach($argument in $Arguments){$info.ArgumentList.Add($argument)}
  $process=[Diagnostics.Process]::new();$process.StartInfo=$info
  if(!$process.Start()){throw 'Cannot start isolated fixture process'}
  # Drain both pipes asynchronously so -Keep never inherits the caller's console
  # handles and the child cannot deadlock on a full output buffer.
  $process | Add-Member -NotePropertyName FixtureStdoutTask -NotePropertyValue ($process.StandardOutput.ReadToEndAsync())
  $process | Add-Member -NotePropertyName FixtureStderrTask -NotePropertyValue ($process.StandardError.ReadToEndAsync())
  return $process
}

function Get-LocalModelApiKey {
  # 单点凭据：生成侧 key 只存在 config/application-local.yml（gitignore），env 文件不再复制一份。
  $root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
  $local = if ($env:BANK_LOCAL_CONFIG) { $env:BANK_LOCAL_CONFIG } elseif (Test-Path (Join-Path $root 'demo/mobile-bank-spring-ai/config/application-local.yml')) { Join-Path $root 'demo/mobile-bank-spring-ai/config/application-local.yml' } else { Join-Path $root 'config/application-local.yml' }
  if (!(Test-Path -LiteralPath $local)) { return '' }
  foreach ($line in (Get-Content -LiteralPath $local)) {
    if ($line -match '^\s+api-key:\s*(.+?)\s*$') { return ($Matches[1].Trim().Trim("'").Trim('"')) }
  }
  return ''
}

function Get-JiuwenBankModelSettings([string]$Mode, [string]$EnvironmentFile, [string]$ModelName, [int]$FixturePort) {
  if ($Mode -eq 'A') {
    if ($ModelName -or $FixturePort -lt 1 -or $FixturePort -gt 65535) { throw 'Mode A requires the fixed injected model and a valid loopback port' }
    return @{base=('http://127.0.0.1:' + $FixturePort + '/v1');model='bank-fixture-a';key='dummy';
      modelMode='A';modelNameSource='injected-deterministic';realModelQualityClaimed=$false}
  }
  if ($Mode -ne 'B') { throw 'Unknown bank model mode' }
  $raw = Get-Content -LiteralPath $EnvironmentFile -Raw -ErrorAction Stop
  $values=@{}
  foreach ($name in @('OJ_MODEL_BASE','OJ_MODEL_NAME')) {
    $match=[regex]::Match($raw, "(?m)^\s*(?:export\s+)?$name=(?<v>.+?)\s*$")
    $value=$match.Groups['v'].Value.Trim()
    if($value.Length -ge 2 -and (($value[0] -eq "'" -and $value[-1] -eq "'") -or ($value[0] -eq '"' -and $value[-1] -eq '"'))) {$value=$value.Substring(1,$value.Length-2)}
    if(!$value.Trim()) {throw 'Incomplete real model configuration'}
    $values[$name]=$value.Trim()
  }
  # key 优先 env 文件（历史轮次兼容），缺席则回落到 config/application-local.yml 单点来源。
  $keyValue=[regex]::Match($raw, "(?m)^\s*(?:export\s+)?OJ_MODEL_KEY=(?<v>.+?)\s*$").Groups['v'].Value.Trim()
  if($keyValue.Length -ge 2 -and (($keyValue[0] -eq "'" -and $keyValue[-1] -eq "'") -or ($keyValue[0] -eq '"' -and $keyValue[-1] -eq '"'))) {$keyValue=$keyValue.Substring(1,$keyValue.Length-2)}
  if(!$keyValue.Trim()) { $keyValue = Get-LocalModelApiKey }
  if(!$keyValue.Trim()) {throw 'Incomplete real model configuration'}
  return @{base=$values.OJ_MODEL_BASE;model=$(if($ModelName){$ModelName}else{$values.OJ_MODEL_NAME});key=$keyValue.Trim();
    modelMode='B';modelNameSource=$(if($ModelName){'-ModelName override'}else{'env OJ_MODEL_NAME'});realModelQualityClaimed=$true}
}

function Resolve-JiuwenMavenRepository([string]$Repository) {
  $item = Get-Item -LiteralPath $Repository -ErrorAction Stop
  if (-not $item.PSIsContainer) { throw 'Maven repository must be a directory' }
  return $item.FullName
}

function Get-JiuwenBankRemoteEnvironment([int]$PortOffset) {
  $ports = @{BALANCE_AGENT_URL=18201;TRANSFER_AGENT_URL=18202;WEALTH_ADVISOR_AGENT_URL=18203;
    WEALTH_PURCHASE_AGENT_URL=18204;GENERAL_ASSISTANT_AGENT_URL=18205;DEBIT_AGENT_URL=18206;CREDIT_AGENT_URL=18207}
  $result = @{}
  foreach ($key in $ports.Keys) {
    $port = [int]$ports[$key] + $PortOffset
    if ($port -lt 1 -or $port -gt 65535) { throw 'Bank delegation port is outside the valid range' }
    $result[$key] = 'http://127.0.0.1:' + $port
  }
  return $result
}

function Get-JiuwenBankBuiltJar([string]$RepoRoot, $Proof, [string]$ModuleName, [string]$ArtifactFile) {
  $suffix = '/' + $ModuleName + '/target/' + $ArtifactFile
  $rows = @($Proof.bankJars | Where-Object { ([string]$_.file).Replace('\','/').EndsWith($suffix, [StringComparison]::Ordinal) })
  if ($rows.Count -ne 1) { throw 'Missing or ambiguous built bank artifact' }
  $row = $rows[0]
  $path = [IO.Path]::GetFullPath((Join-Path $RepoRoot $row.file))
  $owned = [IO.Path]::GetFullPath((Join-Path $RepoRoot 'tmp/test')).TrimEnd('/','\') + [IO.Path]::DirectorySeparatorChar
  if (-not $path.StartsWith($owned, [StringComparison]::OrdinalIgnoreCase)) { throw 'Built bank artifact is not run-owned' }
  $item = Get-Item -LiteralPath $path -ErrorAction Stop
  for ($part = $item; $part -and $part.FullName.StartsWith($owned, [StringComparison]::OrdinalIgnoreCase); $part = $part.Parent) {
    if ($part.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Built bank artifact traverses a reparse point' }
    if ($part -is [IO.FileInfo]) { $part = $part.Directory; if ($part.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Built bank artifact parent is a reparse point' } }
  }
  if ($item.PSIsContainer -or $item.Length -ne $row.bytes -or (Get-FileHash -LiteralPath $path).Hash -ne $row.sha256) {
    throw 'Built bank artifact differs from frozen proof'
  }
  return $path
}

function Sync-JiuwenEmbeddedArtifact([string]$Source, [string]$Target) {
  $expected = (Get-FileHash -LiteralPath $Source -Algorithm SHA256 -ErrorAction Stop).Hash
  if ((Get-FileHash -LiteralPath $Target -Algorithm SHA256 -ErrorAction Stop).Hash -eq $expected) { return $false }
  Copy-Item -LiteralPath $Source -Destination $Target -Force -ErrorAction Stop
  if ((Get-FileHash -LiteralPath $Target -Algorithm SHA256 -ErrorAction Stop).Hash -ne $expected) {
    throw 'Embedded artifact copy verification failed'
  }
  return $true
}

function Copy-JiuwenVendorMock([string]$ReportPath, [string]$CarrierDirectory, [string]$Destination) {
  $report = Get-Content -LiteralPath $ReportPath -Raw -ErrorAction Stop | ConvertFrom-Json
  if ($report.commit -notmatch '^[a-f0-9]{40}$' -or $report.scanExitCode -ne 0 -or $report.files -lt 1) {
    throw 'Invalid or unsuccessful vendor snapshot report'
  }
  $vendor = Get-Content -LiteralPath (Join-Path $CarrierDirectory 'VENDOR.md') -Raw -ErrorAction Stop
  if (-not $vendor.Contains([string]$report.commit)) { throw 'Snapshot revision does not match VENDOR registration' }
  $upstream = [IO.Path]::GetFullPath((Join-Path $CarrierDirectory 'upstream'))
  $prefix = $upstream.TrimEnd('/','\') + [IO.Path]::DirectorySeparatorChar
  $manifest = Join-Path (Split-Path $ReportPath) 'upstream-sha256.txt'
  $entries = @{}
  foreach ($line in Get-Content -LiteralPath $manifest -ErrorAction Stop) {
    if ($line -notmatch '^([A-Fa-f0-9]{64})  (.+)$') { throw 'Malformed vendor source manifest' }
    $sha = $Matches[1]; $relative = $Matches[2]
    $absolute = [IO.Path]::GetFullPath((Join-Path $upstream $relative))
    if (-not $absolute.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase) -or $entries.ContainsKey($absolute)) {
      throw 'Duplicate or escaping vendor source manifest entry'
    }
    $item = Get-Item -LiteralPath $absolute -ErrorAction Stop
    if ($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw 'Invalid vendor source file' }
    if ((Get-FileHash -LiteralPath $absolute -Algorithm SHA256).Hash -ne $sha) { throw 'Vendor source bytes changed' }
    $entries[$absolute] = $sha
  }
  # Maven outputs are permitted, but not extra source/config files. The snapshot itself never contains target/.
  $files = @(Get-ChildItem -LiteralPath $upstream -File -Recurse -Force -ErrorAction Stop | Where-Object {
    $relative = [IO.Path]::GetRelativePath($upstream, $_.FullName)
    -not (($relative -split '[/\\]') -contains 'target')
  })
  if ($entries.Count -ne $report.files -or $files.Count -ne $entries.Count) { throw 'Vendor source set changed' }
  foreach ($file in $files) { if (-not $entries.ContainsKey($file.FullName)) { throw 'Unlisted vendor source file' } }
  $mock = Join-Path $upstream 'bank-intent-acceptance-demo/mock_reranker.py'
  if (-not $entries.ContainsKey($mock)) { throw 'Mock missing from vendor source manifest' }
  Copy-Item -LiteralPath $mock -Destination $Destination -Force -ErrorAction Stop
  if ((Get-FileHash -LiteralPath $Destination).Hash -ne $entries[$mock]) { throw 'Mock snapshot copy verification failed' }
  return @{commit=$report.commit; sha256=$entries[$mock]; files=$entries.Count}
}
function Assert-JiuwenOwnedPlatformLaunch($RepositoryRoot,$OwnedRoot,[int]$BackendPort,$Jdbc,$RunId) {
  $allowed=[IO.Path]::GetFullPath((Join-Path $RepositoryRoot 'tmp/test/jiuwen-task6')).TrimEnd('\')+'\'
  $full=[IO.Path]::GetFullPath($OwnedRoot)
  if(!$full.StartsWith($allowed,[StringComparison]::OrdinalIgnoreCase) -or !(Test-Path -LiteralPath $full -PathType Container)) {throw 'Foreign owned platform root'}
  $cursor=Get-Item -LiteralPath $full
  while($cursor -and $cursor.FullName.Length -ge $allowed.TrimEnd('\').Length) {
    if($cursor.Attributes -band [IO.FileAttributes]::ReparsePoint){throw 'Owned platform links are forbidden'}
    $cursor=$cursor.Parent
  }
  if((Get-Item -LiteralPath (Join-Path $full 'db')).Attributes -band [IO.FileAttributes]::ReparsePoint){throw 'Owned database links are forbidden'}
  $proof=Get-Content -LiteralPath (Join-Path $full 'owned-launch-proof.json') -Raw | ConvertFrom-Json
  $expectedJdbc='jdbc:h2:file:'+$full.Replace('\','/')+'/db/observability;MODE=MySQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE'
  if($BackendPort -in @(8080,8765,9090) -or $proof.backendUrl -cne ('http://127.0.0.1:'+$BackendPort) -or $proof.jdbc -cne $expectedJdbc -or $Jdbc -cne $expectedJdbc -or $proof.runId -cne $RunId -or $RunId -cne (Split-Path $full -Leaf) -or [IO.Path]::GetFullPath($proof.runRoot) -ine $full){throw 'Owned platform launch binding mismatch'}
  $ui=[uri]$proof.uiUrl
  if($ui.Scheme -cne 'http' -or $ui.Host -cne '127.0.0.1' -or $ui.Port -in @(80,8080,8765,9090,$BackendPort) -or $ui.UserInfo -or $ui.Query -or $ui.Fragment -or $ui.AbsolutePath -cne '/' -or $proof.backendPid -le 0 -or $proof.uiPid -le 0){throw 'Invalid owned UI/process binding'}
  return $proof
}

function Test-JiuwenOwnedProcessLineage([int]$Listener,[int]$Owner,$Parents) {
  $visited=[Collections.Generic.HashSet[int]]::new()
  while($Listener -gt 0 -and $visited.Add($Listener)) {
    if($Listener -eq $Owner){return $true}
    if(!$Parents.ContainsKey($Listener)){return $false}
    $Listener=[int]$Parents[$Listener]
  }
  return $false
}

