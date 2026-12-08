<p align="center">
  <img src="docs/icon/icon.png" alt="CoCode" width="112">
</p>

# CoCode

[中文](README.md)

**CoCode runs Cox locally on an Android phone.** CoCode installs and updates Cox and its Alpine environment. Install, update, remove and sign in to coding agents through Cox provider settings.

CoCode is derived from AndChamber (MIT) and runs **Cox** in an Alpine Linux environment under PRoot (no root). Local installation, updates, page authentication and model configuration are dedicated to Cox. OpenChamber installation and remote connections are retired. Cox retains the T3 Code protocol, so existing compatible server records continue to work.

- **Model center**: open Cox's model center from Home to configure service URLs, API keys, protocols, models and agent bindings. Cox starts automatically when needed and owns the saved configuration and secrets.
- **Provider settings**: manage agent installation, updates, removal and sign-in in Cox. The model center configures service URLs, API keys, protocols, models and bindings.
- **App update prompt**: checks this project's GitHub Releases on opening, including 0.x prereleases, and offers the download page. No automatic installation or task interruption.
- **Distinct icon**: a phone with a terminal prompt, not the AndChamber cube.
- No phone-control or browser-control tools.

Runtime errors are notified natively; agent notifications from the web UI are not implemented yet.

Android provides an [accessibility bridge](docs/android-accessibility-bridge.md): once you enable the service, on-device Cox agents can read the screen, take screenshots, tap, type and open apps; the MCP server registers itself. While an agent works, a status pill shows whether it is acting, thinking, waiting for you or done, with a Stop button. Every action returns the screen it led to, and several steps can run in one call, so agents need fewer round trips.

### Runtime composition

| Component | Version / source |
|---|---|
| Alpine Linux | 3.24.1 (pinned URL and SHA-256 per ABI) |
| Node.js | Alpine 24.x |
| Cox server | npm `@doublepi123/cox`, resolves latest on install, bundled fallback 0.1.96 (T3 Code protocol); node-pty rebuilt inside Alpine |
| Cox updates | npm package `@doublepi123/cox`; update checks are managed by CoCode |
| PRoot | locally built 5.1.107.98 |
| Ports | Cox 3773 (loopback only) |

### Shared projects (optional)

Enable **Shared projects** and grant Android storage access to map `/sdcard/CoCode/projects/` to `~/projects`. Restart Cox to apply changes. While sharing is on, the private workspace is at `~/projects-private`. Use it for projects that need symbolic links or executable permissions. Turning sharing off mounts the private workspace at `~/projects` and leaves the public project files in place.

Agent settings, credentials and sessions use the app's private home. On upgrade, CoCode restores any stashed Codex configuration and retires the old OpenCode private binds. The old public `opencode/`, `codex/` and `claude/` folders remain in place. Changes made only in those folders stay there, and the folders may still contain credentials or session history.

## Build

JDK 17, Android SDK (platform 35, build-tools 35, NDK 29.0.14206865) and Python 3.12+ are required.

```bash
export ANDROID_HOME=$HOME/Android/Sdk
python3 scripts/prepare_android_runtime_sources.py --output-dir build/runtime-sources
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

The version lives in `gradle.properties` as `cocode.versionName` / `cocode.versionCode`.

## Credits and license

- Derived from AndChamber, whose PRoot runtime pipeline and related code were ported from [AndCode](https://github.com/yuga-hashimoto/and-code) (MIT).
- Components downloaded at runtime keep their own licenses; see [NOTICE](NOTICE).

Released under the [MIT license](LICENSE).

See [Cox settings verification](docs/testing-cox-settings.md) for the boundary between CoCode's Cox lifecycle and Cox's provider management.
