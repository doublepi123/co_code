# app/src/main/java/io/cocode/app/runtime/process/

## Responsibility

Launches, probes and stops the owned Cox process inside PRoot. Preserves legacy T3 bundle/data compatibility, protects loopback identity and secrets, and migrates `.t3` data to `.cox` when needed.

## Design

- `RuntimeServer` / `ProotRuntimeServer` own one process with monotonic launch/readiness ids. Foreign listeners are never sent credentials.
- `ProotCommands` builds PRoot argv, binds and sanitized guest environments. Cox receives `COX_HOME`, `COX_AUTH_PASSWORD` and launch-only `COX_ANDROID_WAKE_NONCE`; legacy T3 bundles retain compatibility behavior.
- `RuntimeWakeCoordinator` accepts nonce-bound Cox wake frames for the current launch and reconciles native wake-lock state before acknowledging them.
- `CoxHomeMigration` moves `.t3` to `.cox` once without merging or overwriting an existing Cox home.
- No provider instances are seeded by CoCode. Cox decides which providers exist and owns their installation and configuration.
- `HealthProbe`, `Readiness`, `ProcessTree` and stale-server cleanup validate identity, readiness and process ownership before signaling.
- Native PRoot/loader paths, bounded diagnostic logs and DNS refresh are managed alongside the process lifecycle.

Cox provider authentication and installation are handled in Cox's settings UI. The bundled Cursor SDK check is confined to verification of the Cox package.
