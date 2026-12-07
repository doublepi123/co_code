# Android accessibility bridge

The sidecar listens on a randomized abstract Unix-domain socket authenticated with the kernel's peer UID. Its Node stdio adapter and the address are bound into the local Cox guest only, from private app storage. The runtime closes and replaces the endpoint across launches. No shell commands, WebView JS bindings, HTTP endpoint or remote server integration are exposed.

The native Home card is the only production grant path. The Android accessibility service plus an in-memory, ten-minute grant for a single eligible foreground app are required. Accessibility window changes invalidate node snapshots. Each snapshot permits one supported semantic action; stale or mismatched nodes fail closed. Android API-sensitive and editable/password subtrees are not serialized. Lock/screen-off, disconnect, local runtime stop and remote navigation revoke the grant.

See [setup and validation](../../../../../../../../docs/android-accessibility-bridge.md).
