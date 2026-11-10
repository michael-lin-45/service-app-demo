# P06 候选 release 组装 + 执行输入基准冻结（正式入口，可重跑）
#
# 行为：真实复制制品（Copy-Item，逐件复核 SHA 与 fsutil hardlink list 为 1），
# 从冻结 jar 的 BOOT-INF/lib 抽取 ext/h2，用固定提交原始 blob 编译 tapclasses，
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
  [string]$SourceCommit = '',
  [string]$RoundTag = 'p06d',
  [string]$Round = 'p06d-1106',
  [string]$Scope = 'P06离线输入候选：不证明D1-D5或EVT-10原生准入，SDK scope清单和执行计划另由原owner提供',
  [string]$NotIncluded = 'observability UI、bank UI、Swarm、debit/credit/wealth-advisor/general-assistant、workflow-bank 载体；redis 作为外部辅助进程只登记路径与 SHA，未复制',
  [string]$BuildInputNote = '调用方提供既有制品；路径和实际SHA见buildSources，不据此认定构建源码或原生验收。tap由固定提交blob编译。',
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
  [string]$RedisPath = 'D:/Tools/Redis/bin/redis-server.exe'
)
$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($Repo)) { $Repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }
if ([string]::IsNullOrWhiteSpace($ReleaseRoot)) { $ReleaseRoot = Join-Path $Repo 'tmp/test/releases' }
if ([string]::IsNullOrWhiteSpace($RunRoot)) { $RunRoot = Join-Path $Repo 'tmp/test/p06-offline' }
if ([string]::IsNullOrWhiteSpace($EvidenceRoot)) { $EvidenceRoot = Join-Path $Repo 'docs/tests/observability/evidence' }
if ([string]::IsNullOrWhiteSpace($ReleaseId)) {
  $ReleaseId = 'jiuwen-' + $RoundTag + '-' + (Get-Date -Format 'MMdd') + '-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
}
. (Join-Path $PSScriptRoot 'p06_evidence_bind.ps1')

