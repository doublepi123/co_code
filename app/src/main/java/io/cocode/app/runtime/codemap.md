# app/src/main/java/io/cocode/app/runtime/

## Responsibility

Runs Cox inside Alpine under PRoot. CoCode owns Cox installation, repair, updates, crash recovery, process ownership, DNS, shared storage and lifecycle. Cox retains `ServerKind.T3`, saved `t3` identity, port 3773 and T3 Code HTTP authentication protocol.

## Design

- `RuntimeContract.kt` defines lifecycle states, failures, operations, messages, Cox update state and profile-scoped web session capabilities.
- `LocalRuntimeController.kt` serializes operations and recovery under one mutex. Its work counter includes queued operations; watchdog recovery respects explicit running intent and restart budget.
- `ServerKind.kt` contains only `T3` (Cox). Legacy server-selection storage remains for compatibility.
- `RuntimePaths.kt` keeps environment/rootfs and metadata together for atomic activation; guest home, workspace, logs, cache, secrets and command-suite directories remain outside it.
- `RuntimeSecrets.kt` preserves the existing app-private UI password. Cox logs retain the historical `t3.log` name.
- `RestartPolicy.kt`, `UpdateAvailability.kt` and `WorkCounter.kt` are pure helpers.

## Flow

1. Detect supported ABI, recover interrupted environment swaps, normalize symlinks and inspect Cox assets.
2. If no Cox or legacy T3 assets are usable, publish `NotInstalled` without deleting the old environment or user directories.
3. Install or repair downloads Alpine, installs Cox and its environment prerequisites, verifies Cox, native modules and its bundled Cursor SDK, writes metadata and atomically activates staging.
4. Updates copy the active environment, mutate and verify Cox in staging, and atomically activate it. Existing agent files in copied rootfs trees remain untouched.
5. Start protects port ownership, prepares Cox home and launches the owned PRoot process. Provider instances and agents are managed by Cox settings.
6. Stop cancels recovery and terminates only owned processes. Repair preserves home/workspace; full uninstall retains its separate destructive contract.

## Integration

`manifest/` holds rootfs and Cox package pins. `install/` handles staged setup/update, verification, metadata and rollback. `process/` owns Cox launch, data migration, readiness and process ownership. `storage/`, `network/` and `fs/` manage persistent user data, DNS and no-follow filesystem operations. UI, service and DI consume these runtime contracts.
