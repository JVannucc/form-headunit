# Ride assists: how each one can fail

Written before the code, as the house rule asks. Every guard in the code names the line here it
answers (for example "A3"). Files: `service/RideRecorderService.kt`, `sensors/BleSensorManager.kt`,
`sync/LocalStore.kt`, `model/RideModels.kt`.

## A. Workout steps are the laps

1. An empty lap at the very start: closing a lap when the first step "begins" at second 0 would
   save a 0-second lap 1.
2. Off-by-one seconds: if the lap closes before the boundary second is recorded, step 1's lap gets
   one second too few and every later lap one too many. Each step lap must hold exactly its
   step's seconds.
3. The last step never closes: today the step block is skipped once the workout is finished, so
   the last step and the riding after it would merge into one lap.
4. The last step closes more than once: "finished" stays true every second after the end, so a
   lap per second would be cut.
5. An empty trailing lap: a rider who finishes the ride right as the workout ends (or stops and
   then finishes) would save a final lap with no samples. The summary already leaves that lap
   out, so the saved ride would differ from what the rider read.
6. Pause, auto-pause and the summary screen moving the workout on: steps must only advance on
   recorded seconds, or a step would end while the rider is stopped and its lap would be wrong.
7. The manual lap button stops working, or a manual lap resets the step timing. It must still cut
   a lap, and the step's own lap end must still come at the step boundary.
8. Steps of zero length, or a jump over several steps in one second: must close one lap, not
   several empty ones.
9. Lost laps after a crash: a step lap must reach the crash-recovery journal like a manual lap.
10. Wrong FIT lap_trigger: step laps must be written as 1 (time), not 0 (manual).
11. State left over from the last ride: the step position must be reset at every start, and a ride
    without a workout must never look like one in progress.

## B. Auto-lap every N km (free rides only)

1. A stored value other than 0, 1, 5 or 10 (old build, corrupt prefs) giving laps every 3 km or
   every 0 km (a lap per second).
2. Auto-lap on a workout ride: the rider wants the workout's steps as laps and nothing else, also
   after the workout has ended.
3. A manual lap resetting the grid: laps must stay at 5, 10, 15 km of ride distance.
4. A GPS jump or gap that crosses two multiples in one second: must cut one lap and move on to the
   next multiple above the distance, not cut empty laps to catch up.
5. Laps while paused or on the summary: distance does not grow then, but the check must not run
   either.
6. Off by one sample: the lap must close after the second's sample is recorded, so the lap's
   distance and its samples agree.
7. Changing the setting mid-ride: must take effect from the current distance, not cut a lap for
   every multiple already passed.
8. Indoor rides with no GPS distance: must simply never cut a lap.
9. Lost laps after a crash: same as A9.
10. Wrong FIT lap_trigger: must be 2 (distance).

## C. "Forgot to start?"

1. False prompt in a car, bus or train: anything over 4 m/s for a minute looks like riding.
   Seconds faster than 25 m/s do not count as riding (a motorway trip never prompts); slower
   vehicles can still prompt, and Dismiss covers that.
