# Aura architecture

How Aura is wired, and the invariants that keep it working on a TV. The
[README](../README.md) is the feature tour; this file is for people changing the code.

**Stack:** Kotlin 2.x · Compose TV + Material 3 (Expressive motion, HCT colour) ·
AndroidX Media3 · Retrofit + OkHttp + kotlinx.serialization · Room · Coil.
`minSdk 26`, `targetSdk 35`, `compileSdk 37.1`. Modules: `:app`, plus `:baselineprofile`,
which generates the app's baseline profile. No DI framework; every dependency version
lives in `gradle/libs.versions.toml`.

## At a glance

```mermaid
flowchart LR
    subgraph UI["ui/ (Compose TV)"]
        Screens["Screens + ViewModels"]
        Shell["AppRoot · NavigationRail · overlays"]
        PC["PlayerConnection"]
    end
    subgraph Data["data/"]
        SQ["SourceQueries"]
        MS["MusicSource → JellyfinSource"]
        Repo["MediaRepository · LibraryFilter"]
        Cache["LibraryCache · AtmosCatalog · LibraryIndex (Room)"]
    end
    subgraph Play["playback/ + player/controller/"]
        Ctrl["PlaybackController · QueueRegistry"]
        Svc["PlaybackService (ExoPlayer)"]
    end
    Mirror["remote/MirrorServer :8099"]
    JF[("Jellyfin")]
    AVR[["TV / AVR (bitstream)"]]

    Screens --> SQ --> MS --> Repo --> JF
    Repo <--> Cache
    Screens --> PC --> Ctrl --> Svc
    Svc -- "direct play" --> JF
    Svc --> AVR
    Svc <-. "websocket: Play On" .-> JF
    Mirror <--> PC
    Mirror <--> Shell
```

