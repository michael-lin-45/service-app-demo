<#
C-11 身份准入联调窗（直连 workflow-bank 18411；gateway 只证明 Authorization 透传，本轮排除）。

窗口组成（仅本工作树自有进程）：
  redis 6385     使用 tmp/test/p09-c11/redis-6385.conf（自有目录/RDB、无密码、仅本机）
  stub  18309    adapter/testing/deterministic_model.py（工具体调用计数来源）
  java  18411    workflow-bank（identity.enabled=true，catalog + Redis 6385）
用例执行：scripts/observability/p09_c11_identity_cases.py

明确 NOT_RUN：
  - gateway 会话连续性（gateway.py 本轮不转发 sessionId）
  - C-12 / Root 的 HTTP 级联调（只有组件与组合钩子，没有 HTTP 端点）
  - C-13 公开提交（本轮不接）

用法：
  pwsh -File scripts/observability/run-p09-c11-identity-window.ps1 -PreflightOnly
  pwsh -File scripts/observability/run-p09-c11-identity-window.ps1 -DryRun
  pwsh -File scripts/observability/run-p09-c11-identity-window.ps1
#>
[CmdletBinding()]
param(
  [string]$RunRoot = '',
  [string]$CatalogFile = '',
  [string]$TokensFile = '',
  [string]$RedisConf = '',
  [string]$RedisServer = 'D:\Tools\Redis\bin\redis-server.exe',
  [string]$MavenRepo = 'C:\Users\Administrator\AppData\Local\Temp\c11-m2',
  [string]$Jar = '',
  [switch]$SkipBuild,
  [switch]$PreflightOnly,
  [switch]$DryRun,
  [switch]$BuildOnly,
  [int]$MinFreeMemoryMB = 2500,
  [double]$MinFreeDiskGB = 2.0,
  [int]$JavaReadyTimeoutSec = 180,
  [int]$StubReadyTimeoutSec = 30
)

$ErrorActionPreference = 'Stop'
$repoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$PORTS = [ordered]@{ redis = 6385; java = 18411; stub = 18309 }
$SHARED_REDIS_PORT = 6379
$CHAT_PATH = '/api/jiuwen/workflow-bank/chat'
$SYSTEM_KEY = 'mobile-bank-jiuwen-java'

if (-not $CatalogFile) { $CatalogFile = Join-Path $repoRoot 'tmp/test/p09-c11/catalog.json' }
if (-not $TokensFile) { $TokensFile = Join-Path $repoRoot 'tmp/test/p09-c11/tokens.json' }
if (-not $RedisConf) { $RedisConf = Join-Path $repoRoot 'tmp/test/p09-c11/redis-6385.conf' }
if (-not $RunRoot) { $RunRoot = Join-Path $repoRoot ('tmp/test/p09-c11/runs/' + (Get-Date -Format 'yyyyMMdd-HHmmss')) }
$RunRoot = [IO.Path]::GetFullPath($RunRoot)

$WORKFLOW_DIR = Join-Path $repoRoot 'demo/mobile-bank-jiuwen-java/adapter/workflow-bank'
$STUB_MODEL = Join-Path $repoRoot 'demo/mobile-bank-jiuwen-java/adapter/testing/deterministic_model.py'
$CASES = Join-Path $repoRoot 'scripts/observability/p09_c11_identity_cases.py'

$script:Started = @()
$script:ResultCode = 0

