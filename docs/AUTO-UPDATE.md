# Auto-update while charging

How the unit updates itself, and every way that can go wrong. This list was written before the
code; each line says what the code does about it. Code: `device/AutoUpdater.kt`,
`device/AutoUpdateJobService.kt`. Install itself is the existing `sync/OtaUpdater.kt`.

## How it works (short)

- A periodic JobScheduler job (`setRequiresCharging(true)`, no network requirement, persisted)
  runs every 3 hours at most, and only while the unit is charging. When the conditions are not
  met it costs nothing. The network type is deliberately NONE: Wi-Fi is normally off on this
  unit, so asking Android for an unmetered network would mean the job never runs.
- The job asks GitHub for the latest release, compares versions as numbers, downloads
  `form-headunit.apk` plus `form-headunit.apk.sha256`, and hands the file to `OtaUpdater`
  (Device Owner silent install, same-key and higher-versionCode checks included).
- GitHub is asked at most once every 12 hours after a completed check (up to date, installing,
  rate limited, gave up). A check that did not complete (no Wi-Fi, clock not set, an error) or
  found an update it could not install yet (unit in use) may be retried after 3 hours.
- The result of the last check is kept in its own file (`form_auto_update` preferences).

## Failure modes

### 1. Bricking and rollback
- A bad build that installs but crashes cannot be rolled back by the unit: Android has no
  downgrade for a Device Owner install of the same package. Handled by prevention only:
  Android refuses an APK signed with a different key or with a lower or equal versionCode
  (`OtaUpdater.refusalReason`), the checksum must match, and the release pipeline is the
  place that must not publish a broken build. Recovery is the existing path: reinstall from the
  Mac with the installer.
- A release that is newer by tag but not by versionCode would be downloaded every 12 hours for
  nothing. Handled: each tag is tried at most 3 times (`attempts` in the prefs file), then the
  unit stops trying that tag and reports it, until a newer tag appears.
- An install that Android rejects after the commit (storage, key mismatch) is reported to
  `BootAndUpdateReceiver`, which already turns Wi-Fi back off. The attempt stays counted.

### 2. Updating in the middle of a ride
- Guard 1 (before anything, and again right before the install is committed): a ride is
  "active" while `active_ride_journal/records.jsonl` exists. `RideRecorderService` creates it when
  a ride begins and deletes it only after the ride is saved or discarded, so it covers
  recording, paused, the summary sheet, and a crash-recovery journal waiting to be recovered.
  Read-only; nothing in the journal is touched.
- Guard 2: the install is allowed only if the screen is off, or the app says it is on Overview
  and not recording (`AutoUpdater.installAllowedWhenScreenOn`). With the screen on and no answer
  from the app, the install waits.
- The job needs the unit to be charging, which is rare mid-ride but possible (power bank on the
  bike). Both guards still apply.

### 3. A ride on screen being lost / app restarting while the rider looks at it
- Covered by guards 1 and 2: an install restarts the app, so it only happens with the screen
  off or on Overview with nothing recording.
- Download time is the window in which a rider could start a ride. `OtaUpdater` now takes a
  `beforeInstall` check that runs after the download and before the commit, so guards 1 and 2
  are re-checked at the last moment. If it fails the file is deleted and the update waits.
- A stale journal file must not block updates forever: a file under 2 kB that has not been
  written to for 12 hours (a ride that began but never recorded) is treated as stale. The screen
  guard still applies in that case.

### 4. Wi-Fi left on
- Before turning Wi-Fi on, the auto-off flag (`WifiController.setAutoOffPending`) is set. If the
  process dies mid-check, `RideRecorderService.onCreate` already switches Wi-Fi off when it finds
  the flag. In every normal exit the job switches it off in a `finally`.
- When the install is committed the flag stays set on purpose: the app restarts and
  `BootAndUpdateReceiver` consumes it. Same mechanism the phone-triggered update uses.
- If the rider had Wi-Fi on already, it is never touched and the flag is never set.
- If another update (from the phone) is running, this job leaves Wi-Fi alone and stops.

### 5. Battery drain from checking
- Only while charging. One GitHub request about every 12 hours. The Wi-Fi wait is capped at 45 s.
  The job does nothing when the conditions are not met. A failed attempt retries after 3 hours at
  the earliest, so a unit charged in a car park with no Wi-Fi costs at most 45 s of radio per 3 h
  of charging.

### 6. GitHub rate limit (60 per hour, unauthenticated, per IP)
- Two or three requests per check, once per 12 hours, so the unit's own use is tiny. A shared
  network (many units or people behind one address) can still hit the limit: HTTP 403 or 429 is
  recorded as "GitHub busy", counts as a completed check (12 hour wait), and is not retried
  sooner. No token is used or stored.

### 7. Partial downloads
- `OtaUpdater` writes to a cache file and checks the SHA-256 of the whole file before install;
  a cut-off download fails the checksum and is deleted. The file is overwritten at the start of
  every download, so a half file from an earlier run is never used.
- The asset's declared size is checked against free storage first (twice the size plus 20 MB)
  and against the 96 MB limit in `OtaUpdater`.

### 8. SHA-256 mismatch, missing checksum
- No `form-headunit.apk.sha256` asset, or one that does not hold a 64-character hex value: the
  update is refused ("no checksum"). Mismatch: `OtaUpdater` refuses and deletes the file; this
  counts as an attempt.

### 9. Same or older version
- Tags are parsed as numbers (`1.0.13` is below `1.0.20`; a leading `v` is dropped). A tag that
  is not plain dotted numbers (for example a pre-release suffix) is refused. Only a strictly
  newer version is downloaded. `OtaUpdater` then checks versionCode again on the real file.

### 10. No saved Wi-Fi / out of range
- Wi-Fi is turned on and given 45 s to get validated internet. If it does not, Wi-Fi goes back
  off and the result is "no Wi-Fi" (retry in 3 hours of charging). The unit never creates or
  changes saved networks.

### 11. Captive portals
- "Validated" internet (Android's own connectivity check) is required, so a hotel or cafe
  sign-in page is a "no Wi-Fi" result and nothing is downloaded. Responses are also required to
  be JSON from the API and a 64-hex checksum, so a portal page that slips through cannot be
  mistaken for a release.

### 12. Clock wrong
- Units run without network time. If the wall clock is before 2024-01-01 (not yet set from GPS),
  TLS would fail anyway, so the check is skipped without turning Wi-Fi on.
- The 12 hour spacing uses the monotonic clock within one boot (immune to the clock being
  corrected), and the wall clock across reboots. A wall clock that went backwards counts as due,
  so a wrong clock can cause one extra check, never a permanent block.
- The "checked 2 h ago" text uses the same rule.

### 13. Other
- Two checks at once: one in-process flag; the second returns at once.
- Job stopped by Android (unplugged): the worker notices at its next step, switches Wi-Fi off and
  stops. A download already in `OtaUpdater` finishes, and is still subject to guards 1 and 2.
- Job lost after an app update or boot: scheduled again at app start (`AutoUpdater.ensureScheduled`),
  and persisted across reboots.
- Hostile or wrong download links: https only, URLs taken only from the release's own assets
  named exactly `form-headunit.apk` and `form-headunit.apk.sha256`, JSON capped at 512 kB.
- The result is the single value `Outcome`, saved with the time of the check.
