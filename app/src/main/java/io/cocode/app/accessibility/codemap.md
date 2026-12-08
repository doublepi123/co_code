# Android accessibility bridge

The sidecar listens on a randomized abstract Unix-domain socket authenticated with the kernel's peer UID. Its Node stdio adapter and the address are bound into the local Cox guest only, from private app storage, and the runtime replaces the endpoint on every launch. Starting the runtime also registers the adapter as Cox's `cocode-android` MCP server (`CoxMcpRegistration`, never rewriting an existing entry). No shell commands, WebView JS bindings, HTTP endpoint or remote server integration are exposed.

- `AndroidBridge` owns the socket, the persisted on/off switch and the dispatch onto the main thread; replies may complete asynchronously (gestures, screenshots).
- `CoCodeAccessibilityService` routes operations (screen-changing ones settle on active-window changes and return the resulting `screen` nodes or a scaled `image`; `batch` runs several steps and stops at the first failure): inspection, node actions, coordinate gestures, global actions, app launch/listing, intents (links, activities, shares) verified by something new coming to the front, the clipboard, list collection, handoff and screenshots (Android 11+).
- `SystemActions` builds the intents of `open_url`, `intent` and `share` requests (typed extras) and reads/writes the clipboard.
- `TextInput` types for `set_text`: ACTION_SET_TEXT, else the service's own `ServiceKeyboard` (Android 13+, `flagInputMethodEditor`), then the optional submit (ACTION_IME_ENTER or the keyboard's editor action), and reads the field back as `value`.
- `ListCollector` scrolls a list (given or the biggest on screen) to its end and returns its rows deduplicated.
- `Handoff` holds a handoff to the user: bounded waits answered `waiting`, Continue from the overlay, Stop, a 10-minute lapse; screen-changing calls are refused meanwhile.
- `BridgeStatus` answers `status` from `AndroidBridge` itself (works with the service off): service, switch, screen state, capabilities, foreground app and hints.
- `ControlSession.kt` (`ControlTracker`) decides what the phone-control overlay shows: the running action, thinking between actions, and, from the Cox link, needs-you / done / failed / stopped. It also holds the user's Stop. Pure Kotlin, unit-tested.
- `BridgeOverlay` draws it as two accessibility overlay windows of the service: a draggable pill/panel (Stop, Open conversation) and a non-touchable stage (edge tint, target outline, tap ripple). It hides for screenshots and turns untouchable while injected gestures run; the service ignores its windows in `android_inspect` and in settle timing.
- `AndroidBridge` also keeps the Cox link: a long-lived connection on the same socket (`cox_link` v1) on which Cox reports the run state of threads that used the bridge and CoCode sends Stop.
- `BridgeNodes` serializes visible nodes of the active or all windows (with each node's nearest listed `parent` and window bounds) and keeps recent snapshots; an action re-finds its node by path and refuses if the element changed. Password and Android-sensitive text is never serialized.
- The MCP adapter (`assets/android-accessibility-mcp.cjs`) renders node lists as compact text through `assets/android-screen-text.cjs` (numbered elements by window and region, rows folded, `+` for new lines, paging); `format: "json"` keeps the raw nodes.

The Android accessibility service enabled by the user is the only grant. See [setup and validation](../../../../../../../../docs/android-accessibility-bridge.md).
