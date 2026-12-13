# ShelfDroid / official audiobookshelf-mobile feature parity

WI-1496 t900 Task 5. Audited against the donor tree at
`G:\tools\ABS\claude-audiobookshelf-mobile-acquisition-handoff\reference\audiobookshelf-mobile`
(read-only reference; no code copied for this task) -- specifically
`pages/settings.vue`, `ios/App/Shared/models/DeviceSettings.swift`, and
`ios/App/Shared/models/PlayerSettings.swift` for the settings inventory, plus
this session's own player/downloads/Android-Auto/widget/Cast/deep-link work
(t700-t900) for the rest of the app surface.

Every row carries one of exactly three dispositions: `implemented`,
`not applicable`, or `deferred after v1`.

## Playback settings

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Jump back seconds | implemented | `mobile/src/settings/settingsTypes.ts` `jumpBackSeconds`, `SettingsPage.tsx` |
| Jump forward seconds | implemented | `jumpForwardSeconds`, `SettingsPage.tsx` |
| Default playback rate | implemented | `playbackRate`, `SettingsPage.tsx`; native `AbsAudioPlayerPlugin.setRate` already exists from t700 |
| Disable auto-rewind on resume | deferred after v1 | Not yet surfaced as a preference; no destination finding filed yet -- follow-up needed |
| Allow seeking on media controls (lock-screen/notification) | deferred after v1 | No destination finding filed yet -- follow-up needed |
| MP3 index seeking toggle | not applicable | ExoPlayer (native player, t700) handles MP3 seeking accuracy directly; the donor's toggle exists only for its own web-audio/AVPlayer seeking workaround |
| Bookshelf/alt grid view toggle | not applicable | ShelfDroid's `LibraryPage`/`LibrariesPage` ship one list-based layout; no skeuomorphic bookshelf view exists to toggle |
| Orientation lock | deferred after v1 | No destination finding filed yet -- follow-up needed |
| Haptic feedback level | deferred after v1 | No destination finding filed yet -- follow-up needed |
| Language / locale selection | not applicable | Single-locale (en) build; no i18n infrastructure in this stack yet |
| Chapter track toggle (iOS `PlayerSettings.chapterTrack`) | deferred after v1 | No destination finding filed yet -- follow-up needed |

## Sleep timer

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Sleep timer default duration | implemented | `sleepTimerDefaultMs`, `SettingsPage.tsx` (native `AbsAudioPlayerPlugin.setSleepTimer` already exists from t700) |
| Shake-to-reset sleep timer | implemented (commit 5a5b9281; device-unverified, t9100) | `sleepTimerShakeReset` / `sleepTimerActivityReset` toggles in `SettingsPage.tsx`, passed as `shakeReset`/`activityReset` to `AbsAudioPlayerPlugin.setSleepTimer`; native restarts the timer on shake or screen-on/unlock. Shake sensitivity is not configurable (fixed native threshold) |
| Auto sleep timer schedule (start/end time) | deferred after v1 | No destination finding filed yet -- follow-up needed |
| Sleep timer fade-out | implemented (commit 5a5b9281; device-unverified, t9100) | `sleepTimerFadeOut` toggle in `SettingsPage.tsx` -> `fadeOut` on `setSleepTimer`; native fades the volume over the last 30 s |
| Sleep timer reset vibration feedback | deferred after v1 | No destination finding filed yet -- follow-up needed |
| Sleep timer "almost done" chime | deferred after v1 | No destination finding filed yet -- follow-up needed |

