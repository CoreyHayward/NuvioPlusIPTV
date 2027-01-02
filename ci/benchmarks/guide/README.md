# Large IPTV catalogue / guide benchmark

**Goal:** find measurable opportunities to make the guide responsive on inexpensive, low-memory TVs. This is an isolated diagnostic harness, not a product change or a public APK.

## Run

Run the **Large IPTV guide performance (isolated)** workflow on the diagnostic branch. The first run uses the full fixture and produces a reference-only report. Later, dispatch with the exact 40-character SHA of a previous successful harness commit as `baseline_sha` and the candidate checked out as the workflow ref. Both app/test builds run consecutively on the same freshly booted TV emulator with the same synthetic HTTP fixture. The `smoke` input verifies harness plumbing with 600 channels. The default `full` fixture has 60,000 channels, 120 groups of 500, 10,000 matched guide stations and 480,000 programmes spread over 48 hours. No real provider, account, app key, stream, upload of a user playlist, or production API dependency is needed for fixture generation/import. Other ordinary app background work may still occur; it is part of the observed app process.

The benchmark uses the app's production playlist and EPG importer, persisted caches, Hilt repository, actual Live TV route, real Compose guide and real D-pad injection. The app AndroidTest suite is chosen in place of the existing cross-process Macrobenchmark suite for the first harness, so seeding and direct repository assertions do not require introducing a shipping test API or backing up personal setup data. No production classes are changed. The workflow compiles only the self-contained performance test in a disposable checkout (restoring the other AndroidTest sources afterward); unrelated pre-existing instrumentation tests are not included in this benchmark APK. It builds the unminified debug variant with identical settings on both sides, which is useful for comparative CPU/allocation work, **not release APK absolute timings**. A follow-up can move the same data fixture onto a release Macrobenchmark journey without changing the data schema.

The workflow builds both sides before starting measurements and stops Gradle daemons. It uses an Android TV API 30 x86 emulator with 2 cores, 2 GiB system RAM and a verified 256 MiB large heap. The TV image can raise the configured heap to 512 MiB; the runner explicitly requests the smaller heap and, if necessary, reconfigures the disposable userdebug guest before app installation. The test still fails if the app does not classify it as low RAM. The Android emulator cannot faithfully reproduce a 1 GB Firestick's CPU, GPU, physical RAM, OS, decoder or thermal behaviour; do not interpret its FPS as device FPS. The final real-device test should use a real 1 GB stick. Avoid comparing different API images/resolutions/compiler modes/runner types. A follow-up should run BA order as well as AB if improvement is borderline.

## Measurements

- Initial production playlist import + guide match, exact fixture size and EPG matches validated.
- Three independently restarted app processes using the same persisted fixture:
  - first cached channels visible, first rendered channel, first actual programme title and full catalogue observed;
  - five real group selections, model readiness and rendered channel latency;
  - 30 D-pad down presses with 50 ms pacing, frame-duration p50/p95/p99, percentage over 16.67 ms (reference 60 Hz), dropped frame-metric **callbacks** (not dropped video frames), and elapsed navigation time;
  - Java heap and process PSS before/after plus 2s-sampled peak memory. Sampling can miss short peaks; do not treat as an exact memory profiler.
- A separate Perfetto trace pass where the emulator supports it. Its timings are excluded from the comparison.

The opening clock starts immediately before the test invokes the real Activity/route, not at process creation. `catalogueReadyObservedMs` is an upper-bound observation after verifying a visible programme. Group model latency includes a polling resolution of roughly 25ms; row presence is verified, and D-pad navigation is checked by confirming the guide advances beyond its initial rows. If a fixture failed to match, data weren't displayed, or the test did not actually scroll the guide, the harness fails rather than reporting misleading performance. The summary compares medians of three cached runs, not a universal FPS or an automated regression threshold; retain the raw JSON for variance and use the trace to select a change.

Artifacts: fixture manifest, source SHAs, device properties, per-run JSON and logs, summary markdown and a separate trace if captured. Never run the shell script against a real Firestick: it checks for an emulator before replacing and clearing the test app. No APK or release is published.
