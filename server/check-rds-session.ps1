param(
    [Parameter()]
    [ValidateNotNullOrEmpty()]
    [string]$ServerSslCert
)

$ErrorActionPreference = 'Stop'

$repositoryRoot = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $repositoryRoot '.env'
$requiredNames = @('YUTMARU_DB_URL', 'YUTMARU_DB_USERNAME', 'YUTMARU_DB_PASSWORD')
$connectorJar = Join-Path $env:USERPROFILE '.m2\repository\org\mariadb\jdbc\mariadb-java-client\4.0.0\mariadb-java-client-4.0.0.jar'
$javaCommand = Get-Command java -ErrorAction SilentlyContinue

if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
    throw "Required repository-root .env file was not found. Copy .env.example to .env and set: $($requiredNames -join ', ')"
}
if (-not (Test-Path -LiteralPath $connectorJar -PathType Leaf)) {
    throw 'MariaDB Connector/J 4.0.0 was not found in the local Maven cache.'
}
if ($null -eq $javaCommand) {
    throw 'Java 17 was not found on PATH.'
}

$versionProcess = New-Object System.Diagnostics.Process
$versionProcess.StartInfo = New-Object System.Diagnostics.ProcessStartInfo
$versionProcess.StartInfo.FileName = $javaCommand.Source
$versionProcess.StartInfo.Arguments = '-version'
$versionProcess.StartInfo.UseShellExecute = $false
$versionProcess.StartInfo.RedirectStandardOutput = $true
$versionProcess.StartInfo.RedirectStandardError = $true
[void]$versionProcess.Start()
$versionStdoutTask = $versionProcess.StandardOutput.ReadToEndAsync()
$versionStderrTask = $versionProcess.StandardError.ReadToEndAsync()
$versionProcess.WaitForExit()
$versionOutput = $versionStdoutTask.GetAwaiter().GetResult()
$versionError = $versionStderrTask.GetAwaiter().GetResult()
$javaVersion = (@($versionOutput, $versionError) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object { $_ -split "`r?`n" } | Select-Object -First 1)
if ($versionProcess.ExitCode -ne 0) {
    throw 'Unable to determine the Java version.'
}
if ($javaVersion -notmatch '^(?:openjdk|java)(?: version)?\s+"?17(?:[.+_\-]|\s|"|$)') {
    throw 'Java 17 is required for this diagnostic.'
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

$javaSource = @'
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

class RdsSessionDiagnostic {
    private static String classifyConnectionFailure(Throwable exception) {
        StringBuilder details = new StringBuilder();
        java.util.Set<Throwable> scheduled = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<Throwable, Boolean>());
        java.util.ArrayDeque<Throwable> pending = new java.util.ArrayDeque<>();
        pending.add(exception);
        scheduled.add(exception);
        boolean connectionSqlState = false;
        for (int count = 0; !pending.isEmpty() && count < 8; count++) {
            Throwable current = pending.removeFirst();
            details.append(' ').append(current.getClass().getName());
            String message = current.getMessage();
            if (message != null) {
                details.append(' ').append(message);
            }
            if (current instanceof SQLException sqlException) {
                String state = sqlException.getSQLState();
                if (state != null) {
                    details.append(" SQLState=").append(state);
                    connectionSqlState |= state.startsWith("08");
                }
                SQLException next = sqlException.getNextException();
                if (next != null && scheduled.size() < 8 && scheduled.add(next)) {
                    pending.addLast(next);
                }
            }
            Throwable cause = current.getCause();
            if (cause != null && scheduled.size() < 8 && scheduled.add(cause)) {
                pending.addLast(cause);
            }
        }

        String text = details.toString().toLowerCase(java.util.Locale.ROOT);
        if (text.matches("(?s).*(unknownhostexception|unknown host|name or service not known|nodename nor servname|temporary failure in name resolution|name resolution failed|getaddrinfo failed).*")) {
            return "DNS/host resolution";
        }
        if (text.matches("(?s).*(sockettimeoutexception|connect timed out|connection timed out|read timed out|operation timed out|connection timeout).*")) {
            return "connection timeout";
        }
        if (text.matches("(?s).*(connectexception|connection refused|actively refused|econnrefused).*")) {
            return "connection refused";
        }
        if (text.matches("(?s).*(hostname.*(mismatch|does not match|not match)|host name.*(mismatch|does not match|not match)|no name matching|no subject alternative (dns|ip) name matching|subject alternative name.*(mismatch|does not match|not match)|subject alternative names.*(mismatch|does not match|not match)|certificate.*(does not|doesn't|did not) match.*(host|name)|peer.*(host|name).*mismatch).*")) {
            return "TLS hostname mismatch";
        }
        if (text.matches("(?s).*java\\.security\\.cert\\.certificate(expired|notyetvalid)exception.*")
                || text.matches("(?s).*(certificate.*(expired|expiry|expiration|notafter|not after|validity)|(?:expired|expiry|expiration|notafter|not after).*certificate|validity check failed|certificate validity).*")) {
            return "TLS certificate validity";
        }
        if (text.matches("(?s).*(algorithm constraints|constraints check failed|disabled algorithm|jdk.certpath.disabledalgorithms|jdk.tls.disabledalgorithms).*")) {
            return "TLS algorithm constraints";
        }
        if (text.matches("(?s).*(nosuchalgorithmexception|unsupported algorithm|no such algorithm|algorithm .*not available|cannot find.*algorithm).*")) {
            return "TLS unsupported algorithm";
        }
        if (text.matches("(?s).*(empty ca bundle|no certificate data|empty certificate (file|input)|no certificates found|certificate collection is empty).*")) {
            return "TLS CA bundle empty";
        }
        if (text.matches("(?s).*(pem|certificate.?pars|pars(e|ing).*certificate|invalid certificate|malformed certificate|certificate input|failed to parse|could not parse certificate|not an x\\.509 certificate|no certificates were found).*")) {
            return "TLS CA bundle malformed";
        }
        if (text.matches("(?s).*(pkix|unable to find valid certification path|valid certification path|certpath|trust anchor|certificate chain.*not trusted|not trusted.*certificate chain).*")) {
            return "TLS certificate chain not trusted";
        }
        if (text.matches("(?s).*java\\.security\\.cert\\.certificateexception.*")) {
            return "TLS certificate validation";
        }
        if (text.matches("(?s).*javax\\.net\\.ssl\\.sslhandshakeexception.*")) {
            return "TLS handshake";
        }
        if (text.matches("(?s).*(sslexception|sslhandshakeexception|ssl.*handshake|tls handshake|handshake failure|handshake failed|certificate (verify|validation|verification|path)|cert(ificate)? verification failed|pkix|trust anchor|certpath).*")) {
            return "TLS/certificate/handshake";
        }
        if (text.matches("(?s).*(access denied|authentication failed|authenticationfailure|invalid authorization|sqlstate.?28000|error.?1044|error.?1045|error.?1698).*")) {
            return "authentication/access denied";
        }
        if (text.matches("(?s).*(nosuitabledriver|driver not found|classnotfoundexception|no suitable driver|invalid jdbc|malformed.*url|unsupported.*protocol|unknown protocol).*")) {
            return "driver/configuration";
        }
        if (text.matches("(?s).*(communications link failure|server has gone away|connection reset|socketexception|protocol|packet|sqlstate.?08s01|unexpected end of stream|connection closed).*")) {
            return "server/protocol";
        }
        if (connectionSqlState) {
            return "connection failure (SQLState class 08)";
        }
        return "unknown";
    }

    public static void main(String[] args) {
        int exitCode = 0;
        try {
            DriverManager.setLoginTimeout(15);
            Properties props = new Properties();
            props.setProperty("user", System.getenv("YUTMARU_DB_USERNAME"));
            props.setProperty("password", System.getenv("YUTMARU_DB_PASSWORD"));
            props.setProperty("sslMode", "disable");
            System.out.println("TLS_MODE=disable");
            if (Boolean.parseBoolean(System.getenv("YUTMARU_DB_SERVER_SSL_CERT_SUPPLIED"))) {
                System.out.println("SERVER_SSL_CERT=ignored (TLS is disabled)");
            }
            try (Connection connection = DriverManager.getConnection(
                    System.getenv("YUTMARU_DB_URL"), props);
                 Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery(
                    "SELECT VERSION(), @@session.time_zone, @@global.time_zone, @@system_time_zone, "
                    + "TIMEDIFF(NOW(6), UTC_TIMESTAMP(6)), DATABASE() IS NOT NULL, "
                    + "(SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema = DATABASE()), "
                    + "@@session.sql_mode, @@global.sql_mode, "
                    + "@@session.check_constraint_checks, JSON_VALID('{\"probe\":true}'), "
                    + "(SELECT support FROM information_schema.engines WHERE engine = 'InnoDB')")) {
                if (result.next()) {
                    System.out.println("VERSION=" + result.getString(1));
                    System.out.println("SESSION_TIME_ZONE=" + result.getString(2));
                    System.out.println("GLOBAL_TIME_ZONE=" + result.getString(3));
                    System.out.println("SYSTEM_TIME_ZONE=" + result.getString(4));
                    System.out.println("SESSION_UTC_OFFSET=" + result.getString(5));
                    System.out.println("HAS_SELECTED_SCHEMA=" + result.getBoolean(6));
                    System.out.println("VISIBLE_TABLE_OBJECT_COUNT=" + result.getLong(7));
                    System.out.println("SESSION_SQL_MODE=" + result.getString(8));
                    System.out.println("GLOBAL_SQL_MODE=" + result.getString(9));
                    System.out.println("SESSION_CHECK_CONSTRAINT_CHECKS=" + result.getString(10));
                    System.out.println("JSON_VALID_PROBE=" + result.getBoolean(11));
                    System.out.println("INNODB_SUPPORT=" + result.getString(12));
                }
            }
        } catch (SQLException exception) {
            System.err.println("Database diagnostic category=" + classifyConnectionFailure(exception));
            java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<Throwable, Boolean>());
            Throwable cause = exception;
            for (int depth = 1; cause != null && depth <= 8 && seen.add(cause); depth++) {
                String type = cause.getClass().getName();
                if (cause instanceof SQLException sqlException) {
                    String state = sqlException.getSQLState();
                    System.err.println("Database diagnostic cause[" + depth + "]: type=" + type
                            + " SQLState=" + (state == null ? "" : state)
                            + " vendorCode=" + sqlException.getErrorCode());
                } else {
                    System.err.println("Database diagnostic cause[" + depth + "]: type=" + type);
                }
                cause = cause.getCause();
            }
            exitCode = 2;
        } catch (Throwable exception) {
            System.err.println("Database diagnostic failed: category="
                    + classifyConnectionFailure(exception)
                    + " type=" + exception.getClass().getName());
            exitCode = 3;
        }
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }
}
'@

