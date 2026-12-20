# Mapy.com on Pebble

Turn-by-turn instructions from the Mapy.com Android app on a Pebble. Built for
Pebble Time 2 (emery); also builds for basalt, diorite and flint.

Mapy.com has no public navigation API, so this works in two parts:

- `android/` — companion app. A notification listener reads the ongoing
  Mapy.com navigation notification (texts and the turn-arrow image) and sends
  it to the watch with PebbleKit Android 2. It also starts navigation to saved
  places when the watch asks.
- `watch/` — C watchapp. Shows the arrow, the distance to the maneuver, the
  street, the remaining time and distance, and the clock.

## What it does

- Opens the watchapp when navigation starts (optional).
- Vibrates on a new maneuver and again a set distance before it (both optional).
- SELECT on the watch lists your saved places; picking one starts navigation on
  the phone. While navigating, the first row is "Stop navigation". Holding
  SELECT asks the phone for a fresh copy of everything.
- DOWN switches the bottom bar between time/distance left and arrival time. A
  thin line along the bar shows trip progress.
- UP (colour watches) shows a map of the phone's position, also with the
  phone's screen off; UP/DOWN zoom, SELECT reloads. It needs a Mapy.com REST
  API key (free at developer.mapy.com), either typed into the phone app or
  built into the APK with `mapy.apiKey=...` in `android/local.properties`,
  and location allowed "all the time". See
  [docs/map-api-key.md](docs/map-api-key.md).
- Goes back to the watchface when a navigation that opened the app ends
  (optional).
- Mapy.com's activity tracker is shown when no navigation is running.
- While Mapy.com recalculates the route the watch says so and stays quiet.
- If the phone drops out, the bottom bar turns red and says "No phone"; the
  watch resynchronises by itself when the link is back.

## Build and install

    cd watch && pebble build                 # -> build/watch.pbw
    cd android && ./gradlew :app:assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

Installing the watchapp: either `pebble install --phone <ip>` (needs the
developer connection enabled in the Pebble app), or over USB:

    adb push watch/build/watch.pbw /sdcard/Download/mapy-pebble.pbw
    # then tap the file on the phone and open it with the Pebble app

Needs the Core Devices Pebble app 1.0.7.7 or newer on the phone. The Android
project compiles against platform 37 because the PebbleKit library requires it.

Then open "Mapy Pebble" on the phone:

1. Grant notification access. This is the "read notifications of other apps"
   setting, not the "allow notifications" prompt. From a PC it can also be set
   with `adb shell cmd notification allow_listener
   com.mapypebble.companion/com.mapypebble.companion.NavListenerService`.
2. Press "Send test instruction to watch" — the watchapp should open and show a
   left turn.
3. Add places. Coordinates such as `50.0812N, 14.4213E` start navigation
   immediately; an address only opens a Mapy.com search.
4. Optional: allow "display over other apps" so a place picked on the watch
   opens Mapy.com directly. A tap-to-start notification is posted either way,
   in case Android blocks the direct start.

## What the Mapy.com notification looks like

Captured from Mapy.com on Android 17 (channel `1_NavigationChannel`, standard
`ProgressStyle` template, no custom layout):

| Field | Content |
| --- | --- |
| title | distance to the maneuver, e.g. `40 m` |
| text, line 1 | street to turn onto (may be empty) |
| text, line 2 | `21:28 příjezd • 46 min • 78 km` |
| large icon | 135×135 bitmap of the turn arrow |
| while recalculating | title `-1 m`, text `Přepočítávám trasu…` |

Only the navigation channel is read for Mapy.com; its activity tracker and map
downloads also post ongoing notifications with distances in them.

The parsing is heuristic (`Parsing.kt`, `IconMask.kt`,
`NotificationReader.pickIcon`) and is covered by unit tests built from these
captures. If Mapy.com changes its notification, the "Notification inspector" at
the bottom of the phone app shows every text and image it found and which ones
are sent; "Copy report" gives a text dump. `adb logcat -s MapyPebble` shows the
parsed fields and the result of every send.

Other navigation apps can be added to the package list in the settings; they
are recognised by an ongoing notification in the navigation category, on a
channel named like "navigation", or containing a distance. None has been
tested.

## Protocol

AppMessage keys are `10000 + index` of `messageKeys` in `watch/package.json`
(mirrored in `Relay.kt`).

- Watch → phone: `Ready` (protocol version) with `IconSize` on start, after a
  reconnect, and when nothing arrived for 90 s during navigation;
  `NavigateTo` (index of a place); `Command` (1 = stop navigation);
  `MapRequest` (request id, 0 cancels) with `MapW`, `MapH`, `MapZoom`.
- Phone → watch: `NavState` (0 clears everything), `Distance`, `Instruction`,
  `Info`, `IconW`/`IconH`/`IconData`, `Places` (newline separated), `Vibe`
  (1 short, 2 double), `Eta`, `Progress` (percent, -1 unknown). Only changed
  fields are sent.
- Map: `MapRequest` (echoed id) with `MapOffset` + `MapData` chunks of one byte
  per pixel in Pebble's colour format, row by row, or `MapError` (text).
- The icon is 1 bit per pixel, rows padded to a byte, most significant bit
  first, at most 96×96.

## Not verified

- The "No phone" bar on a real watch: the emulator's Bluetooth toggle does not
  work with this SDK, so only its drawing was checked.
- Starting and stopping navigation from the watch on a real phone.
- The map against the real Mapy.com API (no key was available); the transfer
  and drawing were checked in the emulator with a test pattern.
- The activity tracker screen: its notification has not been captured yet, so
  the parsing is a guess.
- The progress line: Mapy.com's notification carries a progress value, but it
  was only ever seen at 0.
- Routes longer than an hour, arrival, and imperial units: the summary formats
  are guessed (`1:46 h` and `1 h 46 min` are both handled).
