[CmdletBinding()]
param(
    [string]$Address,
    [ValidateRange(1, 65535)]
    [int]$Port = 8088
)

$ErrorActionPreference = 'Stop'

if (-not $Address) {
    $defaultRoute = Get-NetRoute -AddressFamily IPv4 -DestinationPrefix '0.0.0.0/0' |
        Sort-Object RouteMetric, InterfaceMetric |
        Select-Object -First 1

    if (-not $defaultRoute) {
        throw 'IPv4 기본 경로를 찾을 수 없습니다. -Address 인수로 PC의 LAN IPv4 주소를 지정해 주세요.'
    }

    $lanAddress = Get-NetIPAddress -AddressFamily IPv4 -InterfaceIndex $defaultRoute.InterfaceIndex |
        Where-Object {
            $_.AddressState -eq 'Preferred' -and
            $_.IPAddress -notlike '127.*' -and
            $_.IPAddress -notlike '169.254.*'
        } |
        Select-Object -First 1 -ExpandProperty IPAddress

    if (-not $lanAddress) {
        throw '기본 네트워크 어댑터에서 사용할 IPv4 주소를 찾을 수 없습니다. -Address 인수로 LAN IPv4 주소를 지정해 주세요.'
    }

    $Address = $lanAddress
}

$parsedAddress = $null
if (-not [System.Net.IPAddress]::TryParse($Address, [ref]$parsedAddress) -or
    $parsedAddress.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork -or
    $parsedAddress.Equals([System.Net.IPAddress]::Any) -or
    $parsedAddress.Equals([System.Net.IPAddress]::Loopback) -or
    $Address.StartsWith('169.254.')) {
    throw "다른 기기에서 접근할 수 있는 PC의 LAN IPv4 주소가 아닙니다: $Address"
}

$env:YUTMARU_PUBLIC_BASE_URL = "http://${Address}:${Port}"
$env:YUTMARU_WEB_PORT = "$Port"
Write-Host "모바일 초대 주소: $($env:YUTMARU_PUBLIC_BASE_URL)"
Write-Host '같은 Wi-Fi/LAN에 연결된 기기에서 이 주소와 경기 QR 코드를 사용하세요.'
Write-Host 'Windows 방화벽에서 연결을 차단하면 프로젝트 외부 설정으로 허용해야 합니다. 이 스크립트는 방화벽 규칙을 변경하지 않습니다.'

Push-Location $PSScriptRoot
try {
    & docker compose up --build -d
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose가 실패했습니다 (exit code: $LASTEXITCODE)."
    }
} finally {
    Pop-Location
}

Write-Host "실행 완료: $($env:YUTMARU_PUBLIC_BASE_URL)"
