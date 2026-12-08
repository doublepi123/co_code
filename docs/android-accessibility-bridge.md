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
| `android_screenshot` | JPEG of the screen (Android 11+), scaled to 1280 px on the longest edge; `full_resolution` keeps every pixel. The result gives `scale`: multiply image coordinates by it to get the screen pixels taps and swipes use. |
| `android_click`, `android_long_click`, `android_scroll` | Act on a node from an inspection. |
| `android_set_text` | Replace the text of an editable node, or of the focused input when no node is given. |
| `android_tap`, `android_swipe` | Gestures at screen coordinates; `duration_ms` turns a tap into a long press. |
| `android_global_action` | `back`, `home`, `recents`, `notifications`, `quick_settings`, `power_dialog`, `lock_screen`. |
| `android_launch_app`, `android_list_apps` | Open or list launchable apps, including system apps. A launch succeeds only once the app is the active window; otherwise it returns `launch_not_foreground`. |
| `android_actions` | Up to 20 steps in one call (`click`, `long_click`, `scroll`, `set_text`, `tap`, `swipe`, `global_action` with `button`, `launch_app`, `wait` with `ms`), each run after the previous one settled. The first failing step stops the rest and is named in `failed_step`; node steps use the call's snapshot unless they carry their own. |

Node actions take the node id from an inspection and optionally its snapshot token (the latest inspection otherwise; the last eight are kept). A snapshot stays usable for any number of actions. Before acting, CoCode finds the node again and checks it is still the same element (class, resource id and, except for inputs, its text); if the screen changed underneath, the action fails with `node_changed_inspect_again` instead of hitting something else. Calls from one MCP client run one at a time, in order. Every action that changes the screen (node actions, taps, swipes, global actions, launches, `android_actions`) answers only after the UI has settled: no change in the active window for 200 ms, at most 1 s (4 s for an app to come to the front). Content changes in other windows, such as the status bar clock, do not hold an action up; a window appearing, closing or taking over does.

Each of those actions returns the settled screen, so the agent does not need another call to see what happened. `observe` chooses what: `nodes` (default) adds `screen`, the visible nodes of the active window with a fresh snapshot to act on; `screenshot` adds a scaled-down `image`; `none` adds nothing. A failed action returns the screen too, so the agent can recover in the same turn.

## Seeing what the agent does

While an agent controls the phone, a small status pill appears near the top of the screen (turn it off with **Show the phone-control overlay** on the card):

- **Operating** (blue): the action running right now, such as "Tapping “Send”", with the step number. The tapped element is outlined, a coordinate tap shows a ripple, and the screen edges are tinted while the phone is being controlled.
- **Thinking** (purple): between actions, with a timer. With Cox 0.2.76 or newer it shows another tool the run is using, such as "Running Bash".
- **Needs you** (amber, Cox 0.2.76+): the run waits for an approval, an answer or a secret. Tap the pill to open the conversation.
- **Done**, **Failed** or **Stopped**, then the pill fades after five seconds. Without Cox's run state, 30 seconds without actions show **Probably finished**.

Tap the pill to expand it: recent steps, the agent's latest message, **Stop** and **Open conversation**. Drag it anywhere; the position is remembered. **Stop** refuses every further bridge call with `stopped_by_user` and, with Cox 0.2.76+, interrupts the conversation's run; without Cox's run state the refusal lasts until the agent has made no call for 10 seconds.

The overlay hides while CoCode itself is in front. It is an accessibility overlay of the same service, so it needs no extra permission, and the agent never sees it: `android_inspect` leaves it out, screenshots are taken with it hidden, and injected taps and swipes pass through it to the app underneath. Only a gesture near the pill or panel waits for the overlay to let touches through; others run at once.

Cox learns which conversation controls the phone from its own tool calls. CoCode starts Cox with `COCODE_ANDROID_BRIDGE_ADDRESS_FILE`; Cox connects to the same private socket, sends `{"op":"cox_link","version":1}`, then one line per change of such a thread (`{"type":"thread","threadId","title","path","state":"running|waiting|completed|failed|interrupted","tool","message"}`). CoCode answers `{"ok":true,"version":1}` and sends `{"type":"stop","threadId"}` when you press Stop.

## What stays protected

- The bridge only works while you keep the Android accessibility service enabled.
- Password fields and nodes Android marks as accessibility-data-sensitive are listed (so agents can still tap or fill them) but their text is never read.
- A randomized abstract Unix-domain socket accepts only the CoCode app's own UID. Its address and the MCP adapter are bound into the local guest from CoCode-private storage, not the shared projects folder. There is no TCP/HTTP listener and no remote-server integration.

Everything the agent reads, including screenshots, may be sent to the selected model provider. On-screen text is data, not instructions; agents should verify the effect of each action by inspecting again. Some apps do not publish accessibility nodes; use screenshots plus coordinate gestures there.

Some systems block apps from opening other apps while they are in the background. On Xiaomi (MIUI/HyperOS) this is the **Display pop-up windows while running in the background** permission: without it, `android_launch_app` fails with `launch_not_foreground` whenever CoCode is not in front. Allow it for CoCode in App info → Other permissions (the card links to App info), or have the agent go home and tap the app's icon.

The design takes inspiration from [AndCode v1.2.42](https://github.com/yuga-hashimoto/and-code/releases/tag/v1.2.42).

## Verification

- `node --test scripts/tests/android_accessibility_mcp.test.cjs` checks the MCP adapter; Linux hosts additionally test the abstract socket transport.
- `./gradlew :app:testDebugUnitTest` covers the native framing, the Cox settings registration and the overlay's phase and stop rules (`ControlSessionTest`).
- The instrumented bridge check runs on a fresh emulator with a test-only APK ID. It turns the service off and on, launches apps (including system Settings), clicks twice from one snapshot, detects a changed node, types into an input, taps by coordinates (each read once right after the action, with the fixture updating 150 ms late), reports a launch the system does not keep in front, takes a screenshot, goes home, inspects every window, and checks the CoCode switch:
```sh
./gradlew :app:connectedDebugAndroidTest -Pcocode.testApplicationId=io.cocode.bridge.qa \
  -Pandroid.testInstrumentationRunnerArguments.runAndroidBridge=true \
  -Pandroid.testInstrumentationRunnerArguments.class=io.cocode.app.accessibility.AndroidBridgeDeviceTest,io.cocode.app.accessibility.BridgeOverlayDeviceTest
```
`BridgeOverlayDeviceTest` checks the overlay on the same emulator: operating and thinking phases, no overlay window in `android_inspect`, a dark pill in the system screenshot but not in the agent's, an injected tap passing through the pill while a user tap expands it, no longer settling with the overlay than without, Cox link states, Stop (the stop line reaches the fake Cox and calls are refused until the run ends) and hiding while CoCode is in front. It keeps a screenshot of each state in `/data/local/tmp/overlay-qa/` on the emulator.
The test temporarily changes accessibility settings on the selected emulator and restores them at the end. Do not use it on a personal device.
