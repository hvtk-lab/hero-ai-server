$ErrorActionPreference = 'Stop'
Set-Location "$PSScriptRoot/.."
$version = $env:VERSION ?? '0.0.0-ci'
if (!(Test-Path gradle/verification-metadata.xml)) { throw 'Missing checksums' }
./gradlew.bat clean distZip --no-daemon --dependency-verification strict `
    '-PusePublishedContract=true' "-Pversion=$version" '-PbundleWindowsRuntime=true'
if ($LASTEXITCODE) { throw 'Build failed' }
$base = "hero-ai-server-$version"
Expand-Archive "build/distributions/$base.zip" build/verified
python scripts/smoke.py "build/verified/$base/bin/hero-ai-server.bat"
if ($LASTEXITCODE) { throw 'Smoke test failed' }
