# Cox settings integration

CoCode installs, updates, repairs and runs Cox (`@doublepi123/cox`) with the Alpine packages and native build prerequisites Cox needs. Cox provider settings own coding-agent installation, updates, removal, provider configuration and sign-in. CoCode does not seed provider instances or maintain an agent selection.

## Configuration flow

Home links to Cox's model center and provider settings in the authenticated local WebView. CoCode starts Cox when needed and keeps `COX_UPDATES_MANAGED_BY=CoCode`, so Cox's own update mechanism remains disabled while CoCode manages Cox package updates.

The bundled Cursor SDK check is limited to verifying SDK files within the Cox package; CoCode does not install or select Cursor as an agent. The Alpine environment retains `nodejs`, `npm`, `bash`, `git`, `curl`, `ripgrep`, `openssh-client`, `ca-certificates`, `python3`, `uv`, `tar`, `gzip`, `bzip2`, `unzip`, `gcompat`, and native build tools for Cox's `node-pty`. Staged verification repairs missing managed prerequisites in older environments.

## Existing installations

Old CoCode metadata may contain an `agents` map. The metadata reader ignores unknown fields, and newly written metadata does not include that map. Old persisted agent-selection preferences are no longer read. Existing agent binaries, npm packages and links in the rootfs are never deleted by detection, repair staging, or Cox updates; copied environments retain those files, and Cox can continue to use and manage them.

## Verification scope

Unit tests cover metadata compatibility, Cox package installation/update, prerequisite repair, native modules, the bundled SDK check, atomic staging and rollback, settings routes and translations. Android device tests are required to establish ABI/PRoot behavior; successful package metadata is not proof that every Cox-managed provider works on Android/Alpine.

The Cox provider UI and provider-specific installation/authentication are maintained by Cox and are not native CoCode flows.
