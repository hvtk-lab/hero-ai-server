#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

version="${VERSION:-0.0.0-ci}"
test -s gradle/verification-metadata.xml
./gradlew clean test distZip --no-daemon --dependency-verification strict \
  -PusePublishedContract=true -Pversion="$version"

base="hero-ai-server-$version"
unzip -q "build/distributions/$base.zip" -d build/verified
test -s "build/verified/$base/bin/hero-ai-server.bat"
python3 scripts/smoke.py "build/verified/$base/bin/hero-ai-server"
