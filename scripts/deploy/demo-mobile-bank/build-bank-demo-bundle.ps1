#Requires -Version 7.0
[CmdletBinding()]
param(
  [ValidateSet('spring','jiuwen','dual')][string]$Mode = 'dual',
  [switch]$StageOnly,
  [switch]$SkipJavaBuild,
  [switch]$UiOnly,
  [string]$SpringJar,
  [string]$JiuwenJar,
  [string]$JiuwenMavenRepo,
  [string]$AccountSeedDb,
  [string]$OtelJavaAgent,
  [string]$OutputRoot
)
$ErrorActionPreference = 'Stop'
$repo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../..'))
$spring = Join-Path $repo 'demo/mobile-bank-spring-ai'
$ui = Join-Path $repo 'demo/mobile-bank-ui'
$jiuwen = Join-Path $repo 'demo/mobile-bank-jiuwen-java'
if (-not $OutputRoot) { $OutputRoot = Join-Path $repo ('tmp/run/bank-' + [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss-fff')) }
$OutputRoot = [IO.Path]::GetFullPath($OutputRoot)
$stage = Join-Path $OutputRoot 'stage'
if (Test-Path -LiteralPath $stage) { throw "Refusing to overwrite stage: $stage" }
New-Item -ItemType Directory -Path $stage | Out-Null

function Assert-FatJar([string]$Path) {
  if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "Missing bank Fat JAR: $Path" }
  $zip = [IO.Compression.ZipFile]::OpenRead($Path)
  try {
    if (-not ($zip.Entries | Where-Object FullName -Like 'BOOT-INF/lib/*.jar' | Select-Object -First 1)) {
      throw "Not a Spring Boot Fat JAR: $Path"
    }
  } finally { $zip.Dispose() }
}

$routingResources = @('prompts/l0-domain-rules.st','prompts/l1-intention-rules.st')
function Assert-RoutingResources([string]$Path) {
  $zip = [IO.Compression.ZipFile]::OpenRead([IO.Path]::GetFullPath($Path))
  try {
    foreach ($relative in $routingResources) {
      $entry = $zip.GetEntry("BOOT-INF/classes/$relative")
      if (!$entry) { throw "Missing bank routing resource $relative in $Path" }
      $reader = [IO.StreamReader]::new($entry.Open())
      try { $actual = $reader.ReadToEnd() } finally { $reader.Dispose() }
      $expected = [IO.File]::ReadAllText((Join-Path $spring "src/main/resources/$relative"))
      if (!$expected.Trim() -or $actual.Replace("`r`n","`n") -cne $expected.Replace("`r`n","`n")) {
        throw "Bank routing resource differs from source: $relative in $Path"
      }
    }
  } finally { $zip.Dispose() }
}

& python (Join-Path $repo 'scripts/split/contract.py') bank | Out-Null
if ($LASTEXITCODE) { throw 'Bank contract validation failed.' }
$Mode = $Mode.ToLowerInvariant()
$modes = if ($Mode -eq 'dual') { @('spring', 'jiuwen') } else { @($Mode) }
$springBuilt = $false
$jiuwenBuilt = $false
if (-not $UiOnly) {
  if ('spring' -in $modes -and !$SpringJar) {
    $SpringJar = Join-Path $spring 'target/mobile-ai-demo-0.0.1-SNAPSHOT.jar'
    if (-not $SkipJavaBuild) {
      Push-Location $spring
      try {
        & ./mvnw.cmd -f mobile-bank-memory-starter/pom.xml clean install '-DskipTests'
        if ($LASTEXITCODE -ne 0) { throw "Spring memory starter build failed (exit=$LASTEXITCODE)." }
        & ./mvnw.cmd clean package '-DskipTests'
        if ($LASTEXITCODE -ne 0) { throw "Spring bank clean package failed (exit=$LASTEXITCODE)." }
        $springBuilt = $true
      } finally { Pop-Location }
    }
  }
  if ('spring' -in $modes) {
    Assert-FatJar ([IO.Path]::GetFullPath($SpringJar))
    Assert-RoutingResources $SpringJar
    if (!$OtelJavaAgent) { throw 'Supply the validated Java Agent with -OtelJavaAgent.' }
  }
  if ('jiuwen' -in $modes) {
    $revision = ([xml](Get-Content -LiteralPath (Join-Path $jiuwen 'adapter/pom.xml') -Raw)).project.properties.revision
    $jarRelative = "adapter/workflow-bank/target/workflow-bank-$revision.jar"
    if (-not $JiuwenJar) {
      if ($SkipJavaBuild) { $JiuwenJar = Join-Path $jiuwen $jarRelative }
      else {
        if (-not $JiuwenMavenRepo) { throw 'Supply the repository built by owned-sdk/wp7/build.py, or provide -JiuwenJar.' }
        $JiuwenMavenRepo = (Resolve-Path -LiteralPath $JiuwenMavenRepo).Path
        $source = Join-Path $OutputRoot 'build/source/demo/mobile-bank-jiuwen-java'
        foreach ($entry in @('adapter','upstream/bank-intent-acceptance-demo')) {
          & robocopy.exe (Join-Path $jiuwen $entry) (Join-Path $source $entry) /E /XD target .git legacy-root /XF .env '*.local.*' /NFL /NDL /NJH /NJS /NP | Out-Null
          if ($LASTEXITCODE -ge 8) { throw "Jiuwen source copy failed (exit=$LASTEXITCODE)." }
        }
        $shared = Join-Path $OutputRoot 'build/source/demo/shared'
        New-Item -ItemType Directory -Force -Path $shared | Out-Null
        Copy-Item -LiteralPath (Join-Path $repo 'demo/shared/native-turn-cohort') -Destination $shared -Recurse
        $products = Join-Path $shared 'bank-products'
        New-Item -ItemType Directory -Path $products | Out-Null
        Copy-Item -LiteralPath (Join-Path $repo 'demo/shared/bank-products/src') -Destination $products -Recurse
        # The isolated reactor needs the same routing templates as the Spring bank.
        $springCopy = Join-Path $OutputRoot 'build/source/demo/mobile-bank-spring-ai/src/main/resources/prompts'
        New-Item -ItemType Directory -Path $springCopy -Force | Out-Null
        foreach ($relative in $routingResources) {
          Copy-Item -LiteralPath (Join-Path $spring "src/main/resources/$relative") -Destination $springCopy
        }
        $keyword = 'src/main/java/com/mobileagent/app/observability/HandoffKeyword.java'
        $keywordCopy = Join-Path $OutputRoot "build/source/demo/mobile-bank-spring-ai/$keyword"
        New-Item -ItemType Directory -Force -Path (Split-Path $keywordCopy) | Out-Null
        Copy-Item -LiteralPath (Join-Path $spring $keyword) -Destination $keywordCopy
        $mvnArgs = @('-B','-o','-f',(Join-Path $source 'adapter/pom.xml'),
          "-Dmaven.repo.local=$JiuwenMavenRepo",'-Daether.enhancedLocalRepository.trackingFilename=_none.repositories',
          'clean','package','-DskipTests')
        & (Get-Command mvn.cmd -ErrorAction Stop).Source @mvnArgs
        if ($LASTEXITCODE -ne 0) { throw "Jiuwen bank clean package failed (exit=$LASTEXITCODE)." }
        $JiuwenJar = Join-Path $source $jarRelative
        $jiuwenBuilt = $true
      }
    }
    Assert-FatJar ([IO.Path]::GetFullPath($JiuwenJar))
    Assert-RoutingResources $JiuwenJar
    $verifyArgs = @((Join-Path $jiuwen 'adapter/owned-sdk/wp7/verify.py'), $JiuwenJar)
    if ($JiuwenMavenRepo) { $verifyArgs += @('--sdk-receipt', (Join-Path $JiuwenMavenRepo 'wp7-sdk.json')) }
    if ($jiuwenBuilt) { $verifyArgs += @('--reactor', (Join-Path $source 'adapter')) }
    & python @verifyArgs
    if ($LASTEXITCODE -ne 0) { throw 'Workflow Bank dependency verification failed.' }
  }
  if (-not $AccountSeedDb) {
    $fixture = Join-Path $OutputRoot 'fixture.sqlite'
    $AccountSeedDb = Join-Path $OutputRoot 'demo-customer.sqlite'
    & python -X utf8 (Join-Path $repo 'scripts/wealth/db/init_db.py') --output $fixture
    if ($LASTEXITCODE) { throw 'Cannot create account fixture.' }
    # Only newly generated Demo fixtures get a sample assessment. Never edit a supplied seed.
    $previousDb = $env:WORKFLOW_BANK_ACCOUNT_DB
    try {
      $env:WORKFLOW_BANK_ACCOUNT_DB = (Resolve-Path -LiteralPath $fixture).ProviderPath
      $result = & python -B -X utf8 (Join-Path $repo 'scripts/wealth/FUND_PURCHASE/fund_purchase.py') --action calculate_risk_score --customer-id 沈砚 --age-range 30-45 --income-stability 稳定 --investment-exp 有限 --loss-tolerance 10%以下
      if ($LASTEXITCODE -or !($result | ConvertFrom-Json).success) { throw 'Cannot create the demo risk assessment.' }
    } finally {
      $env:WORKFLOW_BANK_ACCOUNT_DB = $previousDb
    }
    & python -X utf8 (Join-Path $repo 'scripts/wealth/seed_demo_product_catalog_candidate.py') --source-db $fixture --candidate-db $AccountSeedDb
    if ($LASTEXITCODE) { throw 'Cannot seed product catalog.' }
  }
  foreach ($entry in @('setup-bank-demo.sh','render-bank.py','env','nginx','portal')) {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $entry) -Destination $stage -Recurse
  }
  foreach ($folder in 'bin','systemd') { New-Item -ItemType Directory -Path "$stage/$folder" | Out-Null }
  Copy-Item -LiteralPath "$PSScriptRoot/bin/bank-ctl.sh" -Destination "$stage/bin"
  foreach ($side in $modes) {
    Copy-Item -LiteralPath "$PSScriptRoot/bin/run-$side-bank.sh" -Destination "$stage/bin"
    Copy-Item -LiteralPath "$PSScriptRoot/systemd/$side-bank.service" -Destination "$stage/systemd"
  }
  [IO.File]::WriteAllText("$stage/bank-mode", "$Mode`n")
  if ('spring' -in $modes) {
    Copy-Item -LiteralPath $SpringJar -Destination "$stage/spring-bank.jar"
    Copy-Item -LiteralPath $OtelJavaAgent -Destination "$stage/opentelemetry-javaagent.jar"
  }
  if ('jiuwen' -in $modes) { Copy-Item -LiteralPath $JiuwenJar -Destination "$stage/workflow-bank.jar" }
  Copy-Item -LiteralPath $AccountSeedDb -Destination "$stage/demo-customer.sqlite"
  $stageConfig = Join-Path $stage 'config'
  New-Item -ItemType Directory -Path $stageConfig | Out-Null
  Copy-Item -LiteralPath (Join-Path $spring 'config/bank-routing-registry.yml') -Destination $stageConfig
  # Copy tracked bank-side skill inputs only. Local databases and environments remain workspace data.
  $delivery = $null
  $manifest = Join-Path $repo 'delivery.json'
  if (Test-Path -LiteralPath $manifest) {
    $delivery = [IO.File]::ReadAllText($manifest) | ConvertFrom-Json -AsHashtable
    if ($delivery.owner -ne 'bank' -or $delivery.format -ne 1) { throw 'Expected bank delivery.' }
    $bankFiles = $delivery.files.Keys
  } else {
    $bankFiles = & git -C $repo -c core.quotePath=false ls-files -- demo/mobile-bank-spring-ai/skills scripts/wealth scripts/seed/market_insight.py scripts/market_insight.py
    if ($LASTEXITCODE -ne 0) { throw 'Cannot enumerate tracked bank runtime resources.' }
  }
  foreach ($sourceFile in $bankFiles) {
    if ($sourceFile -match '(^|/)\.\.(/|$)|[\\:]') { throw 'Invalid bank input path.' }
    if ($sourceFile -notmatch '^demo/mobile-bank-spring-ai/skills/|^scripts/wealth/|^scripts/(seed/)?market_insight\.py$') { continue }
    if ($delivery -and (Get-FileHash -LiteralPath (Join-Path $repo $sourceFile)).Hash -ne $delivery.files[$sourceFile]) {
      throw "Bank input drift: $sourceFile"
    }
    $relative = $sourceFile -replace '^demo/mobile-bank-spring-ai/', ''
    if ($relative -notmatch '^skills/|^scripts/(bank|wealth|transfer|balance|account|payment|kkc|risk|agents?)/|^scripts/(seed/)?market_insight\.py$') { continue }
    if ($relative -match '(^|/)(\.env[^/]*|.*\.local(\..*)?|[^/]+\.(db|db\.bak-.*|sqlite|sqlite3|key|pem))$') { continue }
    $destination = Join-Path $stage $relative
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $destination) | Out-Null
    Copy-Item -LiteralPath (Join-Path $repo $sourceFile) -Destination $destination
  }
  foreach ($required in 'scripts/wealth/db_helper.py', 'scripts/wealth/FUND_PURCHASE/fund_purchase.py') {
    if (!(Test-Path -LiteralPath (Join-Path $stage $required) -PathType Leaf)) {
      throw "Bank bundle lacks required purchase script: $required"
    }
  }
}

