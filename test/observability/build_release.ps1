# P06 候选 release 组装 + 执行输入基准冻结（正式入口，可重跑）
#
# 行为：真实复制制品（Copy-Item，逐件复核 SHA 与 fsutil hardlink list 为 1），
# 从冻结 jar 的 BOOT-INF/lib 抽取 ext/h2，用当前源码 javac 重编译 tapclasses，
# 用 Write-P06ExecutionSourceBaseline 一次性写 execution-inputs-baseline.json，
# 再写含 executionInputsBaseline 锚的 manifest，并按 §5.3 另存 manifest 到证据目录。
#
# 不启动任何服务、不占用端口。release 目录 create-only：已存在即失败，不覆盖。
param(
  [string]$Repo = '',
  [string]$ReleaseRoot = '',
  [string]$RunRoot = '',
  [string]$EvidenceRoot = '',
  [string]$ReleaseId = '',
  [string]$RoundTag = 'p06d',
  [string]$Round = 'p06d-1106',
  [string]$Scope = 'P06 C 段单轮候选：平台后端 + balance SUT + intent agent + export/ingest tap + collector + ext + tapclasses',
  [string]$NotIncluded = 'observability UI、bank UI、Swarm、debit/credit/wealth-advisor/general-assistant、workflow-bank 载体；redis 作为外部辅助进程只登记路径与 SHA，未复制',
  [string]$BuildInputNote = '既有构建产物复用，非本轮重打：backend 取 9f6f3c5 构建输出，balance/intent 取 687cf11 构建输出；ext 取冻结 balance jar 内嵌 BOOT-INF/lib；tapclasses 由当前源码 javac 重编译',
  [string]$BackendJarSource = 'D:/GitHub/closures/r37-closure70-1103-cache/builds/9f6f3c5/observability-backend/observability-backend-0.1.0-SNAPSHOT.jar',
  [string]$BalanceJarSource = 'D:/GitHub/closures/r37-closure70-1103-cache/builds/687cf11/balance/bank-balance-agent-runtime-0.1.2.jar',
  [string]$AgentJarSource = 'D:/GitHub/closures/r37-closure70-1103-cache/builds/687cf11/intent/bank-intent-agent-runtime-0.1.2.jar',
  [string]$ProtobufJarSource = 'D:/GitHub/closures/r37-observation-1102-cache/repository/com/google/protobuf/protobuf-java/4.33.2/protobuf-java-4.33.2.jar',
  [string]$OtlpJarSource = 'D:/GitHub/closures/r37-observation-1102-cache/repository/io/opentelemetry/proto/opentelemetry-proto/1.5.0-alpha/opentelemetry-proto-1.5.0-alpha.jar',
  [string]$CollectorConfigSource = 'test/observability/fixtures/native-span-layers-collector.yaml',
  [string]$CollectorExeSource = 'observability/otelcol-contrib.exe',
  [string]$TapSource = 'test/observability/OtlpTraceTap.java',
  [string]$H2Entry = 'BOOT-INF/lib/h2-2.3.232.jar',
  [string[]]$ExtJarNames = @(
    'agent-core-ext-intent-suite-0.1.2.jar',
    'agent-core-ext-tool-guardrail-0.1.2.jar',
    'agent-service-adapters-agentcore-ext-0.1.2.jar',
    'agent-service-spec-ext-0.1.2.jar'
  ),
  [string]$RedisPath = 'D:/Tools/Redis/bin/redis-server.exe',
  [string]$SdkScopeInventoryPath = '',
  [string]$AdapterScopePrefix = 'bank.'
)
$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($Repo)) { $Repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }
if ([string]::IsNullOrWhiteSpace($ReleaseRoot)) { $ReleaseRoot = Join-Path $Repo 'tmp/test/releases' }
if ([string]::IsNullOrWhiteSpace($RunRoot)) { $RunRoot = Join-Path $Repo 'tmp/test/p06-offline' }
if ([string]::IsNullOrWhiteSpace($EvidenceRoot)) { $EvidenceRoot = Join-Path $Repo 'docs/tests/observability/evidence' }
if ([string]::IsNullOrWhiteSpace($ReleaseId)) {
  $ReleaseId = 'jiuwen-' + $RoundTag + '-' + (Get-Date -Format 'MMdd') + '-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
}
if ([string]::IsNullOrWhiteSpace($SdkScopeInventoryPath)) { $SdkScopeInventoryPath = Join-Path $Repo 'test/observability/p06_sdk_scope_inventory.json' }
. (Join-Path $Repo 'test/observability/p06_evidence_bind.ps1')

