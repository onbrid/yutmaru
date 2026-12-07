param(
    [switch]$ConfirmSharedProduction
)

$ErrorActionPreference = 'Stop'

if (-not $ConfirmSharedProduction) {
    throw 'Refusing to continue without -ConfirmSharedProduction. This applies V1 to a schema shared by test and production, without a backup.'
}

$repositoryRoot = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $repositoryRoot '.env'
$databaseNames = @('YUTMARU_DB_URL', 'YUTMARU_DB_USERNAME', 'YUTMARU_DB_PASSWORD')

if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
    throw "Required repository-root .env file was not found. Set: $($databaseNames -join ', ')"
}

$values = @{}
$lineNumber = 0
foreach ($line in [System.IO.File]::ReadAllLines($envFile, [System.Text.Encoding]::UTF8)) {
    $lineNumber++
    $candidate = $line.Trim()
    if ([string]::IsNullOrWhiteSpace($candidate) -or $candidate.StartsWith('#')) {
        continue
    }

    $separator = $line.IndexOf('=')
    if ($separator -lt 0) {
        throw "Invalid .env entry at line ${lineNumber}: expected KEY=VALUE."
    }

    $name = $line.Substring(0, $separator).Trim()
    if ($databaseNames -contains $name) {
        $values[$name] = $line.Substring($separator + 1)
    }
}

$invalidNames = @(
    foreach ($name in $databaseNames) {
        if (-not $values.ContainsKey($name) -or
            [string]::IsNullOrWhiteSpace([string]$values[$name]) -or
            [regex]::IsMatch([string]$values[$name], '<[^>]+>')) {
            $name
        }
    }
)
if ($invalidNames.Count -gt 0) {
    throw "Missing, blank, or placeholder value for required .env variable(s): $($invalidNames -join ', ')"
}

$mavenCommand = Get-Command mvn.cmd -ErrorAction SilentlyContinue
if (-not $mavenCommand) {
    $mavenCommand = Get-Command mvn -ErrorAction Stop
}

$originalValues = @{}
foreach ($name in $databaseNames) {
    $originalValues[$name] = [System.Environment]::GetEnvironmentVariable($name, 'Process')
}

$locationPushed = $false
try {
    foreach ($name in $databaseNames) {
        [System.Environment]::SetEnvironmentVariable($name, [string]$values[$name], 'Process')
    }
    [System.Environment]::SetEnvironmentVariable('YUTMARU_DB_ENV', 'SHARED_PRODUCTION', 'Process')
    [System.Environment]::SetEnvironmentVariable('YUTMARU_SHARED_PRODUCTION_RUNNER', 'migrate-shared-rds.ps1', 'Process')
    Push-Location $PSScriptRoot
    $locationPushed = $true
    & $mavenCommand.Source '-Dtest=RdsFlywayMigrationTest' '-Drds.integration=true' test
    if ($null -eq $LASTEXITCODE) {
        throw 'Maven did not provide an exit code.'
    }
    exit $LASTEXITCODE
}
finally {
    foreach ($name in $databaseNames) {
        [System.Environment]::SetEnvironmentVariable($name, $originalValues[$name], 'Process')
    }
    [System.Environment]::SetEnvironmentVariable('YUTMARU_DB_ENV', $null, 'Process')
    [System.Environment]::SetEnvironmentVariable('YUTMARU_SHARED_PRODUCTION_RUNNER', $null, 'Process')
    if ($locationPushed) {
        Pop-Location
    }
}