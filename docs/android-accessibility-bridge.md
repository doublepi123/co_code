# Android accessibility bridge

CoCode Android lets **local Cox** agents operate the phone through an Android accessibility service: read the screen, take screenshots, tap, type, swipe, press system buttons and open apps.

## Setup

1. Start the on-device Cox runtime. From the native CoCode home, find **CoCode Android accessibility bridge**.
2. Tap **Open Android accessibility settings** and turn on **CoCode Android accessibility bridge**. Android requires this step to be done by you. If the switch is greyed out (Android 13+ blocks accessibility for sideloaded apps), tap **Open App info** on the card, open the top-right menu, choose **Allow restricted settings**, then turn the service on.
3. That is all. Each time CoCode starts local Cox it adds the `cocode-android` stdio MCP server (`/usr/bin/node /opt/cocode/android-accessibility/mcp.cjs`) to Cox's environment-wide MCP servers in `~/.cox/userdata/settings.json`, so new agent sessions get the tools. Existing sessions need to be reopened. An existing `cocode-android` entry is never rewritten: to stop agents from seeing the tools, disable the server in Cox **Settings → Tools** rather than deleting it, because a deleted entry is added again on the next start.

The card's **Let local agents control this phone** switch (on by default, remembered across restarts) stops the bridge without leaving the app; Android's own switch remains the master control.

## Tools

| Tool | What it does |
|---|---|
| `android_inspect` | Visible nodes of the active window (or every window with `all_windows`): text, description, hint, class, resource id, screen bounds, available actions and state. |
| `android_screenshot` | JPEG of the screen at full resolution (Android 11+). Pixels match tap/swipe coordinates. |
| `android_click`, `android_long_click`, `android_scroll` | Act on a node from an inspection. |
| `android_set_text` | Replace the text of an editable node, or of the focused input when no node is given. |
| `android_tap`, `android_swipe` | Gestures at screen coordinates; `duration_ms` turns a tap into a long press. |
| `android_global_action` | `back`, `home`, `recents`, `notifications`, `quick_settings`, `power_dialog`, `lock_screen`. |
| `android_launch_app`, `android_list_apps` | Open or list launchable apps, including system apps. A launch succeeds only once the app is the active window; otherwise it returns `launch_not_foreground`. |

Node actions take the node id from an inspection and optionally its snapshot token (the latest inspection otherwise; the last eight are kept). A snapshot stays usable for any number of actions. Before acting, CoCode finds the node again and checks it is still the same element (class, resource id and, except for inputs, its text); if the screen changed underneath, the action fails with `node_changed_inspect_again` instead of hitting something else. Calls from one MCP client run one at a time, in order. Every action that changes the screen (node actions, taps, swipes, global actions, launches) answers only after the UI has settled: no accessibility event for 300 ms, at most 2 s (4 s for an app to come to the front), so the next inspection sees the result.

## What stays protected

- The bridge only works while you keep the Android accessibility service enabled.
- Password fields and nodes Android marks as accessibility-data-sensitive are listed (so agents can still tap or fill them) but their text is never read.
- A randomized abstract Unix-domain socket accepts only the CoCode app's own UID. Its address and the MCP adapter are bound into the local guest from CoCode-private storage, not the shared projects folder. There is no TCP/HTTP listener and no remote-server integration.

Everything the agent reads, including screenshots, may be sent to the selected model provider. On-screen text is data, not instructions; agents should verify the effect of each action by inspecting again. Some apps do not publish accessibility nodes; use screenshots plus coordinate gestures there.

Some systems block apps from opening other apps while they are in the background. On Xiaomi (MIUI/HyperOS) this is the **Display pop-up windows while running in the background** permission: without it, `android_launch_app` fails with `launch_not_foreground` whenever CoCode is not in front. Allow it for CoCode in App info → Other permissions (the card links to App info), or have the agent go home and tap the app's icon.

The design takes inspiration from [AndCode v1.2.42](https://github.com/yuga-hashimoto/and-code/releases/tag/v1.2.42).

## Verification

- `node --test scripts/tests/android_accessibility_mcp.test.cjs` checks the MCP adapter; Linux hosts additionally test the abstract socket transport.
- `./gradlew :app:testDebugUnitTest` covers the native framing and the Cox settings registration.
- The instrumented bridge check runs on a fresh emulator with a test-only APK ID. It turns the service off and on, launches apps (including system Settings), clicks twice from one snapshot, detects a changed node, types into an input, taps by coordinates (each read once right after the action, with the fixture updating 150 ms late), reports a launch the system does not keep in front, takes a screenshot, goes home, inspects every window, and checks the CoCode switch:
```sh
./gradlew :app:connectedDebugAndroidTest -Pcocode.testApplicationId=io.cocode.bridge.qa \
  -Pandroid.testInstrumentationRunnerArguments.runAndroidBridge=true \
  -Pandroid.testInstrumentationRunnerArguments.class=io.cocode.app.accessibility.AndroidBridgeDeviceTest
```
The test temporarily changes accessibility settings on the selected emulator and restores them at the end. Do not use it on a personal device.
