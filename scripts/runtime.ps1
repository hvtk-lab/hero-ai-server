$ErrorActionPreference = 'Stop'
$jdk = $env:JAVA_HOME
if (!(Test-Path "$jdk/jmods/java.base.jmod")) { throw 'Expected a full Windows JDK 21' }
& "$jdk/bin/jlink.exe" --add-modules java.sql,java.management,java.naming,java.instrument,jdk.unsupported,jdk.crypto.ec --strip-debug --no-header-files --no-man-pages --output build/runtime
if ($LASTEXITCODE) { throw 'jlink failed' }
