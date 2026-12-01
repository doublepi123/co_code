# app/src/main/java/io/cocode/app/runtime/storage/

## Responsibility

Maps Android shared storage’s `/sdcard/CoCode/projects/` into the guest when enabled and writable. Agent files live in the app-private guest home.

## Design

- `SharedStorageControllerImpl` persists the `enabled` preference through `SharedStoragePrefs`, checks storage access, creates the public project directory and its README, and compares the running server’s binds with the desired binds for the restart notice. An unavailable public project directory uses the private workspace.
- `SharedStorageDecision` selects the status and project paths. `GuestBinds` emits the private home bind first, then `~/projects` and, while sharing is active, `~/projects-private`. `SharedStorageLayout` defines those paths and prepares the corresponding mount points. While sharing is off or unavailable, the private workspace appears at `~/projects`.
- `LegacyAgentStorage` restores stashed Codex configuration from `~/.codex/.cocode-private` and removes the old CoCode-managed links into `~/.codex-shared`. It moves previously bound private OpenCode `service.json` and `node_modules` into the private home when appropriate. Conflicts are kept under `home-private/opencode/.project-only-backup`; pending moves can finish on the next start. Existing public agent folders are left in place.
- `SharedStorageAndroid.kt` provides the preference implementation and the Android storage permission and settings intents.
- `GitConfigWriter` and `GitConfigBlock` manage the FUSE-friendly Git configuration for the shared project path.

## Integration

`RuntimeServer` calls `prepareForStart` before spawning PRoot, then passes the returned binds to `ProotCommands`. Start and stop callbacks keep the UI's restart notice in sync. Koin injects the controller from `di/AppModule.kt`.

`SharedStorageTest` covers the exact binds, permission changes, fallback and legacy private config recovery. `SharedStorageGuestBindTest` exercises project binds and private agent writes using the installed PRoot and real Android shared storage.