$tempSource = Join-Path ([System.IO.Path]::GetTempPath()) ("yutmaru-rds-session-{0}.java" -f [guid]::NewGuid().ToString('N'))

function ConvertTo-WindowsQuotedArgument {
    param([Parameter(Mandatory = $true)][string]$Value)

    $builder = New-Object System.Text.StringBuilder
    [void]$builder.Append('"')
    $backslashCount = 0
    foreach ($character in $Value.ToCharArray()) {
        if ($character -eq '\') {
            $backslashCount++
            continue
        }

        if ($character -eq '"') {
            [void]$builder.Append(('\' * (2 * $backslashCount + 1)))
            [void]$builder.Append('"')
        }
        else {
            if ($backslashCount -gt 0) {
                [void]$builder.Append(('\' * $backslashCount))
            }
            [void]$builder.Append($character)
        }
        $backslashCount = 0
    }

    if ($backslashCount -gt 0) {
        [void]$builder.Append(('\' * (2 * $backslashCount)))
    }
    [void]$builder.Append('"')
    return $builder.ToString()
}

$exitCode = 1
try {
    [System.IO.File]::WriteAllText($tempSource, $javaSource, [System.Text.UTF8Encoding]::new($false))
    $argumentLine = '--class-path {0} {1}' -f `
        (ConvertTo-WindowsQuotedArgument -Value $connectorJar), `
        (ConvertTo-WindowsQuotedArgument -Value $tempSource)
    $startInfo = New-Object System.Diagnostics.ProcessStartInfo
    $startInfo.FileName = $javaCommand.Source
    $startInfo.Arguments = $argumentLine
    $startInfo.WorkingDirectory = $PSScriptRoot
    $startInfo.UseShellExecute = $false
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    foreach ($name in $requiredNames) {
        $startInfo.EnvironmentVariables[$name] = [string]$values[$name]
    }
    $startInfo.EnvironmentVariables['YUTMARU_DB_SERVER_SSL_CERT_SUPPLIED'] =
        [string]$PSBoundParameters.ContainsKey('ServerSslCert')

    $process = New-Object System.Diagnostics.Process
    $process.StartInfo = $startInfo
    [void]$process.Start()
    $stdoutTask = $process.StandardOutput.ReadToEndAsync()
    $stderrTask = $process.StandardError.ReadToEndAsync()
    $process.WaitForExit()
    $stdout = $stdoutTask.GetAwaiter().GetResult()
    $stderr = $stderrTask.GetAwaiter().GetResult()
    if (-not [string]::IsNullOrEmpty($stdout)) {
        [Console]::Out.Write($stdout)
    }
    if (-not [string]::IsNullOrEmpty($stderr)) {
        [Console]::Error.Write($stderr)
    }
    $exitCode = $process.ExitCode
}
finally {
    if (Test-Path -LiteralPath $tempSource -PathType Leaf) {
        Remove-Item -LiteralPath $tempSource -Force
    }
}

exit $exitCode