## Downloads / data usage

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Wi-Fi-only downloads | implemented (device-unverified, t9100) | `wifiOnly`, `SettingsPage.tsx`; `DownloadProvider` pushes it to `AbsDownloader`, and `DownloadServiceHost.setWifiOnly` enforces it natively with a `ConnectivityManager` check |
| Enforcing `wifiOnly` at download-enqueue time | implemented | Enforced natively in `DownloadServiceHost` (not in the JS enqueue path), so queued/resumed downloads also respect it |
| Streaming-over-cellular restriction | not applicable | ShelfDroid always streams over whatever connection is active; the donor's separate `streamingUsingCellular` ask/always/never prompt has no ShelfDroid equivalent UI yet, and blocking playback on connection type is out of scope for this stack |
| Download destination: internal app storage | implemented | `downloadDestination: 'internal'`, `SettingsPage.tsx` |
| Download destination: SAF (choose folder) | implemented (WI-3940 t2200; on-device proof pending t9100) | `SettingsPage.tsx` runs `AbsFileSystemNative.chooseDownloadFolder()` and persists the tree URI as `MobileSettings.downloadFolderUri` (a cancelled/failed picker changes nothing); `DownloadProvider` passes it as `safFolderUri` on enqueue. `AbsDownloader`/`DownloadItemManager` stream into app-private staging, then `publishToSaf` copies audio, cover and ebook under the tree (`DocumentFileSafDestination`) and repoints the manifest at `content://` URIs. If the persisted permission is lost or the tree is unwritable at enqueue time, or the copy fails, the book stays in app storage and the user gets a dismissible notice. Known gaps: disk is doubled while a book is copied; `FolderScanner` assumes `content://` folders are intact, so a grant lost after download is not detected |
| Local storage usage display | implemented | `SettingsPage.tsx` sums `bytesDownloaded` across `complete` entries in the download queue; this is downloaded-audio-bytes only, not full on-disk usage (covers/manifests not measured) |
| Offline downloads (audio tracks) | implemented | t800 (`DownloadProvider`, `AbsDownloader.kt`) |
| Offline downloads: cover art | implemented | `AbsDownloader` `coverPath` -> `DownloadItemManager.fetchCover`; manifest `coverPath` |
| Offline downloads: ebook file | implemented (JVM-tested; on-device proof pending t9100) | `DownloadProvider` passes optional `ebookPath` (`/api/items/{id}/ebook`) only when the item has an ebook; `DownloadItemManager.fetchEbook` fetches it best-effort after the audio (failure never blocks registration), manifest `ebookPath`, deleted with the item. No in-app ebook reader exists, so there is no 'ebook downloaded' indicator yet |

## Connection / account management

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Single-server login/logout | implemented | `SettingsPage.tsx` Connection section (`useAuth().logout`), `auth/AuthProvider.tsx`/`auth/session.ts` |
| Multi-server / multi-account switching | not applicable | This stack's `SessionVault` (`native/secureSession.ts`) persists exactly one active session by design (t600) -- no multi-account concept exists anywhere in the auth layer to switch between |
| Log export | implemented (unit-tested; on-device share sheet unproven, t9100) | `SettingsPage.tsx` "Export logs" -> `logs/exportLogs.ts`: text file from the `logs/logBuffer.ts` ring buffer (300 entries, `localStorage`-persisted, tokens redacted; captures `console.warn`/`error`, uncaught errors, app events). In the Android app it goes to the native `AbsFileSystem.shareTextFile` (cache file via the manifest FileProvider, `ACTION_SEND` chooser), because Android System WebView supports neither `navigator.share({files})` nor blob-anchor downloads; a native failure shows "Could not export logs.". The browser dev preview keeps `navigator.share({files})`, else a blob download |

