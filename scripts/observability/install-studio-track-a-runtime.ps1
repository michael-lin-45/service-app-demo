[CmdletBinding()]
param(
    [switch]$PrepareOnly,
    [ValidateSet('Uv', 'Pip')][string]$Installer = 'Uv'
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$seed = Join-Path $repo 'tmp/test/jiuwen-b1-remediation-20261003/studio-sandbox/source/backend'
$targetName = if ($Installer -eq 'Pip') { 'studio-pip-20261005' } else { 'studio-manual-20261005' }
$target = Join-Path $repo ('tmp/test/' + $targetName + '/backend')
$expectedProject = '3553B8F04C56C0839D4B2615EE9A83E35284150747EBBB2370EBB44AC18EAD35'
$expectedLock = '31201D69779C7FC137214E61816672FF4BAF3967DD933F3FA31A5B779DAC0DDF'
$seedPython = Join-Path $seed '.venv/Scripts/python.exe'

function Assert-Hash([string]$Path, [string]$Expected) {
    if (-not (Test-Path -LiteralPath $Path)) { throw ('Missing baseline file: ' + $Path) }
    if ((Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -ne $Expected) {
        throw ('Baseline changed; stop and ask Codex to recheck: ' + $Path)
    }
}
Assert-Hash (Join-Path $seed 'pyproject.toml') $expectedProject
Assert-Hash (Join-Path $seed 'uv.lock') $expectedLock
if (-not (Test-Path -LiteralPath $seedPython)) { throw 'Verified Python3.12 seed is missing' }

if (-not (Test-Path -LiteralPath $target)) {
    New-Item -ItemType Directory -Path $target -Force | Out-Null
    Copy-Item -LiteralPath (Join-Path $seed 'pyproject.toml') -Destination $target
    Copy-Item -LiteralPath (Join-Path $seed 'uv.lock') -Destination $target
}
Assert-Hash (Join-Path $target 'pyproject.toml') $expectedProject
Assert-Hash (Join-Path $target 'uv.lock') $expectedLock
if ($PrepareOnly) {
    Write-Host ('Prepared isolated runtime metadata: ' + $target)
    exit 0
}

Push-Location $target
try {
    # Never activate/sync the old venv or the shared upstream checkout.
    $runtime = Join-Path $target '.venv/Scripts/python.exe'
    if (-not (Test-Path -LiteralPath $runtime)) {
        if ($Installer -eq 'Pip') {
            & $seedPython -m venv (Join-Path $target '.venv')
        } else {
            & $seedPython -m venv --without-pip (Join-Path $target '.venv')
        }
        if ($LASTEXITCODE -ne 0) { throw 'Fresh stdlib venv creation failed' }
    }
    if ($Installer -eq 'Pip') {
        # uv exports only; pip handles Windows entry-point installation.
        # Keep hashes, all pinned dependencies and the dev group; omit only Studio itself.
        $requirements = Join-Path $target 'locked-requirements.txt'
        & uv export --project $target --frozen --no-emit-project --emit-index-url --format requirements.txt --output-file $requirements --quiet *> (Join-Path $target 'export.log')
        if ($LASTEXITCODE -ne 0) { throw 'Frozen requirements export failed; see export.log' }
        & $runtime -m pip --version *> (Join-Path $target 'pip-version.log')
        if ($LASTEXITCODE -ne 0) { throw 'Isolated pip is missing; preserve this directory for diagnosis' }
        $installLog = Join-Path $target ('pip-install-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff') + '.log')
        Write-Host ('Installing locked dependencies; progress log: ' + $installLog)
        & $runtime -m pip --isolated install --require-hashes --disable-pip-version-check -r $requirements *> $installLog
        $installExit = $LASTEXITCODE
        Write-Host ('pip install exit: ' + $installExit)
        if ($installExit -ne 0) { throw ('Install failed; send Codex the last error from ' + $installLog) }
        & $runtime -m pip --isolated check
    } else {
        # Avoid inherited uv target selectors accidentally redirecting installation.
        $savedProjectEnvironment = $env:UV_PROJECT_ENVIRONMENT
        $savedVirtualEnv = $env:VIRTUAL_ENV
        $env:UV_PROJECT_ENVIRONMENT = Join-Path $target '.venv'
        $env:VIRTUAL_ENV = $null
        try {
            & uv sync --project $target --frozen --no-install-project --link-mode copy --python $runtime *> (Join-Path $target 'install.log')
            $installExit = $LASTEXITCODE
            Write-Host ('uv sync exit: ' + $installExit)
            if ($installExit -ne 0) { throw ('Install failed; send Codex the last error from ' + (Join-Path $target 'install.log')) }
        } finally {
            $env:UV_PROJECT_ENVIRONMENT = $savedProjectEnvironment
            $env:VIRTUAL_ENV = $savedVirtualEnv
        }
        & uv pip check --python $runtime
    }
    if ($LASTEXITCODE -ne 0) { throw 'Installed dependency compatibility check failed' }
    & $runtime -c "import sys,importlib.metadata as m; print(sys.version); print('openjiuwen='+m.version('openjiuwen')); print('pytest='+m.version('pytest')); print('coverage='+m.version('coverage')); assert m.version('openjiuwen')=='0.1.10'"
    if ($LASTEXITCODE -ne 0) { throw 'Baseline SDK/test runtime check failed' }
    Assert-Hash (Join-Path $target 'uv.lock') $expectedLock
    Write-Host ('READY_FOR_CODEX: ' + $runtime)
} finally {
    Pop-Location
}
