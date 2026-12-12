$ErrorActionPreference = 'Stop'
Set-Location "$PSScriptRoot/.."
$version = $env:VERSION ?? '0.0.0-ci'
if (!(Test-Path gradle/verification-metadata.xml)) { throw 'Missing checksums' }
./gradlew.bat clean --no-daemon '-PusePublishedContract=true'
if ($LASTEXITCODE) { throw 'Clean failed' }
./scripts/runtime.ps1
./gradlew.bat test distZip --no-daemon --dependency-verification strict `
    '-PusePublishedContract=true' "-Pversion=$version" '-PwindowsRuntime=build/runtime'
if ($LASTEXITCODE) { throw 'Build failed' }
$base = "hero-ai-server-$version"
Expand-Archive "build/distributions/$base.zip" build/verified
python scripts/smoke.py "build/verified/$base"
if ($LASTEXITCODE) { throw 'Smoke test failed' }
