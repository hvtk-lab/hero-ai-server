# Agent Instructions — `hero-ai-server`

*Repository-specific instructions for `hvtk-lab/hero-ai-server` only.*

## 1. Governance & Context
1. **Org Constitution & Workflow**: `hvtk-lab/.github` ([`CONSTITUTION.md`](https://github.com/hvtk-lab/.github/blob/main/CONSTITUTION.md), [`WORKFLOW.md`](https://github.com/hvtk-lab/.github/blob/main/WORKFLOW.md))
2. **Hero AI Architecture & Designs**: [`hero-ai-contract/docs/README.md`](../hero-ai-contract/docs/README.md)

## 2. Boundary Invariants (`hero-ai-server`)
- Bind HTTP/WebSocket **exclusively to `127.0.0.1`** (default port `18420`, override via `--port`).
- Keep JVM heap bounded (`-Xmx128m`) and never depend on Unity/IL2CPP proxies or game assets.
- All persistent data lives outside game folders (`%LOCALAPPDATA%\HVTKLab\hero-ai-server\data\memory.db`) via Room 3 + `BundledSQLiteDriver` (WAL mode).
- All timeline queries and `@Fts5` searches must filter `is_reverted = 0` and scope by `campaign_key`.
- **Contract-First Wire DTOs**: all HTTP request/response wire payloads exchanged with Bridge or Dashboard MUST live in `hero-ai-contract`; never define ad-hoc `@Serializable` wire DTOs in `hero-ai-server`.
- **Room Schema & `@AutoMigration` First**: keep `exportSchema = true` and commit generated `schemas/*.json`; prefer Room `@AutoMigration` for additive schema changes (new tables or columns with defaults), reserving manual `Migration` SQL / `AutoMigrationSpec` for data transforms or `@Fts5`.

## 3. Build & Verification Commands
```powershell
.\gradlew.bat test
.\gradlew.bat run
```