2. False prompt from GPS drift: a parked unit can report jumps and speed spikes. Only fixes of
   usable accuracy (25 m or better, the recorder's own limit) count, and 60 separate seconds of
   the last 75 must be at riding speed.
3. Duplicate or out-of-order fixes counted twice: at most one fix per second is kept, and a fix
   older than the last kept one is dropped.
4. Prompting during a ride, on the summary, or right after Start: the watcher must be reset by
   every ride start and must not look at fixes while a ride exists.
5. Prompting on an indoor ride type: never, and switching to indoor drops any offer.
6. Prompting in standby: the GPS is off then, but a stale offer must also not survive a standby,
   and the fix buffer must be emptied (memory only).
7. Battery: no new GPS requests, no extra wake-ups. Only the fixes the idle GPS already delivers
   are used, and at most 3 minutes of them are kept.
8. Memory growth: the buffer must be trimmed to 3 minutes on every fix.
9. Backfill breaking the FIT file: buffered records must come before the first live record,
   strictly increasing, and never two records in the same FIT second; the ride start must be
   the first buffered fix's time.
10. Wall-clock jumps while buffering: the idle unit sets its clock from GPS, so a fix stamped with
    the wall clock before the jump would land minutes or hours off. Fixes are timed on the
    monotonic clock and converted to wall time once, at accept.
11. Distance counted twice, or a gap at the join: the buffered distance must be measured with the
    same filters as live riding (1 m anchor, 38 m/s cap, standing-still noise), and the first
    live fix must measure from the last buffered one.
12. Backfill disagreeing with itself: the live lap, the saved lap, moving time and the record
    count must all agree (one record per buffered second, each added to the lap totals).
13. Grade spike after accept: the grade window must start at the end of the backfill, not at
    distance 0 with today's altitude.
14. Crash-recovery: the buffered records must reach the journal at once, not after 30 s.
15. The offer drifting past the buffer: while an offer stays open longer than 3 minutes, the
    shown "riding since" must follow the oldest fix still kept.
16. A stale offer after the rider stops: an offer is withdrawn after 2 minutes stopped.
17. Accept racing the offer: a tap on an offer that was just withdrawn, or a double tap, must not
    start a ride over another or start one without telling the screen. Accept returns whether it
    started a ride.
18. Dismiss not holding: no prompt for 15 minutes, and then not until a 2-minute stop (all fixes
    under 1 m/s, no gap over 15 s) that lies after the 15 minutes.
19. Dismiss holding forever: the unit sleeps 30 s after the last touch outside a ride, so the
    2-minute stop is often never seen. After 30 minutes without a single fix (asleep, indoors),
    the dismissed ride is taken to be over.
20. Riding start picked wrong: the ride began at the first moving fix after the last stop of 10 s
    or more (or the oldest fix kept), not at an old parked fix and not at the 75-second window.
21. Sensor data in the backfill: HR, power and cadence were not being recorded, so buffered
    records carry GPS data only; totals and laps stay consistent with the records.
22. Ascent: the barometer only counts climbing while a ride is accumulating, so ascent of the
    buffered minutes is not in the ride. Accepted and stated.
23. Detection rarely completing: with the unit's 30 s screen timeout on Overview, it goes to
    standby before 60 s of riding can be seen, unless the screen is kept on. Stated for the lead.

## D. Sensor battery levels

1. Two GATT operations in flight at once: Android drops the second. Battery subscribe and read go
   on the same one-at-a-time queue as the measurement subscriptions, each started only after the
   last one's callback.
2. A queue that stalls: if starting an operation fails (no callback will come), the queue must
   move on, or the link never reaches the low-power interval.
3. Losing the low-power connection priority: it must still be asked once, after the last
   operation is answered.
4. Battery operations before measurement notifications: the data the ride needs comes first.
5. Sensors without the Battery service, or with a level that cannot be read or notified: no
   level, no warning, no error.
6. Out-of-range values (over 100): ignored.
7. A stale level after a disconnect: removed when that link drops and on standby.
8. Two sensors of one role (two power meters): the role shows the lowest level of those linked.
9. Warning spam: each role warns once per ride, the first time it is at or below 15 %. A level
   that bounces 15/16/15 does not warn again. All low sensors go in one line, lowest first.
10. A warning that never goes away: it shows for 30 s, and the alert dismiss clears it.
11. A warning carried into the next ride, or shown with no ride: reset at every start, cleared at
    finish and discard.
12. Radar, camera and unknown roles: not read (the brief names HR, power and speed/cadence).
13. Callbacks on the Bluetooth thread racing the 1 Hz loop: levels live in a concurrent map.
14. Android 13 calls the new read callback and older versions the old one: both are handled, and
    neither runs twice.
