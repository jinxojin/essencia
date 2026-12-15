# ADR-0092: In-app self-update from GitHub releases

Status: accepted (2026-12-14)

## Context

Updating the phone currently requires a computer on the same LAN
running `adb install -r`: wireless debugging does not survive the
phone sleeping, moving to mobile data (carrier NAT, no inbound
reachability), or leaving the LAN. The maintainer wants updates
deliverable over any network without a PC present.

Two prerequisites landed first / are pending:

- **Repo visibility:** `jinxojin/essencia` was private, so an
  unauthenticated app fetch of releases is impossible (a token baked
  into the APK would be extractable and is rejected as a design).
  The repo was made **public on 2026-12-14** expressly to enable
  this. Release assets are the public update channel.
- **Signing:** Android installs only signed APKs and requires every
  update to carry the *same* signer as the installed app. The
  tag-driven release workflow (ADR-0077) signs only when the
  `ESSENCIA_KEYSTORE_*` secrets are configured; unsigned workflow
  APKs cannot be installed by anything, updater included. The
  production trust chain therefore still needs the maintainer
  keystore in CI secrets; switching signers later costs one manual
  reinstall (data preserved via backup export/import, ADR-0075).

## Decision

Settings → About gains an **App update** card: manual **Check**
button, status readout, and install handoff.
No background polling, no wakelock, no service (PRINCIPLES §7) —
checks happen only when the user taps, over whatever network is
already up.

- **Single update line (amended 2026-12-15).** The original
  Stable/Latest channel picker is dropped (maintainer call: one
  developer cannot maintain two release lines). The updater
  always queries the release **list** (prereleases included —
  every cut, dogfood or full release) and offers the newest by
  `published_at` when it is after this build's baked-in build
  time (`BuildConfig.ESSENCIA_BUILD_TIME_MS`) and is not the
  installed build itself (digest identity). Full releases win
  by publication time whenever they are newest, so tagged
  `v*.*.*` releases surface through the same path with no
  separate Stable endpoint or version-code comparison.
- **Fetch.** Unauthenticated GitHub REST API over HTTPS with the
  same `User-Agent` pattern as the model downloader. JSON parsing
  is a small purpose-built extractor for the fields needed (tag,
  published_at, the arm64 `.apk` asset + its `digest`, the `.sha256`
  asset) so the logic is JVM-unit-testable without Android JSON.
- **Verify, then install.** The APK downloads through the existing
  hardened `ModelDownloader` (streamed, size + SHA-256 verified,
  atomic rename; the checksum comes from the asset `digest` or the
  published `.sha256` asset — no verified checksum, no install).
  Installation hands off to `PackageInstaller` full-install
  sessions; a broadcast receiver stores the
  `STATUS_PENDING_USER_ACTION` confirmation intent and the About
  card's **Confirm install** button launches it on user tap, then
  the receiver relaunches the app on success. (Hardened 2026-12-14
  after field reports: the first cut left
  `createSession`/`openSession`/`commit` exceptions uncaught in
  the IO coroutine — the immutable-PendingIntent `commit()` throw
  was the original crash; failures now surface as status text and
  busy always resets. Auto-launching the confirmation from a
  trampoline activity then proved flaky and late — background-
  activity-launch rules place that activity behind the app until
  the user unfocuses — hence store-and-confirm-on-tap.) Android
  requires the user's tap on Install and (once)
  the `REQUEST_INSTALL_PACKAGES` special-access grant, which the UI
  deep-links to. The platform itself enforces signer continuity.
- **Honesty.** Every state is explicit in the card: current
  version, checking, up-to-date, update available
  (tag/size), downloading %, install errors, and a copyable status
  line. A failed check/download/verify changes nothing on disk
  beyond the disposable cache file.

## Consequences

- The maintainer's phone can self-update over LAN, Wi-Fi, or 5G
  with no PC — once a same-signer build is installed. Dogfooding
  with this machine's debug key works today (`adb install -r`
  builds share that signer); it is not the production chain.
- Until the CI signing secrets exist, workflow releases remain
  uninstallable and the updater will say so (install handoff
  failure surfaces in the status line / system dialog refusal).
  Creating the keystore is a maintainer-custody action, unchanged
  from ADR-0077.
- GitHub's unauthenticated rate limit (60 req/h/IP) is ample for
  manual taps. The public repo exposes source + release history —
  accepted 2026-12-14 as the cost of the update channel.
- Desktop has no equivalent (desktop updates are out of scope);
  recorded as a mobile-only platform feature in DESIGN_SYNC.