if (-not (Test-Path -LiteralPath (Join-Path $Repo $CollectorConfigSource) -PathType Leaf) -and $CollectorConfigSource -notmatch '^[A-Za-z]:') { $CollectorConfigSource = Join-Path $Repo $CollectorConfigSource }
if (-not (Test-Path -LiteralPath (Join-Path $Repo $CollectorExeSource) -PathType Leaf) -and $CollectorExeSource -notmatch '^[A-Za-z]:') { $CollectorExeSource = Join-Path $Repo $CollectorExeSource }
if (-not (Test-Path -LiteralPath (Join-Path $Repo $TapSource) -PathType Leaf) -and $TapSource -notmatch '^[A-Za-z]:') { $TapSource = Join-Path $Repo $TapSource }

$release = Join-Path $ReleaseRoot $ReleaseId
$scratch = Join-Path $RunRoot ('work-' + $ReleaseId)
$head = (& git -C $Repo rev-parse HEAD | Out-String).Trim()
$dirty = @(& git -C $Repo status --porcelain | ForEach-Object { ([string]$_).Trim() } | Where-Object { $_ })

function Get-LinkCount([string]$Path) {
  $text = (& fsutil hardlink list $Path 2>$null | Out-String)
  return (@($text -split "`r?`n" | Where-Object { $_.Trim() }).Count)
}

function Copy-Frozen([string]$Source, [string]$Target, [string]$Label) {
  if (-not (Test-Path -LiteralPath $Source -PathType Leaf)) { throw ("source missing: {0}" -f $Source) }
  Copy-Item -LiteralPath $Source -Destination $Target
  $srcHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $Source).Hash
  $dstHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $Target).Hash
  if ($srcHash -ne $dstHash) { throw ("copy hash mismatch: {0}" -f $Label) }
  $links = Get-LinkCount $Target
  if ($links -ne 1) { throw ("copy is a hardlink (linkCount={0}): {1}" -f $links, $Label) }
  Write-Output ("COPIED {0} sha={1} links={2}" -f $Label, $dstHash, $links)
  return $dstHash
}

function Copy-ZipEntry([string]$JarPath, [string]$EntryName, [string]$Target, [string]$Label) {
  $zip = [System.IO.Compression.ZipFile]::OpenRead($JarPath)
  try {
    $entry = $zip.Entries | Where-Object { $_.FullName -eq $EntryName }
    if (-not $entry) { throw ("zip entry missing: {0} in {1}" -f $EntryName, $JarPath) }
    $memory = New-Object System.IO.MemoryStream
    $stream = $entry.Open()
    try { $stream.CopyTo($memory) } finally { $stream.Dispose() }
    $bytes = $memory.ToArray()
    $memory.Dispose()
    [System.IO.File]::WriteAllBytes($Target, $bytes)
    $dstHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $Target).Hash
    Write-Output ("EXTRACTED {0} sha={1} bytes={2}" -f $Label, $dstHash, $bytes.Length)
    return $dstHash
  } finally { $zip.Dispose() }
}

# 1) create-only release 目录
New-Item -ItemType Directory -Path $release | Out-Null
Write-Output ('RELEASE_DIR=' + $release)
$extDir = Join-Path $release 'ext'
New-Item -ItemType Directory -Path $extDir | Out-Null

$backendJar = Join-Path $release 'observability-backend-0.1.0-SNAPSHOT.jar'
$balanceJar = Join-Path $release 'bank-balance-agent-runtime-0.1.2.jar'
$agentJar = Join-Path $release 'bank-intent-agent-runtime-0.1.2.jar'
$protoJar = Join-Path $release 'protobuf-java-4.33.2.jar'
$otlpJar = Join-Path $release 'opentelemetry-proto-1.5.0-alpha.jar'
$yamlDst = Join-Path $release 'native-span-layers-collector.yaml'
$collectorDst = Join-Path $release 'otelcol-contrib.exe'
$h2Dst = Join-Path $release 'h2-from-backend.jar'
$tapClassesDir = Join-Path $release 'tapclasses'
New-Item -ItemType Directory -Path $tapClassesDir | Out-Null

