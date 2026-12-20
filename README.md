# Mapy.com on Pebble

Turn-by-turn instructions from the Mapy.com Android app on a Pebble (built for
Pebble Time 2 / emery; also builds for basalt, diorite, flint).

Mapy.com has no public navigation API, so this works in two parts:

- `android/` - companion app. A notification listener reads the ongoing Mapy.com
  navigation notification (texts + the turn-arrow image), and sends it to the
  watch with PebbleKit Android 2. It also starts navigation to saved places when
  asked by the watch.
- `watch/` - C watchapp. Shows the arrow, distance to the maneuver, street /
  instruction, trip summary and the time. SELECT opens the list of saved places;
  UP/DOWN force a refresh.

## Build & install

    cd watch && pebble build            # -> build/watch.pbw
    pebble install --phone <phone-ip>   # or open the .pbw with the Pebble app

    cd android && gradle :app:assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

Then open "Mapy Pebble" on the phone and:

1. Grant notification access.
2. Press "Send test instruction to watch" - the watchapp should open and show a
   left turn.
3. Optional: allow "display over other apps" so a place picked on the watch
   starts navigation directly (otherwise you get a notification to tap).
4. Add places (coordinates such as `50.0812N, 14.4213E` start navigation
   immediately; an address opens a Mapy.com search).

## If the watch shows the wrong thing

The layout of the Mapy.com notification is not documented, so the fields are
picked heuristically (`Parsing.kt`, `IconMask.kt`, `NotificationReader.pickIcon`).
The "Notification inspector" at the bottom of the phone app shows every text and
image found in the notification and which one is sent. "Turn arrow source" and
"Invert the arrow image" cover the common mismatches; "Copy report" gives a text
dump for tuning the heuristics.

## Protocol

AppMessage keys are `10000 + index` of `messageKeys` in `watch/package.json`
(mirrored in `Relay.kt`). The icon is 1 bit per pixel, rows padded to a byte,
MSB first, at most 96x96. The watch says `Ready` (+ wanted `IconSize`) on start
and the phone answers with the full state and the place names.