if (-not [System.IO.Path]::IsPathRooted($CollectorConfigSource)) { $CollectorConfigSource = Join-Path $Repo $CollectorConfigSource }
if (-not [System.IO.Path]::IsPathRooted($CollectorExeSource)) { $CollectorExeSource = Join-Path $Repo $CollectorExeSource }
$tapRef = if ([System.IO.Path]::IsPathRooted($TapSource)) { [System.IO.Path]::GetRelativePath($Repo, $TapSource).Replace('\', '/') } else { $TapSource }

$release = Join-Path $ReleaseRoot $ReleaseId
$scratch = Join-Path $RunRoot ('work-' + $ReleaseId)
$head = (& git -C $Repo rev-parse HEAD | Out-String).Trim()
if ($LASTEXITCODE -ne 0) { throw 'cannot resolve repository HEAD' }
if (-not $SourceCommit) { $SourceCommit = $head }
$tapPin = Get-P06PinnedGitSource -Repo $Repo -Entry @{ sourceCommit = $SourceCommit; sourceRef = $tapRef }
# Older source commits keep their vendor blob. New commits lock the adapter fixture in the same commit.
$adapterRerankerRel = 'demo/mobile-bank-jiuwen-java/adapter/testing/mock_reranker.py'
$rerankerTreeEntry = & git -C $Repo ls-tree $SourceCommit -- $adapterRerankerRel
if ($LASTEXITCODE -ne 0) { throw 'Cannot resolve mock reranker in the declared commit' }
$rerankerRel = if ($rerankerTreeEntry) {
  if ($rerankerTreeEntry -notmatch '^100(644|755) blob ') { throw 'Mock reranker must be a regular Git blob' }
  $adapterRerankerRel
} else {
  'demo/mobile-bank-jiuwen-java/upstream/bank-intent-acceptance-demo/mock_reranker.py'
}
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
$frozenTapSource = Join-Path $release ([System.IO.Path]::GetFileName($tapRef))
[System.IO.File]::WriteAllBytes($frozenTapSource, $tapPin.bytes)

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

# 2) tapclasses：用固定提交blob重编译（纯本地 javac，不启服务）
$java = (Get-Command java).Source
$javac = Join-Path (Split-Path -Parent $java) 'javac.exe'
& $javac -encoding UTF-8 -cp ($protoJar + ';' + $otlpJar) -d $tapClassesDir $frozenTapSource
if ($LASTEXITCODE -ne 0) { throw 'javac failed for OtlpTraceTap' }
Write-Output 'JAVAC_EXIT=0'
$tapClasses = @(Get-ChildItem -LiteralPath $tapClassesDir -File | Sort-Object Name)
foreach ($class in $tapClasses) { Write-Output ("TAPCLASS {0} sha={1}" -f $class.Name, (Get-FileHash -Algorithm SHA256 -LiteralPath $class.FullName).Hash) }

# 3) 执行输入基准（freeze-only，一次性；work 目录真实解包冻结 jar 取目录 digest）
$toolchainJava = (((& $java -version 2>&1 | Out-String).Trim() -split "`r?`n")[0])
$python = (Get-Command python).Source
$toolchainPython = (((& python --version 2>&1 | Out-String).Trim() -split "`r?`n")[0])
$fixtureRel = 'demo/mobile-bank-jiuwen-java/adapter/testing/deterministic_model.py'
$releaseRef = 'release=' + $ReleaseId

$entries = New-Object System.Collections.Generic.List[object]
$entries.Add([ordered]@{
    role = 'fixture-model'; kind = 'git-blob-snapshot'; pathMode = 'git-blob-derived'
    path = $fixtureRel; sourceRef = $fixtureRel; sourceCommit = $SourceCommit; sourceState = 'commit-blob'
    loading = ('python <run>/fixtures/deterministic_model.py --port 19299 (bytes from ' + $SourceCommit + ':' + $fixtureRel + ')')
  }) | Out-Null
$entries.Add([ordered]@{
    role = 'mock-reranker-snapshot'; kind = 'git-blob-snapshot'; pathMode = 'git-blob-derived'
    path = $rerankerRel; sourceRef = $rerankerRel; sourceCommit = $SourceCommit; sourceState = 'commit-blob'
    loading = ('python <run>/mock_reranker.snapshot.py 18099 (bytes from ' + $SourceCommit + ':' + $rerankerRel + ')')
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
$baseline = Write-P06ExecutionSourceBaseline -BaselinePath $baselinePath -Repo $Repo -Entries @($entries.ToArray()) -ReleaseId $ReleaseId -SourceCommit $SourceCommit -WorkDirectory (Join-Path $scratch 'baseline-work')
$baselineFileSha = (Get-FileHash -Algorithm SHA256 -LiteralPath $baselinePath).Hash
Write-Output ('BASELINE_PATH=' + $baselinePath)
Write-Output ('BASELINE_FILE_SHA256=' + $baselineFileSha)
Write-Output ('BASELINE_SELF_SHA256=' + ([string]$baseline['baselineSha256']))

# 4) manifest（含 executionInputsBaseline 锚）
$hashOf = { param($p) (Get-FileHash -Algorithm SHA256 -LiteralPath $p).Hash }
$artifact = { param($p) [ordered]@{ path = $p; sha256 = (& $hashOf $p) } }
$redisSha = if (Test-Path -LiteralPath $RedisPath) { (& $hashOf $RedisPath) } else { '' }
$manifest = [ordered]@{
  releaseId = $ReleaseId
  generatedAt = (Get-Date).ToString('o')
  round = $Round
  scope = $Scope
  notIncluded = $NotIncluded
  sourceCommit = $SourceCommit
  offlineToolContract = 'p06-offline-source-pin/v2'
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
  schemaSource = (& $artifact $frozenTapSource)
  schemaSourceGit = [ordered]@{ sourceCommit = $SourceCommit; sourceRef = $tapRef; sha256 = $tapPin.sha256; blobId = $tapPin.blobId }
  extJars = @(foreach ($p in $extPaths) { (& $artifact $p) })
  tapClasses = @(foreach ($c in $tapClasses) { (& $artifact $c.FullName) })
  externalAux = @(
    [ordered]@{ name = 'redis-server'; path = $RedisPath; sha256 = $redisSha },
    [ordered]@{ name = 'java'; path = $java; sha256 = (& $hashOf $java) },
    [ordered]@{ name = 'python'; path = $python; sha256 = (& $hashOf $python) }
  )
  ports = [ordered]@{ backend = 19090; management = 19091; redis = 16379; exportTap = 14318; ingestTap = 14320; collector = 19319; prometheus = 19321; agent = 18201; fixtureModel = 19299; mockReranker = 18099 }
  ownedDb = 'NOT_IN_RELEASE：每轮 H2 库固定建在本轮 run 目录下，不进入可复用 release'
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
