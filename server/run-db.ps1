$ErrorActionPreference = 'Stop'

$repositoryRoot = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $repositoryRoot '.env'
$requiredNames = @('YUTMARU_DB_URL', 'YUTMARU_DB_USERNAME', 'YUTMARU_DB_PASSWORD')

if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
    throw "Required repository-root .env file was not found. Copy .env.example to .env and set: $($requiredNames -join ', ')"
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
    if ($requiredNames -contains $name) {
        $values[$name] = $line.Substring($separator + 1)
    }
}

$invalidNames = @(
    foreach ($name in $requiredNames) {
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

$originalValues = @{}
foreach ($name in $requiredNames) {
    $originalValues[$name] = [System.Environment]::GetEnvironmentVariable($name, 'Process')
}

$exitCode = 1
$locationPushed = $false
try {
    foreach ($name in $requiredNames) {
        [System.Environment]::SetEnvironmentVariable($name, [string]$values[$name], 'Process')
    }
    Push-Location $PSScriptRoot
    $locationPushed = $true
    & mvn spring-boot:run '-Dspring-boot.run.profiles=db'
    $exitCode = $LASTEXITCODE
}
finally {
    foreach ($name in $requiredNames) {
        [System.Environment]::SetEnvironmentVariable($name, $originalValues[$name], 'Process')
    }
    if ($locationPushed) {
        Pop-Location
    }
}

exit $exitCode
