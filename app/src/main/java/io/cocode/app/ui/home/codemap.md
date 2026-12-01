# app/src/main/java/io/cocode/app/ui/home/

## Responsibility

The control-room home screen shows Cox runtime setup, start/stop, failures, Cox update availability, details and logs; shared-storage controls; Cox settings shortcuts; and saved remote servers.

## Files

- `HomeScreen.kt`: `HomeScreen`, `HomeActions`, header and one-shot entrance.
- `LocalRuntimeCard.kt`: runtime phases, update notice, details, footer toggles and Cox settings shortcuts.
- `SharedStorageCard.kt`: shared-project state, permissions and restart controls.
- `RemoteServers.kt`: saved remote server list and editor.
- `ServerOrder.kt`: stable reorder geometry, drag/menu movement and accessibility actions.

## Design and flow

State is hoisted; composables receive plain data and `HomeActions`. The root collects runtime, update, remote-server and storage state while HOME is visible. Install, repair, update, start and stop dispatch through the runtime controller. Update offers and failure details cover Cox only.

Cox model-center and provider-settings shortcuts open their Cox routes in the authenticated local WebView, starting Cox when needed. Agent installation, updates, removal and sign-in are owned by Cox provider settings; there is no CoCode agent picker or persisted selection. Older agent files are preserved in the rootfs and are not listed or changed by CoCode.

Shared storage exposes only the projects directory and confirms before switching back to the private workspace. Remote server records retain their independent encrypted persistence and profile cleanup behavior.
