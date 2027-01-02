param(
    [ValidatePattern('^[a-zA-Z0-9-]+$')]
    [string]$Label = 'world-context',
    [ValidateRange(1, 10)]
    [int]$Runs = 3,
    [switch]$Diagnostics
)

$ErrorActionPreference = 'Stop'
$previousBenchmark = $env:HVTK_WORLD_BENCHMARK
$previousSql = $env:HVTK_WORLD_BENCHMARK_SQL
Push-Location "$PSScriptRoot/.."
try {
    $output = New-Item -ItemType Directory -Path "build/world-benchmarks/$Label" -Force
    $init = Join-Path $output.FullName 'benchmark.gradle'
    $logging = if ($Diagnostics) { 'debug' } else { 'warn' }
    $socialLogging = if ($Diagnostics) { 'info' } else { 'warn' }
    @"
allprojects {
    tasks.withType(Test).configureEach {
        maxHeapSize = '128m'
        systemProperty 'org.slf4j.simpleLogger.defaultLogLevel', 'warn'
        systemProperty 'org.slf4j.simpleLogger.log.HVTK-Social', '$socialLogging'
        systemProperty 'org.slf4j.simpleLogger.log.HVTK-Bridge', '$logging'
        systemProperty 'org.slf4j.simpleLogger.log.HVTK-Session', '$logging'
    }
}
"@ | Set-Content -LiteralPath $init
    $env:HVTK_WORLD_BENCHMARK = '1'
    $env:HVTK_WORLD_BENCHMARK_SQL = if ($Diagnostics) { '1' } else { '0' }
    $report = 'build/test-results/test/TEST-io.github.hvtklab.heroai.server.service.WorldContextBenchmarkTest.xml'
    for ($trial = 1; $trial -le $Runs; ++$trial) {
        .\gradlew.bat -I $init test --tests '*WorldContextBenchmarkTest' --rerun --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Benchmark run $trial failed" }
        $result = Join-Path $output.FullName "run-$trial.xml"
        Copy-Item -LiteralPath $report -Destination $result
        $xml = [xml](Get-Content -Raw -LiteralPath $result)
        $xml.SelectSingleNode('/testsuite/system-out').InnerText -split '\r?\n' |
            Where-Object { $_ -like 'WORLD_BENCHMARK*' } |
            Write-Output
    }
} finally {
    $env:HVTK_WORLD_BENCHMARK = $previousBenchmark
    $env:HVTK_WORLD_BENCHMARK_SQL = $previousSql
    Pop-Location
}
