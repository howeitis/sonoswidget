# CLAUDE.md — Sonos Widget

## Project Overview

Android home screen widget for controlling Sonos speakers. Built with **Jetpack Glance** (widget UI), manual DI (`AppContainer`), and local **UPnP/SOAP** control over port 1400. Supports cloud fallback via Sonos OAuth API.

**Package:** `com.sycamorecreek.sonoswidget`
**SDK:** compileSdk 36, minSdk 35, targetSdk 36 (Android 16)
**Kotlin:** built into AGP 9.4, JVM target 17

## Build

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

This is the release gate, and it is what CI runs. The Gradle daemon is pinned to
Eclipse Temurin 21 by `gradle/gradle-daemon-jvm.properties` and provisioned
automatically on a clean machine — criteria take precedence over `JAVA_HOME`, so
do not set one; only a wrapper-supported Java is needed to launch the wrapper.
Emitted bytecode stays at Java 17: the daemon JVM and the compile target are
separate settings.

APK output: `app/build/outputs/apk/debug/app-debug.apk`

## Architecture

### Layers

```
widget/          UI layer (Glance composables, state model, actions)
service/         Bridge layer (polling, state mapping, album art, theme)
data/            Repository (single source of truth, connection management,
                 widget state publication)
sonos/local/     UPnP/SOAP transport (SSDP, mDNS, SOAP client)
sonos/cloud/     Sonos Cloud REST API (OAuth, cloud controller)
app/             Entry point (Application, CompanionActivity)
```

### Key Files

| File | Purpose |
|------|---------|
| `AppContainer.kt` | Manual DI graph: shared OkHttp clients, storage, local/cloud controllers, `SonosGenaSubscriber`, and `SonosRepository`. |
| `SonosRepository.kt` | Thin facade coordinating commands, optimistic state, and `SonosDiscoveryEngine`, `SonosPollCoordinator`, `ArtworkPipeline`, and `GroupingCoordinator` behind JVM-testable seams (`SonosTransportSeam.kt`). |
| `WidgetStatePublisher.kt` | The only path that publishes visible state. Serializes writes, merges narrow field patches, enforces revision and ownership rules. |
| `WidgetStateRevisionPolicy.kt` | Per-field revision ledger backing the publisher: snapshots, ownership claims, staleness checks. |
| `WidgetLayoutPolicy.kt` | Size-bucket thresholds and `bucketFor()`, shared by the widget and its tests. |
| `WidgetPresentationModel.kt` | Pure presentation helper deriving widget titles, subtitles, and control disabled state across all 3 layouts. |
| `IdleActionsPolicy.kt` | When the idle shortcuts ("Find playing", quick-play favorites) show, shared by all three layouts. |
| `QuickPlayPolicy.kt` | Resolves the user's two pinned quick-play Sonos Favorites (id + title, never id alone). |
| `PlayingRoomPolicy.kt` | Which room an explicit "Find playing" scan may switch to — only a PLAYING/TRANSITIONING one. |
| `SonosControlActions.kt` | SOAP action builders delegating XML response/DIDL/zone parsing to `SonosXmlParser`. |
| `SonosXmlParser.kt` | Streaming SAX XML parser for SOAP envelopes, DIDL-Lite, queue/favorites, and zone group topology (handles surround `<Satellite>` tags and numeric entities). |
| `SonosGenaSubscriber.kt` | UPnP GENA event subscriber (`AVTransport`, `RenderingControl`, `GroupRenderingControl`, `ZoneGroupTopology`) with ephemeral local TCP callback listener and automatic fallback if inbound LAN events are blocked. |
| `SonosSoapClient.kt` | Low-level HTTP POST of SOAP envelopes to speakers on port 1400. |
| `TokenStore.kt` | Android Keystore AES-256-GCM encrypted storage for Sonos OAuth tokens (no `security-crypto` dependency). |
| `PlaybackService.kt` | Foreground service driving GENA-assisted adaptive polling (`PollIntervalPolicy`) with screen-on/off gating. |
| `CompanionViewModel.kt` | ViewModel + `CompanionScreens.kt` driving the Compose settings companion app. |
| `WidgetStateStore.kt` | Serializes `SonosWidgetState` to JSON and pushes to Glance preferences. |
| `WidgetStateMapper.kt` | Pure functions mapping SOAP responses to widget domain model. |
| `SonosWidget.kt` | Glance widget class. Responsive size mode with 3 buckets (Mini/Compact/Full). |
| `ExpandedLayout.kt` | Full 6x5 layout: album art, controls, volume, speakers, queue. |
| `CompactLayout.kt` | Compact 4x2 layout: small art, track info, basic controls. |
| `MiniLayout.kt` | Mini ~240x80 layout (lock screen): art thumbnail, title/artist, play + next. |
| `WidgetTheme.kt` | "Glass on art" design tokens: white-alpha text/surfaces, palette accent resolution. |
| `GlassComponents.kt` | Shared Glance building blocks: `ImmersiveSurface`, icon buttons, chips, section headers. |
| `WidgetBackgroundRenderer.kt` | Renders the blurred/dimmed album-art widget background (plus palette-gradient fallback), cached to disk like album art. |
| `AlbumArtLoader.kt` | Downloads album art via Coil, caches to internal storage as WebP. |
| `SonosWidgetState.kt` | Data classes for widget state (`SonosWidgetState`, `Track`, `Zone`, `QueueItem`, `PendingWidgetOperation`, etc.). |
| `WidgetActions.kt` | Glance `ActionCallback` implementations for play/pause, skip, volume, grouping, etc. |