function Write-Step([string]$Message) { Write-Host "[c11] $Message" }
function Write-JsonFile([string]$Path, $Object) {
  $dir = Split-Path -Parent $Path
  if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
  ($Object | ConvertTo-Json -Depth 12) | Set-Content -Path $Path -Encoding utf8
}
function New-RunDir([string]$Path) {
  if (Test-Path $Path) {
    if (@(Get-ChildItem $Path -Force -ErrorAction SilentlyContinue).Count -gt 0) { throw "RUNROOT_NOT_EMPTY: $Path" }
  } else { New-Item -ItemType Directory -Path $Path -Force | Out-Null }
  foreach ($dir in @('logs', 'wb-data', 'p05-evidence')) { New-Item -ItemType Directory -Path (Join-Path $Path $dir) -Force | Out-Null }
  return $Path
}
function Get-Listeners([int[]]$Ports) {
  $result = @()
  foreach ($line in (& netstat.exe -ano 2>$null)) {
    if ($line -match '^\s*TCP\s+(\S+):(\d+)\s+(\S+)\s+LISTENING\s+(\d+)\s*$') {
      $port = [int]$matches[2]
      if ($Ports -contains $port) {
        $result += [pscustomobject]@{ port = $port; pid = [int]$matches[4]; local = $matches[1] }
      }
    }
  }
  return $result
}
function Get-ResourceSnapshot {
  # Win32_OperatingSystem.FreePhysicalMemory 单位是 KB，这里统一换算成 MB。
  $freeMB = [int]((Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory / 1KB)
  $disk = Get-PSDrive -Name ([IO.Path]::GetPathRoot($repoRoot).TrimEnd(':\')) -ErrorAction SilentlyContinue
  $freeGB = if ($disk) { [math]::Round($disk.Free / 1GB, 2) } else { $null }
  return [ordered]@{ at = (Get-Date).ToUniversalTime().ToString('o'); freeMemoryMB = $freeMB; freeDiskGB = $freeGB }
}
function Get-OwnedProcessInfo([int]$ProcessId) {
  return Get-CimInstance Win32_Process -Filter "ProcessId=$ProcessId" -ErrorAction SilentlyContinue
}
function Start-OwnedProcess {
  param([string]$Name, [string]$FilePath, [string[]]$ArgumentList, [string]$WorkingDirectory, [hashtable]$EnvVars, [string]$LogDir)
  $saved = @{}
  try {
    if ($EnvVars) {
      foreach ($key in $EnvVars.Keys) {
        $saved[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
        [Environment]::SetEnvironmentVariable($key, [string]$EnvVars[$key], 'Process')
      }
    }
    $stdout = Join-Path $LogDir "$Name.out.log"
    $stderr = Join-Path $LogDir "$Name.err.log"
    $proc = Start-Process -FilePath $FilePath -ArgumentList $ArgumentList -WorkingDirectory $WorkingDirectory `
      -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr -WindowStyle Hidden
  } finally {
    foreach ($key in $saved.Keys) { [Environment]::SetEnvironmentVariable($key, $saved[$key], 'Process') }
  }
  $cim = Get-OwnedProcessInfo $proc.Id
  $record = [pscustomobject]@{
    name = $Name; pid = $proc.Id; createdAt = $(if ($cim) { ([datetime]$cim.CreationDate).ToUniversalTime().ToString('o') } else { $null })
    startedAt = (Get-Date).ToUniversalTime().ToString('o'); stdout = $stdout; stderr = $stderr
  }
  $script:Started += $record
  return $record
}
function Stop-OwnedProcess($Record) {
  if (-not $Record) { return }
  $cim = Get-OwnedProcessInfo $Record.pid
  if (-not $cim) { return [ordered]@{ name = $Record.name; pid = $Record.pid; state = 'already_exited' } }
  if ($Record.createdAt -and ([datetime]$cim.CreationDate).ToUniversalTime().ToString('o') -ne $Record.createdAt) {
    return [ordered]@{ name = $Record.name; pid = $Record.pid; state = 'pid_reused_skipped' }
  }
  $peak = $null
  try { $peak = (Get-Process -Id $Record.pid -ErrorAction Stop).PeakWorkingSet64 } catch {}
  Stop-Process -Id $Record.pid -ErrorAction SilentlyContinue
  $null = Wait-Process -Id $Record.pid -Timeout 20 -ErrorAction SilentlyContinue
  return [ordered]@{ name = $Record.name; pid = $Record.pid; state = 'stopped'; peakWorkingSetMB = $(if ($peak) { [math]::Round($peak / 1MB, 1) } else { $null }) }
}
function Wait-HttpJson {
  param([string]$Url, [scriptblock]$Predicate, [int]$TimeoutSec, [string]$Name)
  $deadline = (Get-Date).AddSeconds($TimeoutSec)
  $last = 'no_attempt'
  while ((Get-Date) -lt $deadline) {
    try {
      $response = Invoke-WebRequest -Uri $Url -TimeoutSec 3 -SkipHttpErrorCheck
      $body = $null
      try { $body = $response.Content | ConvertFrom-Json } catch {}
      if ($response.StatusCode -ge 200 -and $response.StatusCode -lt 300 -and (& $Predicate $body)) {
        return @{ ok = $true; at = (Get-Date).ToUniversalTime().ToString('o'); status = $response.StatusCode }
      }
      $snippet = $response.Content
      if ($snippet -and $snippet.Length -gt 400) { $snippet = $snippet.Substring(0, 400) + '…' }
      $last = "status=$($response.StatusCode) body=$snippet"
    } catch { $last = $_.Exception.Message }
    Start-Sleep -Milliseconds 800
  }
  return @{ ok = $false; reason = "$Name not ready: $last" }
}

function Invoke-Preflight {
  $problems = @()
  foreach ($path in @($CatalogFile, $TokensFile, $RedisConf, $STUB_MODEL, $CASES)) {
    if (-not (Test-Path -LiteralPath $path)) { $problems += "missing: $path" }
  }
  if (-not $RedisServer -or -not (Test-Path -LiteralPath $RedisServer)) { $problems += "redis-server missing: $RedisServer" }
  if (-not (Test-Path -LiteralPath $MavenRepo)) { $problems += "isolated maven repo missing: $MavenRepo" }
  $snapshot = Get-ResourceSnapshot
  if ($snapshot.freeMemoryMB -lt $MinFreeMemoryMB) { $problems += "freeMemoryMB=$($snapshot.freeMemoryMB) < $MinFreeMemoryMB" }
  if ($null -ne $snapshot.freeDiskGB -and $snapshot.freeDiskGB -lt $MinFreeDiskGB) { $problems += "freeDiskGB=$($snapshot.freeDiskGB) < $MinFreeDiskGB" }
  $listeners = Get-Listeners @($PORTS.values)
  if ($listeners.Count -gt 0) { $problems += 'ports occupied: ' + (($listeners | ForEach-Object { "$($_.port)=pid$($_.pid)" }) -join ',') }
  $shared = Get-Listeners @($SHARED_REDIS_PORT)
  $config = $null
  if ((Test-Path -LiteralPath $CatalogFile) -and (Test-Path -LiteralPath $TokensFile) -and (Test-Path -LiteralPath $RedisConf)) {
    $raw = & python $CASES --verify-config --catalog $CatalogFile --tokens $TokensFile 2>&1
    try { $config = ($raw -join "`n") | ConvertFrom-Json } catch { $problems += 'config check output unparsable' }
    if ($config -and $config.status -ne 'PASS') { $problems += 'config check FAIL: ' + ($config.problems -join '; ') }
  }
  return [ordered]@{
    at = (Get-Date).ToUniversalTime().ToString('o')
    status = $(if ($problems.Count -eq 0) { 'PASS' } else { 'FAIL' })
    problems = $problems
    resources = $snapshot
    thresholds = @{ minFreeMemoryMB = $MinFreeMemoryMB; minFreeDiskGB = $MinFreeDiskGB }
    ports = @{ redis = $PORTS.redis; java = $PORTS.java; stub = $PORTS.stub; listeners = @($listeners) }
    sharedRedis = @{ port = $SHARED_REDIS_PORT; listeners = @($shared) }
    config = $config
    mavenRepo = $MavenRepo
    jar = $Jar
  }
}

function Reset-IsolatedRepoTracking([string]$Repo) {
  # 隔离仓里的 _remote.repositories 记录了构件来源 id（如 closure-file）；Maven 3.9 离线模式
  # 会把这些构件判为 "present, but unavailable"。只清理本窗隔离仓的这份内部元数据，
  # 使构件按本地安装处理；不触碰用户 .m2、共享闭包和任何源码。
  $removed = 0
  $items = @(Get-ChildItem -LiteralPath $Repo -Filter '_remote.repositories' -Recurse -File -Force -ErrorAction SilentlyContinue)
  foreach ($item in $items) {
    Remove-Item -LiteralPath $item.FullName -Force -ErrorAction SilentlyContinue
    $removed++
  }
  return $removed
}

function Remove-TestScopeDependencies([string]$PomPath) {
  # 运行期窗口不跑测试；隔离仓未收录 test 作用域构件（mockito-junit-jupiter、hamcrest 等在可用闭包里也没有）。
  # 只改 run 目录里的 pom 副本，移除 test 作用域依赖，源 pom 不动。
  $doc = New-Object System.Xml.XmlDocument
  $doc.Load($PomPath)
  $removed = 0
  foreach ($node in @($doc.SelectNodes('//*[local-name()="dependency"]'))) {
    $scope = $node.SelectSingleNode('*[local-name()="scope"]')
    if ($scope -and $scope.InnerText.Trim() -eq 'test') {
      $node.ParentNode.RemoveChild($node) | Out-Null
      $removed++
    }
  }
  $doc.Save($PomPath)
  return $removed
}

function Invoke-Build {
  $buildDir = Join-Path $RunRoot 'build'
  $srcCopy = Join-Path $buildDir 'workflow-bank-src'
  if (Test-Path $srcCopy) { [IO.Directory]::Delete($srcCopy, $true) }
  New-Item -ItemType Directory -Path $srcCopy -Force | Out-Null
  # 只复制源码，落在 run 目录构建；不写仓内 target，不使用共享闭包。
  Copy-Item -LiteralPath (Join-Path $WORKFLOW_DIR 'pom.xml') -Destination (Join-Path $srcCopy 'pom.xml') -Force
  & robocopy.exe (Join-Path $WORKFLOW_DIR 'src') (Join-Path $srcCopy 'src') /E /NFL /NDL /NJH /NJS /NP | Out-Null
  if ($LASTEXITCODE -ge 8) { throw "workflow-bank 源码复制失败：exit=$LASTEXITCODE" }
  $testDepsRemoved = Remove-TestScopeDependencies (Join-Path $srcCopy 'pom.xml')
  $mvnExe = (Get-Command mvn.cmd -ErrorAction Stop).Source
  $out = Join-Path $RunRoot 'logs/build-workflow-bank.log'
  $err = Join-Path $RunRoot 'logs/build-workflow-bank.err.log'
  # Maven 3.9.16 已移除 -llr（legacy local repository）；离线解析只靠 -o + 隔离仓绝对路径。
  $trackingCleared = Reset-IsolatedRepoTracking $MavenRepo
  # 隔离仓只覆盖编译/运行期构件；test 作用域构件未入仓，用 maven.test.skip 连测试期解析一并跳过。
  $proc = Start-Process -FilePath $mvnExe -WorkingDirectory $srcCopy -NoNewWindow -Wait -PassThru `
    -ArgumentList @('-B', '-q', '-o', "-Dmaven.repo.local=`"$MavenRepo`"", '-Dmaven.test.skip=true', 'package') `
    -RedirectStandardOutput $out -RedirectStandardError $err
  if ($proc.ExitCode -ne 0) { throw "workflow-bank 构建失败：exit=$($proc.ExitCode)，日志 $out / $err" }
  $jar = Get-ChildItem (Join-Path $srcCopy 'target') -Filter 'workflow-bank-*.jar' |
    Where-Object { $_.Name -notlike '*sources*' -and $_.Name -notlike '*original*' } | Select-Object -First 1
  if (-not $jar) { throw 'workflow-bank 构建未产出可执行 jar' }
  return @{ jar = $jar.FullName; sha256 = (Get-FileHash $jar.FullName -Algorithm SHA256).Hash; bytes = $jar.Length; trackingMetadataCleared = $trackingCleared; testDepsRemoved = $testDepsRemoved }
}

# ---------------------------------------------------------------- preflight
$preflight = Invoke-Preflight
Write-JsonFile (Join-Path $repoRoot 'tmp/test/p09-c11/preflight.json') $preflight
Write-Step ("preflight: {0} freeMemoryMB={1} freeDiskGB={2} ports={3}" -f $preflight.status,
  $preflight.resources.freeMemoryMB, $preflight.resources.freeDiskGB,
  $(if ($preflight.ports.listeners.Count -eq 0) { 'free' } else { 'occupied' }))
if ($preflight.status -ne 'PASS') {
  Write-Step ('STOP: ' + ($preflight.problems -join ' | '))
  exit 3
}
if ($PreflightOnly) { exit 0 }
if ($DryRun) {
  Write-Step 'DryRun：preflight 通过；未构建、未启动任何进程。'
  exit 0
}
if ($BuildOnly) {
  $null = New-RunDir $RunRoot
  $build = Invoke-Build
  Write-JsonFile (Join-Path $RunRoot 'build-summary.json') $build
  Write-Step ("BuildOnly：jar={0} sha256={1} bytes={2} trackingCleared={3}（未启动任何进程）" -f $build.jar, $build.sha256, $build.bytes, $build.trackingMetadataCleared)
  exit 0
}

# ---------------------------------------------------------------- window
$null = New-RunDir $RunRoot
$window = [ordered]@{ runId = (Split-Path -Leaf $RunRoot); startedAt = (Get-Date).ToUniversalTime().ToString('o') }
try {
  $resourcesBefore = Get-ResourceSnapshot
  if ($Jar) {
    if (-not (Test-Path -LiteralPath $Jar)) { throw "JAR_MISSING: $Jar" }
    $build = @{ jar = (Resolve-Path $Jar).Path; sha256 = (Get-FileHash $Jar -Algorithm SHA256).Hash; bytes = (Get-Item $Jar).Length; source = 'reused' }
  } elseif ($SkipBuild) {
    throw 'JAR_REQUIRED_WITH_SKIP_BUILD'
  } else {
    Write-Step '构建 workflow-bank（离线，隔离仓）'
    $build = Invoke-Build
  }
  $window.build = $build
  $window.catalog = @{ file = $CatalogFile; sha256 = (Get-FileHash $CatalogFile -Algorithm SHA256).Hash }

  # 1. 私有 Redis 6385（固定模板，自有目录/RDB，无密码仅本机）
  Write-Step '启动 Redis(6385)'
  $redisProc = Start-OwnedProcess -Name 'redis' -FilePath $RedisServer -ArgumentList @($RedisConf) `
    -WorkingDirectory (Join-Path $repoRoot 'tmp/test/p09-c11') -LogDir (Join-Path $RunRoot 'logs')
  $redisReady = $false
  for ($i = 0; $i -lt 40; $i++) {
    if ((Get-Listeners @($PORTS.redis)).Count -gt 0) { $redisReady = $true; break }
    Start-Sleep -Milliseconds 300
  }
  if (-not $redisReady) { throw 'Redis 未在 6385 监听' }
  $window.redis = @{ port = $PORTS.redis; pid = $redisProc.pid; config = $RedisConf; database = 0; password = 'none' }

  # 2. 桩模型 18309（工具体调用计数）
  Write-Step '启动桩模型(18309)'
  $audit = Join-Path $RunRoot 'logs/stub-model-audit.ndjson'
  $stubProc = Start-OwnedProcess -Name 'stub-model' -FilePath 'python' `
    -ArgumentList @($STUB_MODEL, '--port', "$($PORTS.stub)", "--audit-file=$audit") `
    -WorkingDirectory (Split-Path $STUB_MODEL) -LogDir (Join-Path $RunRoot 'logs')
  $stubReady = Wait-HttpJson -Url "http://127.0.0.1:$($PORTS.stub)/health" `
    -Predicate { param($body) $body -and $body.status -eq 'UP' } -TimeoutSec $StubReadyTimeoutSec -Name 'stub'
  if (-not $stubReady.ok) { throw "桩模型未就绪：$($stubReady.reason)" }

  # 3. workflow-bank 18411（identity.enabled=true）
  Write-Step '启动 workflow-bank(18411)，identity.enabled=true'
  $wfEnv = @{ SPRING_APPLICATION_JSON = (@{ 'workflow.bank.model.api-key' = 'fixture-not-a-credential' } | ConvertTo-Json -Compress) }
  $wfArgs = @(
    '-Xms64m', '-Xmx768m', '-XX:MaxMetaspaceSize=256m', '-XX:ActiveProcessorCount=2', '-Dfile.encoding=UTF-8',
    '-jar', $build.jar,
    "--server.port=$($PORTS.java)", '--server.address=127.0.0.1',
    '--workflow.bank.owner-registered=true', '--workflow.bank.execution-mode=agent',
    '--workflow.bank.ingest-token=fixture-ingest-token',
    "--workflow.bank.data-dir=$(Join-Path $RunRoot 'wb-data')",
    "--workflow.bank.p05-evidence-dir=$(Join-Path $RunRoot 'p05-evidence')",
    "--workflow.bank.model.api-base=http://127.0.0.1:$($PORTS.stub)/v1",
    '--workflow.bank.model.name=bank-fixture-a',
    '--workflow.bank.identity.enabled=true',
    '--workflow.bank.identity.deployment-kind=DEMO_SIMULATION',
    "--workflow.bank.identity.catalog-file=$CatalogFile",
    '--workflow.bank.identity.redis-host=127.0.0.1',
    "--workflow.bank.identity.redis-port=$($PORTS.redis)"
  )
  $wfProc = Start-OwnedProcess -Name 'workflow-bank' -FilePath 'java' -ArgumentList $wfArgs `
    -WorkingDirectory $RunRoot -EnvVars $wfEnv -LogDir (Join-Path $RunRoot 'logs')
  $wfReady = Wait-HttpJson -Url "http://127.0.0.1:$($PORTS.java)/api/jiuwen/workflow-bank/runtime-info" `
    -Predicate { param($body) $body -and $body.ready -eq $true -and $body.identity_enabled -eq $true -and $body.execution_mode -eq 'agent' } `
    -TimeoutSec $JavaReadyTimeoutSec -Name 'workflow-bank'
  if (-not $wfReady.ok) { throw "workflow-bank 未就绪：$($wfReady.reason)" }
  $window.resourcesAfterReady = Get-ResourceSnapshot

  # 4. 用例（直连 18411）
  Write-Step '运行 C-11 用例'
  $cases = & python $CASES --base-url "http://127.0.0.1:$($PORTS.java)" `
    --stub-health "http://127.0.0.1:$($PORTS.stub)/health" --redis-port $PORTS.redis `
    --catalog $CatalogFile --tokens $TokensFile --run-dir $RunRoot
  $caseCode = $LASTEXITCODE
  $window.casesExitCode = $caseCode
  $window.resourcesAfterCases = Get-ResourceSnapshot
} catch {
  $window.error = $_.Exception.Message
  $script:ResultCode = 1
  Write-Step "FAILED: $($window.error)"
} finally {
  Write-Step '回收（workflow-bank → stub → redis）'
  $window.recycle = @()
  foreach ($name in @('workflow-bank', 'stub-model', 'redis')) {
    $record = $script:Started | Where-Object { $_.name -eq $name } | Select-Object -Last 1
    if ($record) { $window.recycle += Stop-OwnedProcess $record }
  }
  $window.resourcesAfterRecycle = Get-ResourceSnapshot
  $window.portsAfterRecycle = @(Get-Listeners @($PORTS.values))
  $window.residue = [ordered]@{
    runDir = $RunRoot
    buildDir = (Join-Path $RunRoot 'build')
    redisDir = (Join-Path $repoRoot 'tmp/test/p09-c11/redis')
    note = '全部位于 tmp/（.gitignore 已忽略）；Redis save="" + appendonly no，不落 RDB；无凭据写入 run 目录'
  }
  $window.finishedAt = (Get-Date).ToUniversalTime().ToString('o')
  Write-JsonFile (Join-Path $RunRoot 'window-summary.json') $window
  Write-Step ("回收后端口残留={0}" -f $(if ($window.portsAfterRecycle.Count -eq 0) { 'none' } else { ($window.portsAfterRecycle | ForEach-Object { $_.port }) -join ',' }))
}
exit $script:ResultCode
