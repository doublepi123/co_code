# app/src/main/java/io/cocode/app/runtime/install/

## Responsibility

Builds, verifies and activates Alpine + Node + Cox in staging using an atomic directory swap. Guest home, workspace and credentials are outside the replaceable environment. Existing agent files inside copied rootfs trees are preserved and are not managed by CoCode.

## Design

- `RuntimeInstaller.kt` defines schema-2 Cox metadata and the Cox-only package-version source. Metadata decoding ignores unknown fields, including the legacy `agents` map.
- `RuntimeEnvironmentInstaller.kt` installs Cox and its dependencies on fresh setup, updates Cox in a staged environment, verifies the Cox package and activates verified metadata/assets.
- `InstalledComponents.kt` checks Cox package identity, native modules and the bundled Cursor SDK within the Cox package.
- The package set includes Node/npm, bash, git, curl, ripgrep, SSH, certificates, Python, uv, tar, gzip, bzip2, unzip, gcompat and native build tools. Verification repairs missing Cox-provider prerequisites in older environments.
- Cox update discovery checks the npm registry only for `@doublepi123/cox`; agent version discovery belongs to Cox provider settings.
- `VerifiedRuntimeDownloader.kt` and `RuntimeArchive.kt` provide streamed downloads, checksum verification and safe extraction.
- `EnvironmentActivation.kt` implements atomic active/staging/rollback renames and interrupted-swap recovery.

## Invariants and tests

Active files remain untouched until activation. Staged Cox verification does not inspect, restore, uninstall or rewrite coding-agent files. Failed installation/update retains the active environment. Installer commands use a disposable staging home and no server password.

JVM tests cover swap crash points, legacy metadata decoding, Cox installation and migration, prerequisite repair, SDK checks and guest output teardown. Device tests cover actual ABI/PRoot/native behavior.
