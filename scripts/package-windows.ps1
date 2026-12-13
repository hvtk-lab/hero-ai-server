$ErrorActionPreference = 'Stop'
Set-Location "$PSScriptRoot/.."
$version = $env:VERSION ?? '0.0.0-ci'
./gradlew.bat clean distZip --no-daemon `
    '-PusePublishedContract=true' "-Pversion=$version" '-PbundleWindowsRuntime=true'
if ($LASTEXITCODE) { throw 'Build failed' }
$base = "hero-ai-server-$version"
Expand-Archive "build/distributions/$base.zip" build/verified
python scripts/smoke.py "build/verified/$base/bin/hero-ai-server.bat"
if ($LASTEXITCODE) { throw 'Smoke test failed' }
