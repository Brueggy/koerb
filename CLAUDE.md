# Körb — notes for Claude sessions

Read `PLAN.md` first: decisions, data sources, phases, and which model does which phase.

## Build & test

```bash
./gradlew :shared:testAndroidHostTest   # shared unit tests (JVM)
./gradlew :androidApp:lintDebug         # must stay at 0 errors
./gradlew :androidApp:assembleDebug     # APK -> androidApp/build/outputs/apk/debug/
./gradlew :androidApp:assembleRelease   # the one to publish: shrunk by R8, same signing key
```

- JDK 17. `ANDROID_HOME` points to the Homebrew command-line tools; AGP downloads missing SDK platforms itself.
- compileSdk is 37.2 (`compileSdk { version = release(37) { minorApiLevel = 2 } }`), because Compose Material 3 1.5 requires it. targetSdk is 36 on purpose until the app has run on a phone.
- If dependency downloads fail with DNS errors ("nodename nor servname"), a long-running Gradle daemon is holding a stale lookup: retry with `--no-daemon`.
- If Kotlin's incremental compiler crashes ("FqNames can't be derived from DirtyData"), add `-Pkotlin.incremental=false`. Old test results stay behind after such a crash, so look at their date.
- `HeissePreiseLiveArchiveTest` runs only with `KOERB_HP_ARCHIVE=/path/latest-canonical.tar.gz` (download it with `gh release download --repo falknerdominik/heisse-preise-data --pattern latest-canonical.tar.gz`, 17.7 MB). It checks the import against the real archive.
- Releases are the shrunk release build (since 0.5.1). R8 problems show up only there, so try that APK on the phone before publishing. It isn't debuggable: `run-as` (reading or restoring the app's data) works only with the debug build. Both have the same key, so one installs over the other.
- After a release, set `KOERB_VERSION` (and `KOERB_MB`) in `build.py` of the public repo `Brueggy/jonasbrueckner.eu`, run it and push: jonasbrueckner.eu/koerb links to one exact APK, because all releases are pre-releases and GitHub's `releases/latest` finds none.
- The app looks for new versions itself (`update/UpdateChecker.kt`): it reads the release list on GitHub and sends the user to jonasbrueckner.eu/koerb. So a release needs a tag like `v0.6.0`, an APK without "debug" in its name, and a section "### Auf Deutsch" with up to 3 short points, which the notice shows. Update the website right after the release, because the notice leads there.
- iOS targets are declared but need Xcode, which isn't installed yet (Phase 6). Don't run iOS tasks.

## Layout

- `shared/` (Kotlin Multiplatform, `at.koerb`): `model/`, `sources/` (one adapter per chain), `data/` (Room KMP), `alerts/`, `refresh/`, `sales/` (followed brands and stores), `scan/`, `receipt/` (prices from photos), `update/` (new versions), `ui/` (Compose Multiplatform).
- `androidApp/` (`at.koerb.android`): Activity, the 07:15 alarm → WorkManager → notification, the barcode scanner (Google code scanner) and `PhotoReader` (camera, ML Kit text recognition).
- Stack: AGP 9 with the `com.android.kotlin.multiplatform.library` plugin (`kotlin { android { } }`, not `androidTarget`). The app module uses AGP's built-in Kotlin, so don't add `kotlin-android`.

## Rules

- Keep business logic in `shared/commonMain` and pure, so it can be unit-tested. Platform code only schedules, notifies and scans.
- Prices are `Cents` (Long). Never use floating point for money.
- Only prices a shop itself has named: none typed in, none estimated. A price from a photo can only be confirmed or rejected.
- Only prices from Austria, never from another country's shops, sites or receipts, not even as a hint: Austria is more expensive.
- Chain adapters parse defensively with the JSON helpers in `sources/Http.kt`. Every adapter gets a fixture test. Replace guessed fixtures with captured live JSON when you verify an endpoint.
- Be polite to the shops: honest User-Agent, `PoliteGate` (≥1 s between requests per chain), `CachedSource` around every adapter (reuses searches for 10 minutes, pauses after 401/403/429), and fetch only what's needed. Pictures go through `createImageClient` only.
- State that must survive a tab change, rotation or the back gesture belongs in `ui/ScreenModels.kt`, not in `remember`.
- Look: `Theme.kt` (colours, text sizes), `Parts.kt` (shared pieces) and `Icons.kt` (own line icons, no emoji). Lists between thin lines instead of cards. Yellow only marks offers and the cheapest basket, like a shelf label. Say each thing once.
- UI text is German. Code and comments are English.