## Android Auto

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Browse tree (libraries/items) | implemented | t900 Task 1 (`BrowseTree.kt`, `MediaSessionPlaybackPreparer.kt`) |
| Connectable `MediaBrowserServiceCompat` host | implemented | WI-3940 t2400 (FND-00466): `PlayerNotificationService` extends `MediaBrowserServiceCompat`, exported with the `android.media.browse.MediaBrowserService` intent filter; `onGetRoot` allow-lists Android Auto/Automotive/System UI/Assistant (`BrowseAccess`, others get an empty root); `onLoadChildren`/`onSearch` serve `BrowseCatalog` off the main thread. JVM-tested (`BrowseTreeBrowserServiceTest`); on-device Auto/DHU proof is t9100 |
| Offline-first browse (Downloads without JS/network) | implemented | `OfflineBrowseRepository` reads the `DbManager` offline catalog; JS shelves merge in after it via `OfflineFirstBrowseRepository` |
| Continue Listening / Libraries shelves | implemented (JVM + vitest tested; on-device Auto/DHU proof is t9100) | WI-3940 t2450: once signed in, `PlayerProvider` builds the shelves (`player/autoBrowse.ts` `buildAutoBrowseShelves`: book libraries only, first 100 books by title each, Continue Listening de-duplicated across libraries) and pushes them through `AbsAudioPlayer.setBrowseShelves`, which parses them into `ShelfBrowseRepository` and calls `setBrowseRepository` (held until the service binds). Pushed once per sign-in: a book started later does not move into Continue Listening until the next sign-in or app start; podcast libraries are not listed |
| Play from a browse tap / voice search | implemented (JVM + vitest tested; on-device proof is t9100) | WI-3940 t2450: `AbsAudioPlayer` installs `PlayRequestForwarder` as the service's `playbackRequestListener`; a resolved play-from-id/search becomes a retained `playRequested` plugin event, and `PlayerProvider` runs the ordinary `play(itemId)` (downloaded copy first, else a server session) or resumes the book already loaded. Needs the app's WebView alive: a tap from Auto with the app process cold is not played (no headless JS) |
| Browse-grouping limit / series sequence order preferences | deferred after v1 | Depends on the above; no destination finding filed yet |

## Chromecast

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Cast handoff (single audio track) | implemented, device-unverified | t900 Task 3 (`castHandoff.ts`, `CastManager.kt`/`CastPlayer.kt`/`CastTimeline.kt`); WI-3940 t2500 added the native `plugins/CastPlugin.kt` (`@CapacitorPlugin(name = "Cast")`, registered in `MainActivity.kt`) -- before it every Cast bridge call rejected on device. `load` opens the system device picker when no Cast session exists. On-device proof: WI-3940 t9100 |
| Multi-track cast sessions | implemented, device-unverified | WI-3940 t2500 (FND-00467): ordered `tracks` queue (`buildCastSource`), whole-book <-> queue-item mapping in `CastTimeline.kt`, disconnect resumes native at the last whole-book position (`CastPositionTracker`). On-device proof: WI-3940 t9100 |
| Casting offline-downloaded items | not supported (by design) | The receiver cannot read on-device files; `usePlayer().canCast()` is false for offline playback so a Cast control is hidden, not failing |
| Cast button in the player UI | implemented, device-unverified | WI-3940 t2550: `player/CastButton.tsx` on the PlayerPage speed/sleep row calls `connectCast()` (opens the device picker) and, while casting, `disconnectCast()`. Shown only when `Cast.isAvailable()` (`player/useCastAvailable.ts`; false on web, where the plugin is unregistered) AND `usePlayer().canCast()` (streamed session; false for offline downloads). It re-reads `isCasting()` after its own tap and on the plugin's `disconnected` event, so a receiver-side disconnect flips it back to "Cast". Not on the mini-player banner. On-device proof: WI-3940 t9100 |

## Home screen

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Home-screen player widget | implemented | t900 Task 2 (`MediaPlayerWidget.kt`). WI-3940 t2450: the buttons broadcast to the non-exported `MediaPlayerWidget` receiver, which hands the command to the bound service (`runWidgetCommand`), so the exported `PlayerNotificationService` no longer accepts widget commands from other apps |

## Deep links / intents

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Verified HTTPS App Links (`books.example.com/library/...`) | implemented | t900 Task 4 (`deepLinks.ts`, `AndroidManifest.xml`, `deploy/acquisition/assetlinks.json.example`) |
| Custom `shelfdroid://` scheme links | implemented | t900 Task 4 |
| Queueing links until authentication is restored | implemented | t900 Task 4 (`App.tsx` `DeepLinkListener`) |
| On-device deep-link-opening verification | deferred after v1 | No physical device/emulator available this session (same standing constraint as t650) -- unverified by design, not a code gap |

## UI theme

| Feature | Status | Notes / destination |
| --- | --- | --- |
| Theme selection (dark/light/black) | implemented | `theme`, `SettingsPage.tsx`, `theme/applyTheme.ts` -- `SettingsProvider` sets `theme-dark\|light\|black` (from `theme/themes.css`) on `<html>`; the persisted theme is applied synchronously at module import (before first paint) and re-applied after settings hydrate. Unit-tested; visual check on device is t9100 |
