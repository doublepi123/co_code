# Android accessibility bridge

CoCode Android lets **local Cox** agents operate the phone through an Android accessibility service: read the screen, take screenshots, tap, type, swipe, press system buttons, open apps, links and system screens, use the clipboard, read whole lists, and hand the phone to you when a step needs you.

## Setup

1. Start the on-device Cox runtime. From the native CoCode home, find **CoCode Android accessibility bridge**.
2. Tap **Open Android accessibility settings** and turn on **CoCode Android accessibility bridge**. Android requires this step to be done by you. If the switch is greyed out (Android 13+ blocks accessibility for sideloaded apps), tap **Open App info** on the card, open the top-right menu, choose **Allow restricted settings**, then turn the service on.
3. That is all. Each time CoCode starts local Cox it adds the `cocode-android` stdio MCP server (`/usr/bin/node /opt/cocode/android-accessibility/mcp.cjs`) to Cox's environment-wide MCP servers in `~/.cox/userdata/settings.json`, so new agent sessions get the tools. Existing sessions need to be reopened. An existing `cocode-android` entry is never rewritten: to stop agents from seeing the tools, disable the server in Cox **Settings → Tools** rather than deleting it, because a deleted entry is added again on the next start.

The card's **Let local agents control this phone** switch (on by default, remembered across restarts) stops the bridge without leaving the app; Android's own switch remains the master control.

## Tools