$null = Copy-Frozen $BackendJarSource $backendJar 'backendJar'
$null = Copy-Frozen $BalanceJarSource $balanceJar 'balanceJar'
$null = Copy-Frozen $AgentJarSource $agentJar 'agentJar'
$null = Copy-Frozen $ProtobufJarSource $protoJar 'protobufJar'
$null = Copy-Frozen $OtlpJarSource $otlpJar 'otlpJar'
$null = Copy-Frozen $CollectorConfigSource $yamlDst 'collectorConfig'
$null = Copy-Frozen $CollectorExeSource $collectorDst 'collectorExe'
$null = Copy-ZipEntry $backendJar $H2Entry $h2Dst 'h2Jar'

# ext 直接取冻结 balance jar 内嵌的 BOOT-INF/lib 同名件：本轮 classpath 实际就是这些字节。
$extPaths = New-Object System.Collections.Generic.List[string]
foreach ($name in @($ExtJarNames)) {
  $target = Join-Path $extDir $name
  $null = Copy-ZipEntry $balanceJar ('BOOT-INF/lib/' + $name) $target ('ext/' + $name)
  $extPaths.Add($target) | Out-Null
}

# 2) tapclasses：用当前源码重编译（纯本地 javac，不启服务）
$java = (Get-Command java).Source
$javac = Join-Path (Split-Path -Parent $java) 'javac.exe'
& $javac -encoding UTF-8 -cp ($protoJar + ';' + $otlpJar) -d $tapClassesDir $TapSource
if ($LASTEXITCODE -ne 0) { throw 'javac failed for OtlpTraceTap' }
Write-Output 'JAVAC_EXIT=0'
$tapClasses = @(Get-ChildItem -LiteralPath $tapClassesDir -File | Sort-Object Name)
foreach ($class in $tapClasses) { Write-Output ("TAPCLASS {0} sha={1}" -f $class.Name, (Get-FileHash -Algorithm SHA256 -LiteralPath $class.FullName).Hash) }

# 3) 执行输入基准（freeze-only，一次性；work 目录真实解包冻结 jar 取目录 digest）
$toolchainJava = (((& $java -version 2>&1 | Out-String).Trim() -split "`r?`n")[0])
$python = (Get-Command python).Source
$toolchainPython = (((& python --version 2>&1 | Out-String).Trim() -split "`r?`n")[0])
$fixtureRel = 'demo/mobile-bank-jiuwen-java/adapter/testing/deterministic_model.py'
$rerankerRel = 'demo/mobile-bank-jiuwen-java/upstream/bank-intent-acceptance-demo/mock_reranker.py'
$releaseRef = 'release=' + $ReleaseId

$entries = New-Object System.Collections.Generic.List[object]
$entries.Add([ordered]@{
    role = 'fixture-model'; kind = 'git-blob-snapshot'; pathMode = 'git-blob-derived'
    path = $fixtureRel; sourceRef = $fixtureRel; sourceCommit = $head; sourceState = 'head-blob'
    loading = ('python <run>/fixtures/deterministic_model.py --port 19299 (bytes from HEAD:' + $fixtureRel + ')')
  }) | Out-Null
$entries.Add([ordered]@{
    role = 'mock-reranker-snapshot'; kind = 'git-blob-snapshot'; pathMode = 'git-blob-derived'
    path = $rerankerRel; sourceRef = $rerankerRel; sourceCommit = $head; sourceState = 'head-blob'
    loading = ('python <run>/mock_reranker.snapshot.py 18099 (bytes from HEAD:' + $rerankerRel + ')')
  }) | Out-Null
$entries.Add([ordered]@{
    role = 'balance-exploded-classpath'; kind = 'frozen-jar-extraction'; pathMode = 'jar-extraction-derived'
    path = $balanceJar; sourceRef = $releaseRef; sourceCommit = $head; sourceState = 'frozen-jar'
    loading = '-cp <run>/exploded/balance/BOOT-INF/classes;<run>/exploded/balance/BOOT-INF/lib/*;ext/*'
    digestMode = 'directory'
  }) | Out-Null
