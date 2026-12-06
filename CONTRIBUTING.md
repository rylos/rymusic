# Contributing

Personal project, but PRs are welcome. Ground rules:

- Use JDK 17 and the Gradle wrapper. Run compile, lint and JVM tests as described in
  [README.md](README.md#development); `scripts/check.sh` first needs its shared macOS paths
  adapted on other machines. Playback and focus changes also need device checks.

- **Verify on a release build** before claiming a perf or playback fix — debug builds are
  not representative of TV hardware behavior.
- **No hardcoded secrets.** API keys go in a gitignored root `.env` (see `.env.example`);
  they surface as `BuildConfig` fields.
- Follow the existing patterns: manual back-stack navigation in `AppRoot`, shared
  `JellyfinClient` `Json` with `encodeDefaults = true`, overlays at screen root,
  `docs/ARCHITECTURE.md` has the full list of invariants.
- Route browse work through `SourceQueries` / `MusicSource`; keep Jellyfin-specific
  implementation in the data layer. Use the shared theme typography and shape tokens.
- For lyric changes, preserve the [format and timing rules](docs/LYRICS.md).
  Parser coverage lives in `LyricsStoreTest`, `TtmlLyricsTest` and `LyricBreaksTest`;
  changes to lyric presentation also need device checks.
- User-visible text goes in `res/values/strings.xml` with its Italian translation in
  `res/values-it/strings.xml`; lint fails on a missing one. Keep labels short for the TV rows.
- Keep the user-visible UX rules: unmistakable focus outlines, ~120dp bottom spacer so
  the now-playing bar never covers the last row, BACK restores exact focus + scroll.

### Regenerate the Baseline Profile

Connect a disposable Android TV device or emulator (API 33+ or rooted API 28–32), install Aura with
`./gradlew :app:installRelease`, and sign in to a Jellyfin music library. Set the device to
English: the profile and the benchmarks find controls by their English labels. Pick
a playable album visible on Home without scrolling. With that device still
connected, run:

```sh
./gradlew :app:generateReleaseBaselineProfile -Pandroid.testInstrumentationRunnerArguments.profileAlbum="Your Album"
```

Commit the updated generated rules. Generation tests a non-minified build and
uninstalls the app from the device afterward, clearing its local data. Ordinary
release builds use the checked-in profiles and require no device or server.

### Run the Macrobenchmarks

`AuraBenchmarks` in `baselineprofile/` measures cold startup (with and without the
baseline profile), D-pad scrolling on Home and Library, opening an album, an artist and
a playlist, and the time from Play to audio. Sign in to Jellyfin on the connected
device, then pass the titles of an album, an artist and a playlist that appear on Home:

```sh
./gradlew --max-workers=2 :baselineprofile:connectedBenchmarkReleaseAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.hans.aura.baselineprofile.AuraBenchmarks \
  -Pandroid.testInstrumentationRunnerArguments.benchAlbum="Your Album" \
  -Pandroid.testInstrumentationRunnerArguments.benchArtist="Your Artist" \
  -Pandroid.testInstrumentationRunnerArguments.benchPlaylist="Your Playlist"
```

The task installs the minified `benchmarkRelease` build over the signed-in app and, like
profile generation, uninstalls it afterward. Results and Perfetto traces land under
`baselineprofile/build/outputs/connected_android_test_additional_output/`. Screen-load
and play-start times come from the `Aura.screenLoad:*` and `Aura.playStart` trace
sections in `util/PerfTrace.kt`. Rendering numbers from an emulator do not carry over
to TV hardware.