| Tool | What it does |
|---|---|
| `android_inspect` | The screen as compact text (see below), of the active window or every window with `all_windows`; `page` for long screens; `format: "json"` for every field of every node (text, description, hint, class, resource id, bounds, actions, state, parent). |
| `android_screenshot` | JPEG of the screen (Android 11+), scaled to 1280 px on the longest edge; `full_resolution` keeps every pixel. The result gives `scale`: multiply image coordinates by it to get the screen pixels taps and swipes use. |
| `android_click`, `android_long_click`, `android_scroll` | Act on a node from an inspection. |
| `android_set_text` | Replace the text of an editable node, or of the focused input when no node is given. `submit` then presses the field's enter/send/search action. Fields that ignore accessibility typing (custom, web or game editors) get the text through the service's own keyboard on Android 13+ (`via: "keyboard"`). The result's `value` is the field's text afterwards, never for password or sensitive fields. |
| `android_tap`, `android_swipe` | Gestures at screen coordinates; `duration_ms` turns a tap into a long press. |
| `android_global_action` | `back`, `home`, `recents`, `notifications`, `quick_settings`, `power_dialog`, `lock_screen`. |
| `android_launch_app`, `android_list_apps` | Open or list launchable apps, including system apps. A launch succeeds only once the app is the active window; otherwise it returns `launch_not_foreground`. |
| `android_open_url` | Open a link or deep link (`https:`, `tel:`, `sms:`, `mailto:`, `geo:`, `market:` or an app's own scheme), optionally in one `package`. Succeeds once something new is in front (`foreground` names it), otherwise `nothing_opened`; `no_app_for_intent` when nothing handles it. |
| `android_start_activity` | Start an activity by intent: `action`, `data`, `type`, `package`, `component` (`package/class`), `categories` and typed `extras` (`string`, `int`, `long`, `double`, `bool`, `string_array`). Settings pages, calendar events, alarms, dialers or an app's own screens without navigating the UI. |
| `android_share_text` | Share text through the share sheet, or straight to one app with `package`. |
| `android_clipboard_get`, `android_clipboard_set` | Read or write the clipboard. Since Android 10 only the app in front and the keyboard may read it, so reading from the background usually answers `clipboard_unreadable` with a way around it; writing always works. |
| `android_collect` | Scroll a list (the given node, or the biggest list on screen) to its end and return every row's text, deduplicated in order, up to 15 pages; `end` says why it stopped (`end_of_list`, `max_pages`, `max_items`). |
| `android_handoff` | Hand the phone to you (see below). |
| `android_status` | What works right now: the accessibility service and CoCode switch, screen on or locked, screenshots, keyboard typing, the app in front, and hints for what you must do (including vendor background settings). Answers even while the service is off. |
| `android_actions` | Up to 20 steps in one call (`click`, `long_click`, `scroll`, `set_text`, `tap`, `swipe`, `global_action` with `button`, `launch_app`, `open_url`, `start_activity`, `share_text`, `wait` with `ms`), each run after the previous one settled. The first failing step stops the rest and is named in `failed_step`; node steps use the call's snapshot unless they carry their own. |

Node actions take the node id from an inspection and optionally its snapshot token (the latest inspection otherwise; the last eight are kept). A snapshot stays usable for any number of actions. Before acting, CoCode finds the node again and checks it is still the same element (class, resource id and, except for inputs, its text); if the screen changed underneath, the action fails with `node_changed_inspect_again` instead of hitting something else. Calls from one MCP client run one at a time, in order. Every action that changes the screen (node actions, taps, swipes, global actions, launches, `android_actions`) answers only after the UI has settled: no change in the active window for 200 ms, at most 1 s (4 s for an app to come to the front). Content changes in other windows, such as the status bar clock, do not hold an action up; a window appearing, closing or taking over does.

Each of those actions returns the settled screen, so the agent does not need another call to see what happened. `observe` chooses what: `nodes` (default) adds the visible elements of the active window with a fresh snapshot to act on; `screenshot` adds a scaled-down `image`; `none` adds nothing. A failed action returns the screen too, so the agent can recover in the same turn.

### Screen text

The MCP adapter turns the native node list into a few lines, so a screen costs the model far fewer tokens (the emulator's Settings home: 9,860 characters of JSON, 1,693 of text):

```text
snapshot cb152e49-… · com.android.settings "Settings"
-- top
[1] image-button "Profile picture, double tap to open Google Account" @954,338
-- middle
[3] tap "Search settings" @540,660
[6] tap "Network & internet · Mobile, Wi‑Fi, hotspot" @540,886
+[18] tap "Battery · 100%" @540,1810
```

Each line is `[id] role "label" state @x,y`: the id to act on, a role (`tap`, `button`, `input`, `switch`, `checkbox`, `list`, `text`, …), the label, state such as `on`/`off`, `selected`, `focused`, `disabled`, `password`, `offscreen`, and the centre in screen pixels for coordinate gestures. Lines are grouped by window (with `all_windows`) and by the top, middle and bottom of the screen. Text inside a tappable row is folded into that row instead of being listed again. `+` marks what is new since the previous screen of the same app, when only part of it changed. A page holds about 4,000 characters; the footer tells the agent to call `android_inspect` with the next `page`.

### Handing the phone to you

When a step needs you (a login, a verification code, a payment, a personal choice), the agent calls `android_handoff` with a reason. The overlay opens as **Your turn** with the reason, **Continue** and **Stop**; it appears even if you turned the overlay off. Each call waits up to 45 seconds, below MCP clients' tool timeouts, and answers `waiting` so the agent calls again; meanwhile CoCode refuses the agent's screen-changing actions with `handoff_pending` (reading stays allowed). **Continue** answers `continued` with the screen you left; **Stop** ends phone control as usual; after 10 minutes the handoff lapses with `handoff_expired`.

## Seeing what the agent does

While an agent controls the phone, a small status pill appears near the top of the screen (turn it off with **Show the phone-control overlay** on the card):

- **Operating** (blue): the action running right now, such as "Tapping “Send”", with the step number. The tapped element is outlined, a coordinate tap shows a ripple, and the screen edges are tinted while the phone is being controlled.
- **Thinking** (purple): between actions, with a timer. With Cox 0.2.76 or newer it shows another tool the run is using, such as "Running Bash".
- **Needs you** (amber, Cox 0.2.76+): the run waits for an approval, an answer or a secret. Tap the pill to open the conversation.
- **Your turn** (amber): the agent handed you the phone with a reason; press **Continue** when you are done.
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

- `node --test scripts/tests/` checks the MCP adapter (Linux hosts additionally test the abstract socket transport) and the screen text on a real Settings inspection from the emulator (`scripts/tests/fixtures/settings-inspect.json`).
- `./gradlew :app:testDebugUnitTest` covers the native framing, the Cox settings registration and the overlay's phase and stop rules (`ControlSessionTest`).
- The instrumented bridge check runs on a fresh emulator with a test-only APK ID. It turns the service off and on, launches apps (including system Settings), clicks twice from one snapshot, detects a changed node, types into an input, taps by coordinates (each read once right after the action, with the fixture updating 150 ms late), reports a launch the system does not keep in front, takes a screenshot, goes home, inspects every window, and checks the CoCode switch:
```sh
./gradlew :app:connectedDebugAndroidTest -Pcocode.testApplicationId=io.cocode.bridge.qa \
  -Pandroid.testInstrumentationRunnerArguments.runAndroidBridge=true \
  -Pandroid.testInstrumentationRunnerArguments.class=io.cocode.app.accessibility.AndroidBridgeDeviceTest,io.cocode.app.accessibility.BridgeOverlayDeviceTest,io.cocode.app.accessibility.PhoneToolsDeviceTest
```
`PhoneToolsDeviceTest` covers status with the service off and on, a settings page by intent, a custom URL scheme reaching the fixture, the share sheet, the clipboard, typing with submit and through the service keyboard into a field without ACTION_SET_TEXT, reading a 60-row list to its end, and a handoff (waiting, refused actions, Continue tapped on the overlay, Stop). Its evidence lands in `/data/local/tmp/bridge-qa/`.
`BridgeOverlayDeviceTest` checks the overlay on the same emulator: operating and thinking phases, no overlay window in `android_inspect`, a dark pill in the system screenshot but not in the agent's, an injected tap passing through the pill while a user tap expands it, no longer settling with the overlay than without, Cox link states, Stop (the stop line reaches the fake Cox and calls are refused until the run ends) and hiding while CoCode is in front. It keeps a screenshot of each state in `/data/local/tmp/overlay-qa/` on the emulator.
The test temporarily changes accessibility settings on the selected emulator and restores them at the end. Do not use it on a personal device.