$entries.Add([ordered]@{
    role = 'balance-jar-source'; kind = 'frozen-manifest'; path = $balanceJar
    sourceRef = $releaseRef; sourceCommit = $head; sourceState = 'frozen-jar'
    loading = 'extracted into balance-exploded-classpath'
  }) | Out-Null
$index = 0
foreach ($extPath in $extPaths) {
  $entries.Add([ordered]@{
      role = ('ext-jar-' + $index); kind = 'frozen-manifest'; path = $extPath
      sourceRef = $releaseRef; sourceCommit = $head; sourceState = 'frozen-jar'
      loading = 'classpath entry'
    }) | Out-Null
  $index++
}
$entries.Add([ordered]@{ role = 'java'; kind = 'toolchain'; path = $java; sourceRef = $java; version = $toolchainJava; loading = 'java process launcher' }) | Out-Null
$entries.Add([ordered]@{ role = 'python'; kind = 'toolchain'; path = $python; sourceRef = $python; version = $toolchainPython; loading = 'fixture and reranker launcher' }) | Out-Null

$baselinePath = Join-Path $release 'execution-inputs-baseline.json'
$baseline = Write-P06ExecutionSourceBaseline -BaselinePath $baselinePath -Repo $Repo -Entries @($entries.ToArray()) -ReleaseId $ReleaseId -SourceCommit $head -WorkDirectory (Join-Path $scratch 'baseline-work')
$baselineFileSha = (Get-FileHash -Algorithm SHA256 -LiteralPath $baselinePath).Hash
Write-Output ('BASELINE_PATH=' + $baselinePath)
Write-Output ('BASELINE_FILE_SHA256=' + $baselineFileSha)
Write-Output ('BASELINE_SELF_SHA256=' + ([string]$baseline['baselineSha256']))

# 4) manifest（含 executionInputsBaseline 锚）
$hashOf = { param($p) (Get-FileHash -Algorithm SHA256 -LiteralPath $p).Hash }
$artifact = { param($p) [ordered]@{ path = $p; sha256 = (& $hashOf $p) } }
$redisSha = if (Test-Path -LiteralPath $RedisPath) { (& $hashOf $RedisPath) } else { '' }

