# Agent Instructions — `hero-ai-server`

*Repository-specific instructions for `hvtk-lab/hero-ai-server` only.*

## 1. Start here

[Local overview](README.md) · [Constitution](https://github.com/hvtk-lab/.github/blob/main/CONSTITUTION.md) · [Workflow](https://github.com/hvtk-lab/.github/blob/main/WORKFLOW.md) · [Documentation ownership](https://github.com/hvtk-lab/.github/blob/main/DOCUMENTATION.md)

For shared Hero AI work, read the [OpenSpec guide](https://github.com/hvtk-lab/hero-ai-contract/blob/main/openspec/README.md) and run `openspec context` here. Confirm the `hero-ai` store points to the intended `hero-ai-contract` checkout and check its branch before writing. Run `openspec list` here. Keep plans and specs in the shared store. Follow the relevant Handoff and declared paths. Check the current checkout for unrelated work. Use the existing installation and player profile.

## 2. Boundary Invariants (`hero-ai-server`)
- Bind HTTP/WebSocket **exclusively to `127.0.0.1`** (default port `18420`, override via `--port`).
- Keep JVM heap bounded (`-Xmx128m`) and never depend on Unity/IL2CPP proxies or game assets.
- All persistent data lives outside game folders (`%LOCALAPPDATA%\HVTKLab\hero-ai-server\data\memory.db`) via Room 3 + `BundledSQLiteDriver` (WAL mode).
- All timeline queries and `@Fts5` searches must filter `is_reverted = 0` and scope by `campaign_key`.
- **Contract-First Wire DTOs**: all HTTP request/response wire payloads exchanged with Bridge or Dashboard MUST live in `hero-ai-contract`; never define ad-hoc `@Serializable` wire DTOs in `hero-ai-server`.
- **Room Schema & `@AutoMigration` First**: keep `exportSchema = true` and commit generated `schemas/*.json`; prefer Room `@AutoMigration` for additive schema changes (new tables or columns with defaults), reserving manual `Migration` SQL / `AutoMigrationSpec` for data transforms or `@Fts5`.

## 3. Build and verification

Use JDK 21 and the sibling `../hero-ai-contract` checkout for local Gradle builds. Run the server separately only when the packaged host is idle or use a distinct loopback port and database.

```powershell
.\gradlew.bat test
.\gradlew.bat run
```

- For timeline changes run `CampaignIsolationAndRewindTest` and `BridgeTimelineTest`. For directed observations include the reconciler tests. See the [suite requirements](https://github.com/hvtk-lab/hero-ai-contract/blob/main/docs/README.md#requirements-and-implementation).
- For CI parity use `./scripts/verify.sh` in Bash and `./scripts/package-windows.ps1` on Windows. Provide GitHub Packages read access through `GITHUB_ACTOR` and `GITHUB_TOKEN`. These builds select `-PusePublishedContract=true` and the version in [libs.versions.toml](gradle/libs.versions.toml).
- To package locally against the sibling contract with a Windows x64 JDK 21 in `JAVA_HOME`, run `.\gradlew.bat distZip "-PbundleWindowsRuntime=true"`. The linked runtime includes module notices in `runtime/legal`.
