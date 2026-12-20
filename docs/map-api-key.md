# Map on the watch: using your own Mapy.com API key

The map view (UP button on colour watches) shows a small map of where your
phone is. The phone downloads the picture from the Mapy.com map service, and
that service needs an API key. You can use your own.

## Getting a key

1. Go to <https://developer.mapy.com> and sign in.
2. Create a project and an API key for the REST API.
3. Copy the key.

The Basic tariff is free and includes 250,000 credits a month. One map picture
costs 4 credits, so that is about 62,000 pictures a month, far more than one
person presses a button. Check the current terms on the pricing page there.

## Entering it

1. Open **Mapy Pebble** on the phone.
2. Under "Map on the watch", paste the key into the **API key** field. It is
   saved as you type.
3. Tap **Allow location for the map** and grant location; when asked a second
   time, choose **Allow all the time**. The watch asks for the map while the
   phone app is in the background, and Android only allows that with this
   setting.
4. Optionally pick the map style (outdoor, basic, aerial, winter).

The status at the top of the app says "Map ready" when both are in place.

## Using it

- **UP** on the main screen opens the map.
- In the map: **UP/DOWN** zoom in and out, **SELECT** reloads, **BACK** returns.
- The picture arrives row by row; a full screen takes roughly ten seconds.

## If it does not work

The watch shows the reason in a box:

| Message | Meaning |
| --- | --- |
| Map needs a Mapy.com API key | No key entered and none built into the app |
| Mapy.com API key rejected | The key is wrong, disabled, or not allowed for the REST API |
| Allow location "all the time" | Location is missing or only allowed while the app is open |
| No position yet | The phone has no location fix; try again outdoors |
| Map server error NNN | The map service answered with that HTTP status |

`adb logcat -s MapyPebble` on a connected computer shows the same messages.

## Your key and your data

- A key you enter stays on your phone, in the app's private settings. It is
  sent only to `api.mapy.com`, with each map request.
- Each request contains your position (to centre the map), the picture size,
  the zoom and the map style. Nothing else.
- A key you enter always takes priority over a key built into the app.

## For people building the app

A key can be built into the APK so the map works without setup: put
`mapy.apiKey=YOUR_KEY` into `android/local.properties` (not in git) and
rebuild. Anyone can extract a key from an APK, so use one created only for
this app.