# SDK span scope 允许清单：只从源码结构静态穷举，不从运行期 span 回填。
if (-not (Test-Path -LiteralPath $SdkScopeInventoryPath -PathType Leaf)) { throw ('sdk scope inventory source missing: ' + $SdkScopeInventoryPath) }
$inventory = ConvertFrom-Json -InputObject ([System.IO.File]::ReadAllText($SdkScopeInventoryPath))
$spanScopes = New-Object System.Collections.Generic.List[string]
$scopeEvidence = @()
foreach ($entry in @($inventory.entries)) {
  $scope = [string]$entry.scope
  if ([string]::IsNullOrWhiteSpace($scope)) { throw 'sdk scope inventory entry without scope' }
  if ([string]::IsNullOrWhiteSpace([string]$entry.sourceFile) -or [int]$entry.line -le 0) { throw ('sdk scope inventory entry lacks sourceFile/line: ' + $scope) }
  if ($spanScopes.Contains($scope)) { throw ('sdk scope inventory duplicate scope: ' + $scope) }
  $spanScopes.Add($scope) | Out-Null
  $scopeEvidence += [pscustomobject][ordered]@{ scope = $scope; sourceFile = [string]$entry.sourceFile; line = [int]$entry.line; kind = [string]$entry.kind; definition = [string]$entry.definition; usedAt = [string]$entry.usedAt }
}
if ($spanScopes.Count -eq 0) { throw 'sdk scope inventory is empty; an empty allowlist cannot prove adapter zero increment' }
Write-Output ('SDK_SCOPE_COUNT=' + $spanScopes.Count)
$inventoryRel = $SdkScopeInventoryPath
if ($SdkScopeInventoryPath.StartsWith($Repo, [System.StringComparison]::OrdinalIgnoreCase)) { $inventoryRel = $SdkScopeInventoryPath.Substring($Repo.Length).TrimStart('\', '/') }
$inventorySha = (& $hashOf $SdkScopeInventoryPath)
$tapClassArtifacts = @(foreach ($c in $tapClasses) { (& $artifact $c.FullName) })
$extArtifacts = @(foreach ($e in $extPaths) { (& $artifact $e) })

$manifest = [ordered]@{
  releaseId = $ReleaseId
  generatedAt = (Get-Date).ToString('o')
  round = $Round
  scope = $Scope
  notIncluded = $NotIncluded
  sourceCommit = $head
  worktreeCommit = $head
  worktreeDirtyFiles = $dirty
  buildInput = $BuildInputNote
  buildSources = [ordered]@{
    backendJar = $BackendJarSource
    balanceJar = $BalanceJarSource
    agentJar = $AgentJarSource
    protobufJar = $ProtobufJarSource
    otlpJar = $OtlpJarSource
    collectorConfig = $CollectorConfigSource
    collectorExe = $CollectorExeSource
    tapSource = $TapSource
    extJars = 'extracted from BOOT-INF/lib of the frozen balance jar'
    h2Jar = ('extracted from ' + $H2Entry + ' of the frozen backend jar')
  }
  toolchain = [ordered]@{ pwsh = $PSVersionTable.PSVersion.ToString(); java = $toolchainJava; python = $toolchainPython }
  backendJar = (& $artifact $backendJar)
  balanceJar = (& $artifact $balanceJar)
  agentJar = (& $artifact $agentJar)
  protobufJar = (& $artifact $protoJar)
  otlpJar = (& $artifact $otlpJar)
  collectorConfig = (& $artifact $yamlDst)
  collectorExe = (& $artifact $collectorDst)
  h2Jar = (& $artifact $h2Dst)
  schemaSource = (& $artifact $TapSource)
  extJars = $extArtifacts
  tapClasses = $tapClassArtifacts
  externalAux = @(
    [ordered]@{ name = 'redis-server'; path = $RedisPath; sha256 = $redisSha },
    [ordered]@{ name = 'java'; path = $java; sha256 = (& $hashOf $java) },
    [ordered]@{ name = 'python'; path = $python; sha256 = (& $hashOf $python) }
  )
  ports = [ordered]@{ backend = 19090; management = 19091; redis = 16379; exportTap = 14318; ingestTap = 14320; collector = 19319; prometheus = 19321; agent = 18201; fixtureModel = 19299; mockReranker = 18099 }
  ownedDb = 'NOT_IN_RELEASE：每轮 H2 库固定建在本轮 run 目录下，不进入可复用 release'
  adapterScopePrefix = $AdapterScopePrefix
  sdkScopeInventory = @($spanScopes)
  sdkScopeInventoryMethod = 'static-source-enumeration'
  sdkScopeInventorySource = [ordered]@{
    path = $inventoryRel
    sha256 = $inventorySha
    excluded = @($inventory.excluded)
  }
  sdkScopeInventoryEvidence = @($scopeEvidence)
  executionInputsBaseline = [ordered]@{
    path = $baselinePath
    baselineSha256 = $baselineFileSha
    releaseId = $ReleaseId
    roles = @($entries | ForEach-Object { [string]$_.role })
    selfSha256 = [string]$baseline['baselineSha256']
  }
}
$manifestPath = Join-Path $release 'manifest.json'
[System.IO.File]::WriteAllText($manifestPath, (ConvertTo-Json -InputObject $manifest -Depth 12), [System.Text.UTF8Encoding]::new($false))
Write-Output ('MANIFEST_PATH=' + $manifestPath)
Write-Output ('MANIFEST_SHA256=' + (Get-FileHash -Algorithm SHA256 -LiteralPath $manifestPath).Hash)

# §5.3：manifest 另存一份到证据目录入库
$evidenceDir = Join-Path $EvidenceRoot $ReleaseId
New-Item -ItemType Directory -Path $evidenceDir | Out-Null
Copy-Item -LiteralPath $manifestPath -Destination (Join-Path $evidenceDir 'manifest.json')
Write-Output ('EVIDENCE_MANIFEST=' + (Join-Path $evidenceDir 'manifest.json'))
Write-Output 'BUILD_RELEASE_OK'
