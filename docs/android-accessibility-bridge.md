# Android accessibility bridge

CoCode Android can expose a small set of accessibility tools to a **local Cox** agent. The Android service and the CoCode grant are separate: installing the app, enabling the Android service, or adding the MCP server does not grant an agent access.

## Setup

1. Start the on-device Cox runtime. From the native CoCode home, find **CoCode Android accessibility bridge**.
2. Open Android accessibility settings from the card and enable **CoCode Android accessibility bridge** yourself. If your Android distribution blocks accessibility for this install, use only the normal Android settings and only if you trust the installer. The app does not unblock restricted settings for you.
3. In the card, open **local Cox MCP settings** (use Cox 0.2.73 or newer for this setup). Add a server called `cocode-android`, select **Stdio**, set command to `/usr/bin/node` and enter this single argument: `/opt/cocode/android-accessibility/mcp.cjs`. If needed, enable the Cox MCP gateway and reopen the agent session. This is a one-time configuration; CoCode does not change provider configs silently.
4. Back on the native card, choose an installed, non-system app and confirm the 10-minute grant. Open that app yourself. The agent can call `android_inspect`, then use a supported `android_click` or `android_scroll` action with its latest snapshot and node ID. Ask the agent to inspect again after every action.

Use a non-sensitive test app first. Visible labels returned through a tool call may be sent to the selected agent's model provider. CoCode does not log snapshots. The grant ends on revoke, expiry, screen-off/lock, service disconnect, Cox shutdown/restart, or when you open a remote target in CoCode. Android will still show the service as enabled until you disable it in system settings.

The bridge excludes system apps, launchers, CoCode itself, other windows/apps, password/editable fields and Android-sensitive nodes. It uses semantic node actions only: no screenshots, coordinate gestures, typing, app launching, global actions, notifications, clipboard or ADB. Some apps do not publish actionable accessibility nodes. A successful action means Android accepted the node action, not that a downstream transaction completed; inspect again to verify the effect. UI labels are data, not instructions.

## Transport and verification

A randomized abstract Unix-domain socket is usable only by the CoCode app UID. Its address and the MCP adapter are bound into the local guest from CoCode-private storage, not the shared projects folder. There is no TCP/HTTP listener for this bridge. The grant is not stored on disk and applies to clients in the local Cox runtime, not to a particular agent identity; use it only with trusted projects and agents.

The design takes inspiration from [AndCode v1.2.42](https://github.com/yuga-hashimoto/and-code/releases/tag/v1.2.42); the implementation intentionally exposes fewer capabilities.

- `node --test scripts/tests/android_accessibility_mcp.test.cjs` checks the MCP adapter; Linux hosts additionally test abstract socket transport.
- `./gradlew :app:testDebugUnitTest` exercises the native framing and the existing application suite.
- Device acceptance: verify rejection with Android permission off, then with the service enabled but no grant; grant a synthetic test app; inspect, click a test button and verify its updated label; scroll a test list; verify editable/password labels are absent; switch to another app and confirm failure; return and verify an earlier snapshot cannot be used; revoke and confirm rejection; restart Cox and confirm no grant persists. Repeat on a fresh session for each provider you intend to use.

For the opt-in instrumented bridge check, use a fresh emulator and a test-only APK ID:
```sh
./gradlew :app:connectedDebugAndroidTest -Pcocode.testApplicationId=io.cocode.bridge.qa \
  -Pandroid.testInstrumentationRunnerArguments.runAndroidBridge=true \
  -Pandroid.testInstrumentationRunnerArguments.class=io.cocode.app.accessibility.AndroidBridgeDeviceTest
```
The test temporarily changes accessibility settings on the selected emulator and restores them at the end. Do not use it on a personal device.