### Connection Flow

```
discoverAndConnect()
  ├─ trySavedSpeaker()       Unicast probe of last-known IP (fast path; immune to multicast flakiness)
  ├─ tryLocalDiscovery()     SSDP + mDNS → findBestCoordinator() → pick PLAYING speaker
  ├─ tryManualIps()          User-configured IPs → coordinator redirect
  └─ tryCloudFallback()      Sonos Cloud REST API (OAuth required)
```

**Reconnect invariants:** transient local failures must NOT clear the saved speaker or cached album art — both power instant reconnection (`trySavedSpeaker`) and the widget's "keep showing the last track while reconnecting" behavior. Every `pushDisconnectedState()` arms `WifiReconnectWorker` (one-shot WorkManager job with an UNMETERED network constraint) so Wi-Fi reattachment itself triggers reconnection even after the polling service tears down.

### Polling Loop (PlaybackService)

```
pollOnce() → repository.pollAndUpdate() → pollLocal() or pollCloud()
  UPnP GENA push (LAN, screen-on): instant wake on speaker state/volume/group change
  Standard intervals: PLAYING=2s, PAUSED=4s, STOPPED=15s, SCREEN_OFF=60s
  GENA-confirmed intervals: PLAYING=6s, PAUSED=30s, STOPPED=30s, SCREEN_OFF=60s
  DISCONNECTED: exponential 30s → capped at 60s on Wi-Fi, 300s off Wi-Fi
  STOPPED re-scan: After 30s STOPPED, probes all coordinators for a PLAYING one
  Idle teardown (5 min) → WidgetRefreshWorker (15 min periodic)
                        + WifiReconnectWorker (fires when Wi-Fi returns)
```

### Widget Size Buckets

```
MINI_SIZE  = 240×80dp   → MiniLayout (lock screen)
HALF_SIZE  = 320×180dp  → CompactLayout (4x2)
FULL_SIZE  = 400×340dp  → ExpandedLayout (fits default 6x5 ~422×349dp)
```

Android widget dp formula: `(cellCount × 73) - 16`. A 6x5 grid ≈ 422×349dp.

## Sonos Protocol Notes

- **SOAP over HTTP** on port 1400 (cleartext, allowed via `network_security_config.xml`)
- **Services:** AVTransport (playback), RenderingControl (volume), ContentDirectory (queue), ZoneGroupTopology (speakers)
- **Zone Groups:** XML from `GetZoneGroupState`. Each group has a `Coordinator` UUID. Only coordinators accept AVTransport commands; satellites return HTTP 500.
- **Surround sound:** `<ZoneGroupMember>` tags can contain `<Satellite>` children (non-self-closing), handled by `SonosXmlParser` (SAX).
- **Album art:** Relative URLs like `/getaa?s=1&u=...` resolved against `http://{speakerIp}:1400/`
- **DIDL-Lite:** Track metadata is double-XML-encoded inside SOAP responses. `SonosXmlParser` handles SOAP decoding + DIDL SAX parsing + named/numeric entity decoding (`&amp;`, `&#39;`, `&#x27;`).

## State Persistence

Widget state flows: `SonosRepository` → `WidgetStateMapper` → `WidgetStatePublisher` →
`WidgetStateStore.pushState()` → Glance `updateAppWidgetState()` → `SonosWidget.provideContent()`.

**Critical:** Glance's `updateAppWidgetState` lambda receives `MutablePreferences` that must be modified **in-place**. Do NOT call `.toMutablePreferences()` — that creates a discarded copy.

### Publication rules (`WidgetStatePublisher`)

Every visible write goes through this one path; do not assign widget state
anywhere else. It exists because a poll can take longer than a tap, and the
naive fix — republishing the poll's own snapshot — silently undoes newer intent.

- **Serialized.** The StateFlow update and the Glance write happen under one
  lock, so two widget instances cannot receive the same writes in opposite
  orders. The sink runs while the lock is held and must not call back in.
