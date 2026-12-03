param(
    [Parameter(Mandatory=$true)][string]$Maven,
    [Parameter(Mandatory=$true)][string]$Jdk
)
$ErrorActionPreference = 'Stop'
$env:JAVA_HOME = $Jdk
$env:MAVEN_OPTS = '-Xmx256m -XX:ActiveProcessorCount=4'
$testJvm = '-DargLine=-Xmx384m -XX:MaxDirectMemorySize=128m -XX:ActiveProcessorCount=4'
for ($iteration=0; $iteration -lt 3; $iteration++) {
    python scripts/run_guarded.py --timeout 240 --label "database-throughput-$iteration" -- $Maven $testJvm '-Dseckill.databaseBenchmark=true' '-Dtest=SeckillDatabaseBenchmarkTest' "-Ddbbench.repeat=$iteration" test
    if ($LASTEXITCODE -ne 0) { throw 'Database benchmark failed or resource guard stopped the process' }
}
