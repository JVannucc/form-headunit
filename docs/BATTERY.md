# Battery

What the head unit does to last, and how to measure it again.

## Measured: 1.0.12 → 1.0.13

Same emulator, same script (`scripts/battery/measure.sh <label> 300 120 300`): a 5-minute ride at
29 km/h with the screen on, 1 minute of the same with the screen off, 2 minutes on Overview not
moving, then 5 minutes of standby. CPU is the app's own CPU time over the time window.

| Mode | 1.0.12 CPU | 1.0.13 CPU | Change | Frames drawn |
|---|---|---|---|---|
| Riding, screen on | 1.58 % | 1.06 % | −33 % | 1 fps both (one draw per GPS second) |
| Riding, screen off | 1.34 % | 0.61 % | −54 % | 0 both |
| Overview, not riding | 0.37 % | 0.11 % | −70 % | 57 → 0 |
| Standby | 0.00 % | 0.00 % | none | GPS off, no wake locks, both |

The ride recorded during each run passes the FIT check (header, CRCs, every message, timer
events): 371 records on 1.0.12, 372 on 1.0.13. Both files ended byte-for-byte valid; 1.0.13 no
longer records a stop/start in the first seconds while GPS warms up.

An emulator shows CPU and redraws, not milliamps. The screen and GPS are most of a real phone's
drain, so the screen and GPS changes below count for more on the bike than these numbers show.

## What 1.0.13 does

Screen
- Dims to near black after 90 s stopped (30 s paused) on the ride screen, and lets the screen
  turn off 3 minutes later. Any touch, moving again, power or cadence, or an alert brings it back.
  Settings: `dimOnSteady` (on by default).
- Draws nothing while the screen is off; binds only the visible ride page; skips views whose
  numbers did not change; the map projects its route once and moves it with a matrix.

GPS and sensors
- No GPS and no crash detector on indoor rides.
- GPS stops after 60 s of a manual pause or on the ride summary, and starts again on resume.
- GPS and the barometer wait 8 s after the unit wakes, so a glance at the clock does not start them.
- Crash detection samples in batches, and sleeps after 2 minutes without moving.
- The ride tick slows to every 2 s when nothing is recording.
- Ride data reaches storage every 30 s instead of every second (laps, pauses and finish still
  force it).
- A sensor search stops itself after 40 s; sensors that never answered stop being retried.
- The action camera stops retrying after 10 failed attempts until the next wake or ride.

Radio
- Bluetooth advertises about once a second at medium power instead of several times a second at
  high power, and not at all while the rider's phone is linked.
- The phone link and sensor links sit at the low-power connection interval.
- The trainer remote polls once a second (twice for 5 s after a button press), not at all with the
  screen off, and turns Wi-Fi on only while it is open.

Phone settings (`device/PowerPolicy.kt`, applied at start-up when the app is Device Owner)
- Android's own battery saver stays off (it cuts GPS whenever the screen is off, mid-ride); the
  app does the saving itself. No Wi-Fi or Bluetooth background scanning, no lift-to-wake or ambient
  display, 60 Hz, no touch sounds or haptics, a 30 s screen timeout outside rides.
- Most of these are secure settings: the app can only write them after the installer grants
  `WRITE_SECURE_SETTINGS`. A unit updated over the air keeps working but only gets the screen
  timeout until it is set up again with the 1.0.13 installer. The installer also turns off NFC and
  the phone's own apps that wake it up.
- `ReleaseKioskReceiver` and `installer/restore-mac.command` put every setting back.

## Measuring again

On the emulator only, never a phone on USB:

```
scripts/battery/measure.sh after-change 300 120 300
```

Results go to `scripts/battery/results/` (not committed). Compare against the table above.