- **Field revisions.** A caller snapshots before slow work and may write only
  fields nobody changed since. `publishPoll` drops the rest rather than
  publishing them.
- **Operation ownership.** An optimistic command claims its fields; its failure
  may roll back only while it still owns them, so an older failure cannot undo a
  newer success.
- **Narrow patches.** Enrichment (queue, favorites, artwork) merges into the
  *current* state by field, never by republishing an older whole state.
- **Pending operations are exempt from polling.** They are the app's own
  in-flight requests, which no speaker response reports or cancels. Only an
  operation's own completion or failure retires it.

### Pending operations across process death

`WidgetStateStore.serialize` stamps each state with a per-process session id, and
the widget renders through `deserializeForDisplay`, which keeps pending
operations only when they came from the running process. A request lives in the
memory of the process that started it: once that process is gone it can never
complete, fail or be cancelled, and rendering it as in-flight would leave
"Switching room" on screen until the next poll — after an idle teardown, up to
fifteen minutes. Use `deserialize` for round-trip fidelity (tests, fixtures) and
`deserializeForDisplay` for anything the user sees.

## Common Pitfalls

1. **Glance Column limit:** Max 10 direct children. Use nested `Column` wrappers to group sections.
2. **SOAP to satellites:** AVTransport commands (GetTransportInfo, Play, Pause) fail with HTTP 500 on satellite/surround speakers. Always route through the group coordinator.
3. **Zone group XML:** `<ZoneGroupMember>` can be either self-closing (`/>`) or contain nested `<Satellite>` children for surround sound setups; `SonosXmlParser` parses them via SAX.
4. **Album art URLs:** Double-encoded XML entities in DIDL-Lite (`&amp;amp;` after SOAP + DIDL decoding). `SonosXmlParser.decodeXmlEntities()` handles named and numeric XML entities.
5. **Widget size thresholds:** Must match real Android dp dimensions, not desired pixel sizes. Use the formula `(cells × 73) - 16`.
6. **Publishing widget state:** Never assign `_widgetState.value` or call
   `WidgetStateStore.pushState` directly. Both belong to `WidgetStatePublisher`;
   routing around it is how `pollCloud` ended up able to overwrite newer user
   intent and erase in-flight requests. Publish a poll result with
   `pushPollState(state, snapshot)` taken *before* the network call, an
   optimistic command with a claimed ownership, and enrichment with the narrowest
   field set that carries it.
7. **Testing anything stateful:** `SonosRepository` and its coordinators (`SonosDiscoveryEngine`, `SonosPollCoordinator`, `ArtworkPipeline`, `GroupingCoordinator`) run in plain JVM unit tests via the internal seams in `SonosTransportSeam.kt`; `TokenStore` runs via `TokenCipher`/`TokenBlobStore`; `SonosGenaSubscriber` runs against `MockWebServer` + loopback sockets. Keep new logic behind pure seams — there is no Robolectric or instrumentation suite in this project.
8. **Immersive theme invariants:** The widget background is always dark (blurred art under a scrim, or a dark gradient fallback), so all foreground styling must use `WidgetTheme` white-alpha tokens — never raw palette colors, which carry no contrast guarantee. The palette accent (`WidgetTheme.accent()`) is reserved for active states (shuffle/repeat on, grouped chips). `WidgetBackgroundRenderer.renderAndCache` is keyed by art URL and called from `SonosRepository` next to palette extraction; clear it wherever `AlbumArtLoader` caches are cleared.

## Dependencies (Key)

- Build: AGP 9.4.0 (built-in Kotlin), Gradle 9.6.0, Compose compiler 2.3.21
- Glance 1.2.0, OkHttp 4.12.0, Lifecycle ViewModel 2.10.0
- Coil 2.7.0, Coroutines 1.11.0, DataStore 1.3.0, WorkManager 2.12.0
- Tests: JUnit 4.13.2, `org.json`, and `kotlinx-coroutines-core` for the
  publication-ordering tests
- There is no Retrofit or kotlinx.serialization here: both the local SOAP
  transport and the cloud REST client use raw OkHttp with `org.json`
- Full list in `gradle/libs.versions.toml`

## OAuth Setup

Sonos Cloud API needs only the public client id in `local.properties`:
```properties
SONOS_CLIENT_ID=your_client_id
```
The client secret never ships in the APK. Token exchange and refresh go through
`https://sycamorecreekconsulting.com/api/sonos/token` (sycamore-creek repo,
`api/sonos/token.js`), which adds the secret from the Vercel environment
variables `SONOS_CLIENT_ID` and `SONOS_CLIENT_SECRET`. Do not reintroduce a
`SONOS_CLIENT_SECRET` BuildConfig field.

Redirect URI (registered with Sonos, verified App Link): `https://sycamorecreekconsulting.com/callback`
