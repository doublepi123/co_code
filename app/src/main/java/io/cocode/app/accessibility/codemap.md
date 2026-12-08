# Android accessibility bridge

The sidecar listens on a randomized abstract Unix-domain socket authenticated with the kernel's peer UID. Its Node stdio adapter and the address are bound into the local Cox guest only, from private app storage, and the runtime replaces the endpoint on every launch. Starting the runtime also registers the adapter as Cox's `cocode-android` MCP server (`CoxMcpRegistration`, never rewriting an existing entry). No shell commands, WebView JS bindings, HTTP endpoint or remote server integration are exposed.

- `AndroidBridge` owns the socket, the persisted on/off switch and the dispatch onto the main thread; replies may complete asynchronously (gestures, screenshots).
- `CoCodeAccessibilityService` routes operations: inspection, node actions, coordinate gestures, global actions, app launch/listing and screenshots (Android 11+).
- `BridgeNodes` serializes visible nodes of the active or all windows and keeps recent snapshots; an action re-finds its node by path and refuses if the element changed. Password and Android-sensitive text is never serialized.

The Android accessibility service enabled by the user is the only grant. See [setup and validation](../../../../../../../../docs/android-accessibility-bridge.md).
