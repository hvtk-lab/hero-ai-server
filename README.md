# hero-ai-server

Local Kotlin (`Ktor` + `Room 3` `@Fts5` + `BundledSQLiteDriver`) sidecar server for the **HVTK Lab Hero AI Suite**.

- Listens on `http://127.0.0.1:18420` (override via `--port`).
- Stores hero memories and campaign timelines in `%LOCALAPPDATA%\HVTKLab\hero-ai-server\data\memory.db` (override via `--db`).
- Tuned for `-Xmx128m`.

> Fan-made project. Not affiliated with, endorsed by, or sponsored by FreeWing. No game assets are distributed here.

## Build and release

Local Gradle builds use the sibling `../hero-ai-contract` checkout by default.
CI runs `./scripts/verify.sh` with JDK 21 and GitHub Packages read access
via `GITHUB_ACTOR` and `GITHUB_TOKEN`. This selects `-PusePublishedContract=true`
and the `contract` bundle in `gradle/libs.versions.toml`. Update
`[versions].contract` there to upgrade all three modules.

Gradle strictly checks dependency and plugin artifacts (JAR and KLIB) against
SHA-256 digests in `gradle/verification-metadata.xml`. The project excludes
POM and Gradle module metadata from checksum verification.
For intentional upgrades, run `./gradlew --write-verification-metadata sha256 test distZip`
locally and with `-PusePublishedContract=true` and package read access.
Review new hashes against trusted artifacts before committing the metadata.

Ubuntu runs `scripts/verify.sh` for Kotlin tests and a JVM distribution smoke test.
Windows then runs `scripts/package-windows.ps1` with the same package credentials.
To package locally with a sibling Contract and JAVA_HOME set to a Windows x64 JDK 21,
run `./gradlew.bat distZip "-PbundleWindowsRuntime=true"`. Gradle runs createRuntime
to link the JVM and include its module notices under runtime/legal.

Both jobs check health, session sync and journal access on a temporary database.
Windows runs the batch launcher without system Java on PATH and with invalid JAVA_HOME.
On tags, Ubuntu downloads the tested Windows ZIP for attestation and release.

A version tag such as `v1.2.3` on a commit in main history runs the same
checks, attests the distribution and releases `hero-ai-server-1.2.3.zip`.

Use `vX.Y.Z` for stable releases or append `-alpha01`, `-beta01` or `-rc01`
(sequence 01–99). GitHub publishes both automatically and marks suffixed
versions as prereleases. Artifact versions omit the leading `v`.