$npm = (Get-Command npm.cmd -ErrorAction Stop).Source
$names = @('VITE_BASE','VITE_API_PATH','VITE_TRACK_PATH','VITE_OBS_BASE')
$previous = @{}
foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name) }
Push-Location $ui
try {
  if (-not (Test-Path -LiteralPath 'node_modules/.bin/vite.cmd')) {
    & $npm ci --no-audit --no-fund
    if ($LASTEXITCODE -ne 0) { throw "Bank UI npm ci failed (exit=$LASTEXITCODE)." }
  }
  foreach ($side in $modes) {
    $prefix = if ($side -eq 'spring') { '/api/bank' } else { '/api/jiuwen/workflow-bank' }
    $env:VITE_BASE = "/$side/"
    $env:VITE_API_PATH = "$prefix/chat"
    $env:VITE_TRACK_PATH = "$prefix/track"
    $env:VITE_OBS_BASE = '/obs-api'
    $out = Join-Path $stage "ui-$side"
    & $npm run build -- --outDir $out
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath (Join-Path $out 'index.html'))) {
      throw "Bank UI $side build failed (exit=$LASTEXITCODE)."
    }
  }
} finally {
  foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name,$previous[$name]) }
  Pop-Location
}
Get-ChildItem -LiteralPath $stage -Recurse -File | Where-Object Extension -In '.sh','.service','.conf','.example' | ForEach-Object {
  $unix = [IO.File]::ReadAllText($_.FullName).Replace([string][char]13 + [char]10, [string][char]10)
  [IO.File]::WriteAllText($_.FullName, $unix)
}
$artifacts = [ordered]@{}
foreach ($file in (Get-ChildItem -LiteralPath $stage -Recurse -File | Sort-Object FullName)) {
  $relative = [IO.Path]::GetRelativePath($stage, $file.FullName).Replace('\','/')
  $artifacts[$relative] = [ordered]@{
    path = $relative
    sha256 = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    built = switch ($relative) {
      'spring-bank.jar' { $springBuilt }
      'workflow-bank.jar' { $jiuwenBuilt }
      default { $relative.StartsWith('ui-') }
    }
  }
}
[ordered]@{ generatedAt = [DateTime]::UtcNow.ToString('o'); mode = $Mode; uiOnly = [bool]$UiOnly; artifacts = $artifacts } |
  ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $stage 'stage-manifest.json') -Encoding utf8
$artifacts.Values | ForEach-Object { '{0}  {1}' -f $_.sha256,$_.path } |
  Set-Content -LiteralPath (Join-Path $stage 'SHA256SUMS') -Encoding ascii
Write-Output "Stage: $stage"
if (-not $StageOnly) {
  & tar.exe -czf (Join-Path $OutputRoot 'mobile-bank-demo.tar.gz') -C $stage .
  if ($LASTEXITCODE -ne 0) { throw "Bank archive failed (exit=$LASTEXITCODE)." }
}
