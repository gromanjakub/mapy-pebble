# Pebble appstore listing

Everything `pebble publish` needs for the watchapp:

- `description.txt` — listing text
- `icon_small.png` (80×80), `icon_large.png` (144×144)
- `screenshots/` — one set per platform; the file name prefix is the platform
- `publish.sh` — `pebble login` once, then `./publish.sh --release-notes "..."`

Before the first publish:

1. **Companion app.** The listing has to tell people where to get the Android
   app. `companionApp.android.url` in `watch/package.json` points at the GitHub
   repository, which is private: make it public and attach a release-signed
   APK to a GitHub release. Signing is set up in `android/app/build.gradle.kts`;
   it needs `android/keystore.properties` (not in git) with `storeFile`,
   `storePassword`, `keyAlias`, `keyPassword`, then
   `./gradlew :app:assembleRelease`. Create the key once with
   `keytool -genkeypair -v -keystore release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias mapypebble`
   and keep it: updates must be signed with the same key.
2. **Screenshots** were made in the emulator with sample data
   (`250 m · Vinohradská`). Add a map screenshot once the map looks right on a
   real watch.
3. Android may refuse to enable the accessibility service of an app installed
   from an APK ("restricted setting"); people then have to allow restricted
   settings for the app in its App info page. Worth a line in the listing or
   the repository README once confirmed.
