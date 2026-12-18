# Builds the harness, the static call graph, and the report.
#   .\tracer\run.ps1                    static call trees for tracer\testcases\*
#   .\tracer\run.ps1 -Runtime           also run linked JUnit tests under the runtime tracer
#   .\tracer\run.ps1 -Runtime -Rerun    re-trace tests that already have a runtime trace
#   .\tracer\run.ps1 -SkipBuild ...     reuse the last compile and call graph
param(
    [switch]$Runtime,
    [switch]$Rerun,
    [switch]$SkipBuild,
    [string[]]$Junit = @(),
    [string[]]$Inputs = @()
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$tools = Join-Path $PSScriptRoot ".tools"
$build = Join-Path $PSScriptRoot "build"
New-Item -ItemType Directory -Force $tools, $build | Out-Null
Push-Location $root
try {
    if (-not $SkipBuild) {
        $mvn = Get-Command mvn -ErrorAction SilentlyContinue
        $mvn = if ($mvn) { $mvn.Source } else { Join-Path $tools "apache-maven-3.9.9\bin\mvn.cmd" }
        if (-not (Test-Path $mvn)) { throw "Maven not found: install it or unpack apache-maven-3.9.9 into tracer\.tools" }
        # Trust the Windows certificate store so Maven works behind TLS-inspecting proxies.
        $env:MAVEN_OPTS = "-Djavax.net.ssl.trustStoreType=Windows-ROOT"
        & $mvn -q -B test-compile dependency:build-classpath "-Dmdep.outputFile=tracer/.tools/cp.txt" "-Dmdep.includeScope=test"
        if ($LASTEXITCODE) { throw "maven build failed" }
        $console = Join-Path $tools "junit-platform-console-standalone-1.11.0.jar"
        if (-not (Test-Path $console)) {
            & $mvn -q -B dependency:copy "-Dartifact=org.junit.platform:junit-platform-console-standalone:1.11.0" "-DoutputDirectory=tracer/.tools"
        }
        $deps = (Get-Content (Join-Path $tools "cp.txt") -Raw).Trim()
        $cp = @("$root\target\test-classes", "$root\target\classes", $deps, $console) -join ';'
        [IO.File]::WriteAllText((Join-Path $build "runtime-cp.txt"), $cp)

        java (Join-Path $PSScriptRoot "StaticCallGraph.java") . tracer\.tools\cp.txt tracer\build\callgraph.json src/main/java src/test/java
        if ($LASTEXITCODE) { throw "static call graph failed" }
    }
    $pyArgs = @((Join-Path $PSScriptRoot "trace.py")) + $Inputs
    if ($Runtime) { $pyArgs += "--runtime" }
    if ($Rerun) { $pyArgs += "--rerun" }
    foreach ($j in $Junit) { $pyArgs += @("--junit", $j) }
    python @pyArgs
    if ($LASTEXITCODE) { throw "report failed" }
    Write-Host "Open $build\report.html"
} finally {
    Pop-Location
}