**Contents:** [Layers](#layers) · [Composition root](#composition-root) ·
[Library-source seam](#the-library-source-seam) · [Navigation](#navigation-contract) ·
[Motion and transitions](#motion-and-transitions) · [Playback](#playback-pipeline) ·
[Remote control](#remote-control) · [Screen state](#screen-state-and-errors) ·
[Design tokens](#design-tokens) · [Theming](#theming) · [Data and caching](#data-and-caching) ·
[Accounts](#accounts-and-sign-in) · [Android TV integration](#android-tv-integration) ·
[Lyrics, search, discovery](#lyrics-search-discovery) · [Guardrails](#guardrails) ·
[Rules](#rules-that-keep-it-working)

## Layers

```
AuraApp              Application: builds the container, owns the Coil image loader
MainActivity         the only Activity: starts/binds the mirror link, intercepts BACK,
                     defers debug deep links
di/                  AppContainer — the composition root
data/                Jellyfin I/O, caching, preferences, the library source seam
model/               immutable media models used by the UI and player
playback/            MediaSessionService (ExoPlayer) + the Jellyfin websocket
player/controller/   the pieces PlayerConnection coordinates
remote/              the LAN mirror link server and its pairing prompt
search/              Android TV global search provider
tvchannel/           Android TV Home-screen preview channel
ui/                  Compose screens
  nav/               destinations, the back stack, the navigation interface
  shell/             side navigation rail and wiring for mirror, debug and session exit
  common/            shared components, overlays, focus helpers, error pane
  theme/             default and artwork colour schemes, design tokens
util/                AuraLog — the log tag contract
```

### File map

```
AuraApp.kt          builds AppContainer; ImageLoaderFactory (RGB_565, no crossfade)
MainActivity.kt     MirrorServer.start()/bind(), BACK interception, debug-link hand-off

di/AppContainer.kt  Room/CacheDisk; Prefs -> LibraryCache -> AtmosFilter -> MirrorServer
                    -> JellyfinClient -> MediaRepository

data/               JellyfinApi, JellyfinClient (OkHttp + shared Json, one Retrofit per
                    server URL), JellyfinModels (@Serializable DTOs), AuthStore (session +
                    last server, separate keys), Prefs (aura_prefs), LibraryFilter (query
                    construction + hidden-library rules), CacheDatabase (Room), LibraryCache
                    (24h TTL + refresh stamps), PagedLibrary, AtmosCatalog, AtmosBrowse,
                    AtmosFilter, Favorites, LibraryIndex + LibraryIndexSync (opt-in local library),
                    Mixes, LyricsStore, Lrclib, DeviceNames, MediaRepository (main-safe
                    browse facade), MusicSource + JellyfinSource (the backend seam),
                    SourceQueries (the browse path screens use)

model/              MediaItem, Track, Album, Artist, Playlist, Genre, Artwork, MediaPage

playback/           PlaybackService (ExoPlayer, AuthDataSourceFactory, PlaybackReporter),
                    PlaybackRemote (capabilities + websocket commands),
                    PausedAudioOutput (releases a paused passthrough AudioTrack),
                    AudioTap + SpectrumAnalyzer (read-only PCM for the visualizer),
                    TrackWaveforms (decoded track shapes, disk cache),
                    VolumeNormalizer (optional loudness gain, PCM output only)

player/controller/  PlaybackController (MediaController, listeners, PlaybackAnchor clock),
                    QueueRegistry (in-process item registry + queue snapshot),
                    QueueItemLoader, ResumePolicy, AutoplayPolicy, SleepTimer

search/             AuraSearchProvider (system search over the active session)
tvchannel/          HomeChannelPublisher ("Aura — Recent & Atmos" preview channel)

remote/             MirrorServer (HTTP server on :8099, state/navigate/control/input/pair),
                    MirrorPairingDialog (the on-TV allow prompt)

ui/AppRoot.kt       auth gate, destination host over NavState, side rail, overlay hosts
ui/nav/             Destinations.kt (Screen + ScreenMeta + NavSpec), NavActions.kt
                    (NavActions interface, NavState back stack)
ui/shell/           NavigationRail.kt, MirrorWiring.kt, DebugWiring.kt, SessionActions.kt
ui/player/          PlayerConnection.kt — the facade screens talk to
ui/home|library|genres|collection|search|nowplaying|queue|playlist|login|settings/
                    screens; each heavy screen has a paired *ViewModel.kt
ui/common/          Components, PillsAndBadges, FocusSupport, ContextMenu(s), ConfirmDialog,
                    FitText, BioDialog, ErrorPane, NavRequests, SharedArtwork,
                    ConnectedActions, AuraLoadingIndicator, MotionArtwork/MotionWindow,
                    UiText (text a ViewModel hands to the UI)
ui/visualizer/      Visualizer (reusable live styles), VisualizerMotion (ballistics)
ui/screensaver/     MusicDreamService (system screensaver), IdleScreensaver (the same over
                    the app), ScreensaverScreen (what both draw)
ui/theme/           Theme (static scheme), Dynamic (artwork seed), DynamicScheme (HCT),
                    Tokens (incl. AuraMotion)
ui/AppIntents.kt    parses SEARCH and VIEW intents (aura://item, search results)
ui/DebugNav.kt      debug-build deep-link channel (FLAG_DEBUGGABLE only)
```

## Composition root

`AuraApp.onCreate` constructs `AppContainer`. The container creates Room's `CacheDatabase`
and its `CacheDisk` adapter, then wires the long-lived stores in dependency order:

1. `Prefs` — file-backed settings; everything else reads it.
2. `LibraryCache` — memory and Room-backed TTL cache whose keys carry the library selection
   `Prefs` owns. `AtmosCatalog` also uses the disk adapter.
3. `AtmosFilter` — mirrors `Prefs.atmosOnly` as Compose state; `HomeLayouts` mirrors the
   Home layout as a `StateFlow`.
4. `MirrorServer` — device name + stored pairing token (needs the application context).
5. `JellyfinClient` — session store + Retrofit; needs readable prefs.
6. `LibraryIndex` and `MediaRepository` — the opt-in local library and the main-safe facade
   over the browse layer, both over the client.
7. `JellyfinSource` — the `MusicSource` this build targets, over the client and the
   repository; installed into `MusicSources` right after construction.

`AuraApp.jellyfin` remains as a property that forwards to the container, so screens that
still take `app: AuraApp` compile unchanged. Screens and state holders reach browse data
through `SourceQueries`, not through the repository or `LibraryFilter` directly, so which
backend they are reading stays the container's single decision.

## The library-source seam

Screens and their state holders do not talk to a server. They talk to a `MusicSource`
(`data/MusicSource.kt`), and `SourceQueries` (`data/SourceQueries.kt`) is the only browse
path into it.

The interface is the browse/query surface `MediaRepository` already exposes, plus the one
streaming concern the player has: `streamUri` for the direct-play URL, and `streamTarget`
for that URL together with the headers the request must carry. It is deliberately not a
mirror of the server API — an implementation is a thin adapter over whatever it wraps, and
does not re-derive the caching, filtering or paging rules `MediaRepository` owns.

`JellyfinSource` is today's only implementation: most browse calls forward to
`MediaRepository`, and streaming keeps the two rules the player already relied on
(direct-play URL, `Authorization` header resolved per request from the current
session). `AppContainer` calls `di/BackendFactory.create`, which currently always constructs
`JellyfinSource`; `BuildConfig.MUSIC_SOURCE` defaults to `jellyfin` and is logged, but
changing that field alone does not select a different implementation. `MusicSources.install`
publishes the same instance for call sites outside the graph (the queue builder and playback
service). A new backend needs factory wiring and capability implementations, not
backend-specific browse logic in screens, ViewModels or queue builders.

Unsupported capabilities return empty/null defaults. `SourceQueries.items` returns an empty
`MediaPage` when no source is installed, and `atmosAlbumIds` returns an empty set.
Actual request failures can propagate to the screen state holder and its error pane;
they are not universally swallowed by the source seam.

Album-artist listings now use `SourceQueries.artists` / `MusicSource.artists`, and A–Z
jumps carry `nameStartsWithOrGreater` through `ItemsQuery`.

The source also exposes optional bios, timed lyrics, play history, motion artwork and
catalog import capabilities. Jellyfin supplies bios (HTML stripped from Overview), timed
lyrics and history; it does **not** serve motion artwork or catalog imports. The motion
renderer and its decoder budget are infrastructure, not an animated-cover feature for
the current Jellyfin build. Source caches for bios and lyrics clear on manual refresh;
missing server lyrics are not cached as permanent failures.

### UI model boundary

`data/JellyfinModels.kt` defines the server DTOs; `data/DomainMapping.kt` converts
`JellyfinItem` at the data boundary. `SourceQueries` returns immutable models from
`model/`, including typed `MediaPage` values for browse results. Screens, ViewModels
and navigation use `Track`, `Album`, `Artist`, `Playlist` and `Genre` rather than
reading Jellyfin fields directly. Their list values are not mutated after construction.
Artwork is a backend reference; the data layer resolves it to a URL.

## Navigation contract

`ui/nav/Destinations.kt` holds the single source of truth. Every destination is a case of an
`internal sealed interface Screen`, and every string the app needs about a destination —
saveable-state key prefix, remote vocabulary, debug alias, mirror route, library kind, tab
label, "wraps an item" — lives in its `ScreenMeta` case. `NavSpec` exposes the lookups
(`key`, `mirrorPublish`, `fromMirrorRoute`, `fromDebugScreen`, `isRootRoute`, `takesItem`).

Consequences that are easy to break:

- The three former copies of the string→screen mapping (mirror nav, debug deep links,
  `Screen.key()`) are one table. Adding a screen means adding a `ScreenMeta` entry, not
  three `when` arms.
- Saveable-state keys stay **byte-identical** to the pre-refactor format (`home`, `albums`,
  `col:<id>`, `artist:<id>`, `genre:<name>`); focus restore depends on them.
- `ui/nav/NavActions.kt` defines `NavActions` (back, tab, search, settings, now playing,
  queue, genres, genre, collection, artist) and `NavState`, which owns the stack,
  `pendingFocus` (set on push so a new screen claims focus) and `focusTick` (bumped on pop
  so the revealed screen pulls focus back into content). Screens receive individual
  callbacks from `AppRoot`; nothing navigates by calling a global.
- The stack is a `SnapshotStateList<StackEntry>` hosted by `NavDisplay`. Each `StackEntry`
  carries a monotonic id, so pushing the same album twice (A → Artist → A) yields distinct
  NavDisplay entries instead of a key collision. Stack replacements are atomic
  (`Snapshot.withMutableSnapshot`) and `resetToHome` is a no-op when already on Home.
- A fresh stack starts on `Prefs.startScreen` (Home by default), resolved by
  `NavSpec.startScreen`. A restored stack wins. Any start screen other than Home sets
  `pendingFocus`, so its content claims focus once loaded.
- Scoping is deliberate: rail tab roots (Home, Library kinds, Liked, Playlists, Genres,
  Search, Settings) stay **session-scoped** (`sessionOwner` + a `SaveableStateHolder`) so
  switching tabs keeps their ViewModels, scroll and focus. Pushed destinations
  (Collection, Artist, Genre, Queue, NowPlaying) get a **per-entry** ViewModel store and
  saveable state from `rememberViewModelStoreNavEntryDecorator` /
  `rememberSaveableStateHolderNavEntryDecorator`, cleared when the entry is popped.
- The stack survives process death: `rememberNavState` is backed by
  `rememberNavBackStack`, and `Screen` subtypes are `@Serializable` with a serializable
  `StackEntry` key. Item screens persist only **id + name + kind** (the full
  `CollectionItem`/`Artist` is `@Transient`), because a deep stack of full items risks
  `TransactionTooLargeException`; the destination ViewModel re-hydrates the rest. Call
  `rememberNavState` inside AppRoot's recreation-stable session key
  (`SessionKey(serverUrl, userId)`), not an in-memory counter: the active profile restores
  its stack after process death, while a switch to another profile starts fresh.

`ui/AppRoot.kt` is the shell: auth gate, the destination host, the side navigation rail
and the overlay hosts. `NavigationRail.kt` replaces the top bar: it expands when focused,
offers root destinations, Search and Now Playing, and shows the current track when one
is available. It is hidden on Now Playing only; it stays pinned while overlays are up
(their focus traps keep D-pad focus inside the overlay).
The non-screen wiring sits beside it in
`ui/shell/`: `MirrorWiring` (publish state, honour remote navigation), `DebugWiring` (the
debug extras) and `SessionActions.endSession` (session teardown).

BACK is intercepted in `MainActivity.dispatchKeyEvent` (`ACTION_DOWN`, `repeatCount == 0`)
because Compose focus groups consume it as "move focus out" before any `BackHandler` runs.
The dispatcher then routes to the enabled `BackHandler` (return from the expanded rail
to content, pop, dismiss overlay, or go from a root tab to Home) or the default exit on Home.

Screen state survives BACK through the two `NavDisplay` entry decorators (per-entry
saveable state and ViewModel store) plus the session-scoped `SaveableStateHolder` for tab
roots, keyed by `NavSpec.key` (byte-identical to the old keys). Exact-focus restore is a
second layer: `FocusKeeper`
(`ui/common/FocusSupport.kt`) holds per-item `FocusRequester`s, each card/row reports the
focused id via `onFocused`, and `RestoreFocusOnBack` waits until the active destination
has focusable content. It requests the saved item on a frame, falling back to the container
when the target is unavailable.

Overlays are the last child of a screen-root `Box`, trap focus with
`FocusRequester.Cancel`, and request focus shortly after composition. The
navigation rail stays drawn while overlays are up — the focus trap, not rail
visibility, keeps D-pad focus inside the dialog (user decision: the rail only
comes off on Now Playing).

## Motion and transitions

`AuraMotion` (`ui/theme/Tokens.kt`) wraps `MotionScheme.expressive()`: spatial springs
for position, size and shape, effect springs for colour and alpha, and the shared focus
scale for artwork cards. Use it instead of one-off `tween`s.

`AppRoot` hosts destinations inside `SharedTransitionLayout` + `AnimatedContent`, so the
artwork that was selected (a Home tile, a grid cell) morphs into the album/artist header
or Now Playing cover. `ui/common/SharedArtwork.kt` scopes this: only the selected
occurrence carries the shared key, corner radii are interpolated per pair, and a
destination does not accept focus until its entry is visible.

Lists are lazy (`LazyColumn`/`LazyRow` with stable keys and content types), focus scale
is applied in `graphicsLayer` so a D-pad move does not recompose cards, and focus
hand-off is layout-driven rather than timer-driven.

## Playback pipeline

`PlayerConnection` is the facade every screen and the mirror link talk to. It owns the
`StateFlow`s (current item, queue, index, isPlaying, position, duration, shuffle, repeat,
sleep remaining, smart shuffle) and delegates:

| Piece | Responsibility |
|---|---|
| `PlaybackController` | builds the `MediaController` against `PlaybackService` through a `SessionToken` (connecting is what brings the service up), forwards listeners and re-anchors the playback clock on every play/pause/seek/transition. All Media3 access is main-thread. |
| `PlaybackAnchor` | one immutable sample (position, speed, playing, monotonic uptime). `rememberPlaybackPosition` interpolates it on frames only while playing, so the seek bar, karaoke words, adlibs and break dots share one phase-locked clock and nothing recomposes a whole screen on a timer. |
| `QueueRegistry` | In-process `Track` metadata keyed by media ID, the queue id snapshot the "re-tap the playing row opens Now Playing" rule reads, and `normalOrderIds` for undoing smart shuffle. |
| `ResumePolicy` | local resume points (30-day TTL) and the "past 15 s, not within 10 s of the end" rule. |
| `AutoplayPolicy` | appends an Instant Mix on `STATE_ENDED` with repeat off. |
| `SleepTimer` | countdown; expiry pauses and leaves the queue intact. |

`PlaybackService` owns ExoPlayer, constructs `PlaybackReporter` and `PlaybackRemote` in
`onCreate`, pins `player.volume = 1f` on construction and on every item transition, and
builds its `DataSource` through `AuthDataSourceFactory`, which resolves the Jellyfin
`Authorization` header from the live `AuthStore.session` + `BuildConfig.VERSION_NAME` on
**every** `createDataSource()` call. Baking the header once in `onCreate` left streams on the
old server's token after a sign-in change.

`PausedAudioOutput` stops the player shortly after a pause on encoded passthrough audio
(E-AC-3/JOC, AC-3, AC-4, DTS, TrueHD).
Media3's `pause()` keeps a passthrough `AudioTrack` open, which holds the TV's HDMI
output and degrades other apps; resume paths must therefore prepare again from
`STATE_IDLE`.

Media3 `MediaItem`s carry the media ID, stream URI, basic display metadata and the
server's loudness values. The full
domain `Track` lives in `QueueRegistry`. If remote playback ("Play On") supplies an
unknown ID, `syncItem` resolves it rather than assuming the queue was started locally.

Streams are direct-played: no transcoding, and passthrough formats are not decoded in-app, so
the E-AC-3 JOC bitstream reaches the AVR untouched. Volume is therefore not an app concern —
`SetVolume` is absent from advertised capabilities, inbound volume commands are logged and
dropped, and playback reports carry `VolumeLevel = 100`.

`PlaybackRemote.postCapabilities` sends a JSON body when the Jellyfin socket opens.

### Visualizer

Settings > Visualizer (`Prefs.visualizerStyle`) is off by default. Its live styles need the
samples that are being played, and get them from a **read-only tap, not an audio effect**:

- `TapAudioSink` wraps the stock `DefaultAudioSink` from the outside and forwards every call
  and every buffer unchanged. It is deliberately not an `AudioProcessor` (Media3's
  `TeeAudioProcessor` is one): the sink's processor chain and output selection stay as they
  were, so E-AC-3/JOC passthrough is chosen and fed exactly as without it. Bitstreams are never
  read or decoded; the live styles draw nothing while one plays. No `RECORD_AUDIO`, no
  `android.media.audiofx`.
- `AudioTap` (in `AppContainer`; service and UI share a process) stores samples only between
  `acquire()` and `release()`, that is while a live style is on a started screen. Otherwise the
  cost is one volatile read per buffer.
- The sink is fed up to 0.75 s ahead of what is heard. The tap keeps the timestamp of each
  buffer and reads the window around `AudioSink.getCurrentPositionUs`. Both are on the renderer
  clock, which is continuous over gapless transitions; a flush (seek, stop) drops everything.
- `LiveSpectrum` runs the FFT on its own thread, once per displayed frame. `Visualizer` applies
  the ballistics and redraws its own layer without recomposing; after a pause it stops
  requesting frames as soon as the picture is at rest.

**Track waveform** does not use the tap. `TrackWaveforms` opens the direct-play stream a second
time (`MusicSource.streamTarget`) into a temporary file, with a read timeout, decodes it on one background-priority thread and keeps 512
bytes per track in `cacheDir/waveforms` (at most 3,000 files, least recently used go first).
Player and output are not involved. Dolby/DTS tracks and tracks over an hour keep the plain
seek bar. `endSession` and `switchSession` both clear the cache. `WavySeekBar` draws either
shape in the same focus node, so a late waveform cannot drop focus.

### Volume normalization

Settings > Playback > Volume normalization (`Prefs.volumeNormalization`: Off, Track, Album; Off by
default) is the one exception to "no gain in the app", and it only exists for PCM output.

- **Data** — Jellyfin's `NormalizationGain` and, since 12.0, `AlbumNormalizationGain` (dB to
  -18 LUFS) are on every audio item. `setLoudness` copies them into the `MediaItem` extras, so
  they reach the service however the queue was started. Every `MediaItem` builder must call it.
  Each mode falls back to the other value, then to unity.
- **PCM only** — the gain is an `AudioProcessor` in `DefaultAudioSink`. Media3 builds the processor
  chain only when the sink's input is PCM; a passthrough `AudioTrack` gets the encoded
  buffers directly. The decision follows the actual output, not the file type, and
  `player.volume` stays `1f` in every mode.
- **Track boundaries** — `NormalizingAudioRenderer` tags each track's `Format` with its gain. The
  format reaches the sink with that track's first sample, after the previous track has
  drained from the processors, which is how Media3 applies gapless trimming. Player
  volume would change while the end of the previous track is still in the `AudioTrack` buffer.
- **Range** — -24 to +6 dB. Jellyfin sends no peak value, so boosted samples above about
  -2 dBFS go through a soft limiter. Attenuation is a plain multiply.
- **Off, or no data** — the processor is inactive and Media3 leaves it out of the chain.

The mode is read when the player starts reading a track, so a change applies from the next one.

### Queue behaviour

`playQueue(items, startIndex, playWhenReady, resume)` is the single entry point. Callers state
intent: a row tap passes `resume = true`, Play/Shuffle/Radio pass `resume = false`. Tapping
the row that is already playing from the same queue opens Now Playing instead of restarting;
the check compares the tapped ids to the live queue as a multiset plus the registry snapshot,
so a reorder does not turn the tap into a restart while a remote Play Next still falls back to
the strict comparison.

Mutations (`moveInQueue`, `clearUpcoming`, `removeFromQueue`, remote Play Next/Last) run on
the main thread, keep the snapshot in step, and let `onTimelineChanged` republish the mirror —
the queue screen renders the player's real order, never a separate list.

- **Resume** — positions are remembered locally (`Prefs.ResumePoints`, keyed per server
  and user so household profiles never share bookmarks) because Jellyfin 12.2.0 never writes `UserData.PlaybackPositionTicks` from the report endpoints.
- **Autoplay** — on `STATE_ENDED` with repeat off and the preference on, an Instant Mix
  seeded from the last track is appended (up to 20 new ids). Not gated on `playWhenReady`:
  a player that just finished reports it false, and gating on it silently killed the queue.
- **Smart shuffle** — a pure function over the items after the current one, so the playing
  track and its position are untouched and the original order can be restored.
- **Sleep timer** — expiry pauses; the control lives on the queue screen.

## Remote control

`remote/MirrorServer` is the LAN HTTP server on port 8099 (`GET /state`, `POST /navigate`,
`/control`, `/input`, `/pair/request`, `GET /health`). Pairing is USB-debugging style: the
first request shows an allow/deny prompt on the TV and only Allow mints the `X-Aura-Token`
every other endpoint requires. The protocol is specified for external consumers in
`docs/REMOTE-CONTROL.md`.

Player state and commands go through `MirrorServer.bindPlayer` and must run on the
main thread — Media3 throws from an HTTP worker, and the request hangs instead of
answering.

`ui/shell/MirrorWiring.kt` is the only place the app publishes what it is showing
(`NavSpec.mirrorPublish`) and the only place remote navigation is applied
(`NavSpec.fromMirrorRoute`): root routes replace the stack, Now Playing / Queue push, and
album/artist routes fetch the item first.

## Screen state and errors

Heavy screens own a `ViewModel` (Library, Home, Collection, Artist, Genres + GenreAlbums,
Search) with a `StateFlow` of a state data class. `AppRoot` supplies a session-scoped
`LocalViewModelStoreOwner` backed by an Activity ViewModel, so screen models survive
Activity recreation but are cleared on profile switch, sign-out, or final Activity
destruction. Explicit keys such as `"library:$kind:$userId"` and `"collection:$id:$userId"`
keep different tabs and items from reusing each other's state within that session.

Failures reach the user as `UiText` state rendered by `ui/common/ErrorPane.kt` (message +
Retry) on Home, Library, Collection, Artist, Genres and Search. The logging stays: a screen
that fails shows a retry affordance instead of an empty grid.

## Strings and languages

User-visible text lives in `res/values/strings.xml` (English) and `res/values-it/` (Italian),
and the app follows the system language. ViewModels, enums and data classes hold a resource id
or a `UiText`, never resolved text; composables resolve it. Identifiers stay in Kotlin and in
English: library kinds (`"Albums"`), cache and state keys, log text, the mirror protocol.
To add a language, translate `strings.xml` including `language_tag`, which drives dates and
decimals inside sentences.

### Home layout and pins

`data/HomeLayout.kt` owns which Home sections show and in what order. `HomeSection.key` is
both the persisted name and the lazy-list key, so it must not change. `HomeLayout.merge`
ignores unknown stored keys and puts a section the stored order lacks after its default
predecessor: adding a row means adding a `HomeSection` in its default place, its data in
`HomeUiState.items` and its row in `HomeScreen`. The layout is app-wide; `HomePins` (playlist
ids in pin order) is per server and user, and a pin whose playlist is gone is kept but not drawn.

`HomeViewModel` follows both while Home is in the background and loads only what
`HomeLayout.needs`. Quick access keeps recently played, recently added and playlists loaded
even when those rows are hidden. The launcher channel is built from the loaded recent and
Atmos albums, so it is not republished while neither is loaded. The hero is not a list row: it
sits above the list and belongs to the top row.

## Design tokens

`ui/theme/Tokens.kt` is the 10-foot scale: `AuraColors` (cursor ring, focused fill, scrims,
text roles), `AuraSpacing` (4/8/12/16/24/32/48), `AuraTypography` (~8 sizes), `AuraShapes`,
`AuraSizes` (card sizes, minimum focus target and other TV dimensions). Shared Material 3
typography and semantic corner shapes style controls, cards and dialogs.

## Theming

Two colour sources, deliberately split:

- **Static scheme** (`ui/theme/Theme.kt`) — the default for the shell and browse UI.
- **Artwork scheme** (`ui/theme/Dynamic.kt`, `DynamicScheme.kt`) — the featured Home card,
  artist and collection details, and Now Playing use a scoped `AuraDynamicTheme`.
  Coil decodes a 96 px image, Material Color Utilities quantizes and scores its pixels,
  and `ArtworkSeedCache` caches the seed process-wide by artwork URL. The HCT seed
  (hue, chroma, tone) generates a dark Tonal Spot scheme. Changes animate between colour
  roles, and both Compose and TV Material 3 themes receive the scheme. Without a seed,
  the subtree uses the default scheme.

## Data and caching

`SourceQueries` is the only browse entry point screens use. It asks the configured
`MusicSource`, which in this build is `JellyfinSource` -> `MediaRepository` ->
`LibraryFilter.queryItems`: with nothing hidden that passes straight through to a single
query, and with a hidden set it issues one recursive `ParentId` query per visible library
and merges pages client-side. Music item types only fan out into libraries whose
`CollectionType` is `music` or unknown (a movies/playlists root *does* return music items,
which is how albums survived with every music library switched off). Direct lookups
(`getItem`, `/Items?Ids=`, playlist items, the "Play On" path) are exempt. Every cache key
carries `LibraryFilter.cacheSuffix()`.

`LibraryCache` checks memory first, then restores unexpired browse lists from Room's
`library_lists` table in `aura-cache.db`. The 24-hour TTL applies to both tiers. A miss
can be refetched and cached; affected keys must be evicted on server mutations.
**Refresh library now** in Settings clears cached lists and triggers screen reloads.

### Local library index

`LibraryIndex` (Settings > Library > **Fast library index**, off by default) keeps tracks,
albums, artists, album artists, genres and ordered playlist rows in the `index_*` tables of
`aura-cache.db`. `MediaRepository` asks it first for library tabs, sorts, A-Z, genre pages,
search and playlist rows. Null always means "ask the server": the setting is off, the first
sync has not finished, the query shape is unknown, or the database failed. Home and album
pages keep their own path.

A scope is one server + user + set of visible libraries. Hidden libraries are never read in;
another selection builds a new scope. `endSession` and `switchSession` both call `reset()`,
which stops the sync and deletes the rows.

`LibraryIndexSync` runs on one background-priority thread at launch and on resume, at most
every five minutes. Jellyfin 12.4 reports new and edited items (`minDateLastSaved`) but not
deletions, and not the favourites or plays of other clients, so a refresh also reads the
liked ids and the latest plays, and compares totals; an unexplained total starts an id
reconciliation. Every seven days, and on **Refresh library now**, everything is read again.
A total that moves between two pages, or a missing id the server still answers for, means the
listing skipped rows: the ids are listed again, and nothing is deleted until a listing is whole.

A toggle made in Aura wins over the server's like only while it is in flight or if it is newer
than the sync. Index answers are not put into `LibraryCache`; a sync that changed something
evicts the playlist, genre and tab lists there. Random lists survive a sync and only lose
deleted items.

Ordering uses the server's own `SortName` and its tie rules. Known differences: a play count
reset or a replaced cover made elsewhere can take until the next full pass; search does not
look at `OriginalTitle` or ask server search plugins; "Most played" treats never-played items
as one group; Random is drawn once per browse, so its pages never repeat or miss an item.

### Smart playlists

`SmartPlaylists` stores rule definitions as JSON in `Prefs`, per server + user. They are user
data, not cache: sign-out, profile switch and a library refresh keep them. Until the first
change a profile has four ready-made ones. Tracks are never stored; `LibraryIndex.smartTracks`
turns the rules into SQL on every open, so the index must be on and synced.

They surface as a `Playlist` whose id starts with `smart:`. `MediaRepository` answers for those
ids (item, rows, browse by parent) and never sends one to the server, so the detail screen,
menus and playback need no second path. They are not offered as "Add to playlist" targets.

The server has no image for them, so `SmartCover` draws one: four covers from
`LibraryIndex.smartCovers`, a single cover when fewer albums match, an icon when none has artwork.

Large lists use 60-item pages, mapping Jellyfin's `TotalRecordCount` to the domain
`MediaPage.total`. `PagedLibrary` holds browse state in-process.

`AtmosCatalog` scans the audio library when it has no valid cached result and caches album
and track IDs containing an E-AC-3 JOC stream in memory and Room's `atmos_catalogs` table.
The result feeds the ATMOS badges, the per-view
`AtmosFilterPill` and `Prefs.atmosOnly` via `AtmosFilter.keep`. Queues, Now Playing and
playlist contents are never filtered. Album dedupe is not a thing: the FLAC and Atmos copies
of a release are two tiles, and "Only Atmos" is a filter, never a dedupe rule.

All app preferences live in `aura_prefs` (`Prefs`); the session lives in `aura_session` and
cache stamps in `aura_cache`. Mirror pairing has its own `aura_mirror` token store.

## Accounts and sign-in

`AuthStore` keeps the session and the last server address apart. "Sign in again" drops only
the token; "Change server" drops both. `JellyfinClient.api` is a **getter** keyed by base URL
— Retrofit instances are bound to a URL, so a server change must rebuild it.

Two sign-in paths end in `AuthStore.save`: password (`POST /Users/AuthenticateByName`) and
Quick Connect (initiate, poll every 2 s, `POST /Users/AuthenticateWithQuickConnect`). Quick
Connect runs **before** a session exists, so it goes through
`JellyfinClient.apiForServer(url)` — the `api` getter would resolve from the session and point
at localhost.

`AuthStore` also keeps every saved profile per server. Settings > Profiles switches with
`switchProfile`, which installs that user's saved session on the same server.

Every exit path funnels through `ui/shell/SessionActions.endSession`, in this order: stop
playback and release the controller (which stops `PlaybackService`), clear the player
registry and session caches (including `LibraryCache`, `PagedLibrary`, `AtmosCatalog`,
`LibraryIndex`, `ArtworkSeedCache` and `TrackWaveforms`), then drop the credentials. Getting the order wrong leaves the old
server streaming under a login screen, or resolves new-server item ids against old-server
metadata.

## Android TV integration

- **Home-screen channel** — `HomeChannelPublisher` publishes "Aura — Recent & Atmos"
  through `TvContract` preview programs (needs `WRITE_EPG_DATA`). Calls are wrapped in
  `runCatching`, so non-TV devices and Robolectric fail silently. `HomeViewModel` publishes
  after loading its shelves; with another start screen, `refreshHomeChannel` does it at launch.
- **Global search** — `AuraSearchProvider` answers the launcher's search with results
  from the active Jellyfin session; with no session it returns nothing.
- **Intents** — `AppIntents` turns `ACTION_SEARCH` into the Search screen and
  `ACTION_VIEW` (`aura://item/...`, search-result content URIs) into an item route.
  Channel programs and search results open through these.
- **Screensaver** — `MusicDreamService`, see [below](#screensaver).
- **Debug deep links** — debuggable builds accept `--es aura_debug_screen <alias>` plus
  the extras documented in `ui/DebugNav.kt`; aliases come from `ScreenMeta.debugAlias`.

### Screensaver

`ScreensaverScreen` draws the cover, the lyrics (`LyricsPane`) or the visualizer, and a clock
when nothing plays. It has two hosts, because neither covers both cases:

- **`MusicDreamService`** runs when the user selected Aura in the system's screensaver settings
  and the TV is idle with another app or the launcher in front. A dream window has no
  lifecycle, saved-state or ViewModel owner, so the service supplies one per window and
  destroys it on detach. `adb logcat -s AURA_DREAM` shows both hosts coming and going.
- **`IdleScreensaver`** (Settings > Screensaver > Also inside Aura, off by default) draws over
  the app after 5 minutes without a key while music plays. `KeepScreenOnWhilePlaying` sets
  `FLAG_KEEP_SCREEN_ON`, and Android starts no dream while a visible window holds it. The flag
  stays on purpose: a dreaming device still goes to sleep after its sleep timeout, whatever
  wake locks are held, and that would end the music. Now Playing sets `lyricsOnScreen`, which
  keeps it away while the current track's lyrics are up, unless it would show lyrics itself.

Rules:

- It reads `AppContainer.player`, the connection `AppRoot` published. It never constructs a
  `PlayerConnection`: that would start `PlaybackService`, and its `AutoplayPolicy` would continue
  an ended queue a second time. `endSession` and `switchSession` both empty the holder.
- Without a player or a session there is only the clock: no covers, no requests.
- Media and volume keys return `false` from `dispatchKeyEvent`, so the platform handles them.
  Any other key only closes the screensaver. `MainActivity` asks `IdleScreensaver` before
  anything else, so the focus underneath never moves.
- `BehindScreensaver` stops drawing the covered app and caps its lifecycle at `CREATED`. Anything
  that animates per frame should follow `LocalLifecycleOwner`, as `Visualizer` and
  `rememberPlaybackPosition` do. The context menu host sits inside it too, so that BACK
  handlers register again in their original order.
- Everything static drifts. A step changes a layer translation ten times a second, without
  recomposition or layout.

## Lyrics, search, discovery

`LyricsStore` and `TtmlLyrics` parse lyrics; `LyricsPane` owns top-anchored auto-scroll, a 4 s auto-follow pause on
manual scroll, and per-track timing nudges stored as `lyrics_offset_<trackId>`. When Jellyfin
has nothing and the setting is on, `Lrclib` queries `lrclib.net/api/get` (fallback
`/api/search`) identifying itself with a versioned client header and, when configured,
`Lrclib-App-Id` from `BuildConfig.LRCLIB_APP_ID` (root `.env`, never in source);
hits and misses are cached, errors are not.

`LyricsStore.pairSameStampTranslations` groups adjacent same-stamp LRC source rows
before offset clamping and sorting, retaining repeated-stamp copies and timed
translation segments. Cue-only/inline-only Jellyfin lines without `Start` do not pair.
`LyricLine.endMs` / `TimedLyricLine.endMs` carry explicit line ends from TTML,
Jellyfin cues or enhanced LRC; `foldBlankLines` folds blank synced rows into the
previous line's end. `lyricBreaks` requires a gap of at least 4 seconds after all
earlier vocals (including timed adlibs) end. `LyricsPane` gives the active break's
non-focusable dots the current-line scroll anchor and removes current-line styling
from the ended lyric. See [lyrics formats and timing](LYRICS.md) for edge cases.

Search runs one query with `IncludeItemTypes=Audio,MusicAlbum,MusicArtist,Playlist` and splits
results client-side into three stacked shelves — no tabs. The field auto-focuses on entry,
ENTER and ImeAction submit without dropping focus, recent terms live in `Prefs`, and the mic
button fires `RecognizerIntent` behind a `resolveActivity` check.

Genres are built from the `Genres` field of the library's own tracks, not the server's
`MusicGenre` table (that table keeps every genre the library ever saw, and `Genres=` compares
the full string). A–Z uses `nameStartsWithOrGreater` and is SortName+Ascending only, so
picking any other sort or filter clears the letter first.

## Guardrails

- `gradle/libs.versions.toml` — every dependency coordinate; no versions in the module file.
- `app/lint-baseline.xml` + `abortOnError = true` — existing findings are frozen, a **new**
  lint error fails the build. Shrink the baseline over time rather than fixing 200 findings.
  A string missing from a translation is one of those errors; `TranslationsTest` also compares
  keys and format arguments.
- `scripts/check.sh` — the one command that must be green before anything lands:
  `:app:compileDebugKotlin --rerun-tasks` (without `--rerun-tasks` Gradle can report
  UP-TO-DATE and not compile the edit at all), then `:app:lintDebug`, then
  `:app:testDebugUnitTest`. Never installs, never touches a device. It sources
  `scripts/common.sh`, whose hardcoded macOS JDK/SDK paths must be adapted elsewhere;
  the README provides equivalent direct Gradle commands.
- JVM tests (`app/src/test/`, ~80 files) cover the data layer (`LibraryFilter`,
  `LibraryCache` + Room persistence and migrations, `LibraryIndex`, `AtmosCatalog`/`AtmosFilter`, `DomainMapping`,
  `AuthStore`, `Prefs`, source routing), lyrics (LRC, TTML, word timing, breaks, LRCLIB),
  playback (`PlaybackAnchor`, `PausedAudioOutput`, queue loading and ordering), focus and
  layout behaviour per screen, the mirror server, TV channel and search provider, and
  theming. Robolectric supplies Android context where needed; no device is required.
- `util/AuraLog.kt` — `AuraTag` is the enum of log tags (`AURA_NAV`, `AURA_MENU`,
  `AURA_QUEUE`, `AURA_MIRROR`, …). The tags are the headless verification harness, so they
  are a contract, not decoration. Not every call site has migrated yet; the tags themselves
  must not change.

## Rules that keep it working

- ExoPlayer access from **any** non-main context throws. Read player fields on the main
  handler tick, snapshot them, and pass the snapshot into coroutines — including websocket
  callbacks and HTTP workers.
- The shared `Json` sets `encodeDefaults = true`; otherwise defaulted request fields are
  omitted and the server resets its state (this silently broke remote seek).
- Retrofit methods returning `Response<T>` do not throw on 4xx/5xx. Check `isSuccessful`
  before treating a mutation as done.
- A playback stop report must carry the **old** item's position. When the id changes the
  player has already moved on, so `currentPosition` is 0:00 and every skipped track would be
  saved at zero.
- Jellyfin 12.2.0 does not persist playback positions from the report endpoints; anything
  that needs a resume point must store it locally.
- All TV text fields: `singleLine = true` + `KeyboardOptions` imeAction. A material3
  `TextField` in a TV dialog consumes D-pad direction keys, so DOWN-to-buttons needs an
  explicit `onPreviewKeyEvent` mapping.
- `.onFocusChanged {}` must precede `.clickable {}` / `.focusable()` in the modifier chain,
  or the focus flag never flips and focused styling never renders.
- Focus scale on any grid or shelf tile (`ArtworkCard`, `GenreTile`) uses
  `AuraMotion.artworkFocusedScale` and goes in a `graphicsLayer` **after** `.clickable {}`, so
  the focus target keeps its layout bounds. Scaling the focus target itself makes
  bring-into-view chase the growing edge and the whole grid bounces a few pixels on every
  sideways D-pad move.
- A lazy grid or row of scaling tiles reserves the growth in `contentPadding`, never in
  `Modifier.padding`: `AuraMotion.artworkFocusInset(tileSize)` on the axis the list scrolls
  (vertical for grids), so the focused tile at an edge is not clipped. The Genres grid uses
  32 dp horizontal plus `artworkFocusInset(128.dp)` vertical, the same as the artwork grids.
- A control nested inside a focusable card/row is unreachable by D-pad (focus search does not
  descend into a clickable parent). Make such a control an indicator and put the action in
  the context menu or in a real button row.
- A `MutableStateFlow` collected without `.drop(1)` replays its current value. That is how a
  0-valued "open Now Playing" counter pushed the screen on every cold start.
- The deployed artifact is the **release** build (R8 minification and resource shrinking)
  — debug builds are markedly slower on TV hardware and are only for emulator UI
  iteration. R8 needs the keep rules in `app/proguard-rules.pro` for the reflective surface
  (Retrofit interface, DTOs and their `$$serializers`, media3); after every release build,
  smoke-test the launch and grep logcat for `FATAL`.
- Secrets (LRCLIB client id, any future key) come from the root `.env` via
  `buildConfigField`; `.env` is gitignored and `.env.example` documents each key. Builds
  without `.env` must still compile, so every generated field has a default.
- Coil decodes artwork as `RGB_565` with a 20% memory-cache cap and no crossfade, set once in
  `AuraApp.newImageLoader`.
