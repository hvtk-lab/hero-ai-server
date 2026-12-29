# hero-ai-server

[Local development](AGENTS.md) · [Suite documentation](https://github.com/hvtk-lab/hero-ai-contract/blob/main/docs/README.md) · [Shared changes](https://github.com/hvtk-lab/hero-ai-contract/blob/main/openspec/README.md)

For simulation changes, start with [social encounters](https://github.com/hvtk-lab/hero-ai-contract/blob/main/openspec/specs/social-simulation/spec.md), [relationship milestones](https://github.com/hvtk-lab/hero-ai-contract/blob/main/openspec/specs/relationship-milestones/spec.md) or [battle consequences](https://github.com/hvtk-lab/hero-ai-contract/blob/main/openspec/specs/battle-consequences/spec.md). For synchronization and rewind, see [directed observations](https://github.com/hvtk-lab/hero-ai-contract/blob/main/openspec/specs/native-social-observations/spec.md) and [campaign continuity](https://github.com/hvtk-lab/hero-ai-contract/blob/main/openspec/specs/campaign-continuity/spec.md). The [feature map](https://github.com/hvtk-lab/hero-ai-contract/blob/main/openspec/feature-map.md#capability-coverage) links release-specific implementations and tests.

Local Kotlin (`Ktor` + `Room 3` `@Fts5` + `BundledSQLiteDriver`) sidecar server for the **HVTK Lab Hero AI Suite**.

- Listens on `http://127.0.0.1:18420` (override via `--port`).
- Stores hero memories and campaign timelines in `%LOCALAPPDATA%\HVTKLab\hero-ai-server\data\memory.db` (override via `--db`).
- Tuned for `-Xmx128m`.

> Fan-made project. Not affiliated with, endorsed by, or sponsored by FreeWing. No game assets are distributed here.

## Build and release

Local development uses the sibling contract checkout. See [build and verification](AGENTS.md#3-build-and-verification) for commands and package credentials. [CI](.github/workflows/ci.yml) checks Linux and Windows distributions.

Both jobs check readiness, session sync, journal access and graceful shutdown on a temporary database.
Windows runs the batch launcher without system Java on PATH and with invalid JAVA_HOME.
On tags, Ubuntu downloads the tested Windows ZIP for attestation and release.

A reviewed version tag triggers [publication](.github/workflows/publish.yml) of the attested Windows ZIP. See [version policy](https://github.com/hvtk-lab/.github/blob/main/VERSIONING.md) and the [release runbook](https://github.com/hvtk-lab/game-companion/blob/main/docs/RELEASE_RUNBOOK.md).

## Local sidecar lifecycle

The server opens Room and runs migrations before listening on loopback.
`GET /ready` returns the running build identity, for example:

```json
{"application":"hero-ai-server","version":"0.0.0-ci","protocolVersion":1,"status":"ready"}
```

Check application, ready status and protocol 1 before sending game data.
The release version is diagnostic (`dev` outside the packaged JAR).
Session sync rejects unsupported schema versions with HTTP 409 (`unsupported_protocol`).

For a host-owned process, pass `--stop-on-stdin-close` and keep its stdin pipe open.
Close the pipe to stop HTTP and exit. Standalone launches ignore stdin EOF.
