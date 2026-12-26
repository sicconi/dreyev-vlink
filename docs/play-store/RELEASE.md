# Releasing both apps to Google Play

One code base builds two apps:

| | dreyev VLink | dreyev VLink AA |
|---|---|---|
| Flavor | `play` | `sideload` |
| Package (can never change) | `com.dreyev.vlink` | `com.dreyev.vlink.sideload` |
| Play track | Public (production) | Internal testing only, up to 100 testers |
| Android Auto screens | No | Yes |
| Gemini questions, camera watches | No (the key would be readable in the download) | Yes |
| Lane model | Simple finder, off by default | TwinLiteNet (weights are for non-commercial use) |
| "Hey Drive" | Off by default, phone's speech recognizer | On by default, model trained on Roberto's voice |

## Making a change to both

Put it in `app/src/main` (or `obd-core`). Both apps get it at the next build; there is nothing to copy
or keep aligned. Only these places are specific to one app:

* `app/src/sideload/`: the Android Auto screens, the lane model and the voice model
* the `play` and `sideload` blocks in `app/build.gradle.kts`, read through `data/Edition.kt`
* `third_party_notices.txt` of each app (made by `tools/licenses`)

## Every release

1. Raise `versionCode` by 1 and set `versionName` in `app/build.gradle.kts`. Both apps use them.
2. `./gradlew :app:releaseBoth` (needs the upload key, `MAPS_API_KEY` and `GEMINI_API_KEY`, see below).
3. Upload each file from `app/build/outputs/release/` to its own app in Play Console:
   `dreyev-vlink-<version>-<code>.aab` and `dreyev-vlink-aa-<version>-<code>.aab`.

`releaseBoth` stops if a bundle is unsigned, if the public one contains Android Auto code, the Gemini
key or a testing-only model, or if the AA one is missing any of them.

## 1. Create your upload key (once)

Play App Signing keeps the real app-signing key at Google. You only keep an **upload key**. If you lose it, Google can reset it (Play Console › Test and release › App integrity), so it's not fatal, but keep it safe.

```
keytool -genkeypair -v -keystore ~/keys/dreyev-vlink-upload.jks \
  -alias upload -keyalg RSA -keysize 4096 -validity 10000
```

`keytool` ships with any JDK (Android Studio has one under `jbr/bin`). Pick a strong password and store it in a password manager. Back up the `.jks` file somewhere other than your laptop.

You can also do this in Android Studio: **Build › Generate Signed App Bundle or APK › Android App Bundle › Create new…**

## 2. Point the build at the key

Create `keystore.properties` in the repo root (it's git-ignored, never commit it):

```
storeFile=/Users/you/keys/dreyev-vlink-upload.jks
storePassword=…
keyAlias=upload
keyPassword=…
```

Or set the environment variables `VLINK_UPLOAD_STORE_FILE`, `VLINK_UPLOAD_STORE_PASSWORD`, `VLINK_UPLOAD_KEY_ALIAS`, `VLINK_UPLOAD_KEY_PASSWORD` (handy for CI). Without either, release builds come out unsigned and Play rejects them.

## 3. Google Maps key

The release AAB needs `MAPS_API_KEY` in `local.properties` (or the environment), like debug builds; without it the map shows a "needs a key" placeholder. In Google Cloud Console, restrict the key to **Maps SDK for Android** and to these apps:

* package `com.dreyev.vlink` + the SHA-1 of Google's **app signing key** (Play Console › Test and release › App integrity › App signing). Play re-signs your upload, so the upload key's SHA-1 alone won't work for users who install from Play.
* package `com.dreyev.vlink` + your upload key's SHA-1, and `com.dreyev.vlink.sideload` + the SHA-1 you sign the AA build with, for your own installs.

`keytool -list -v -keystore ~/keys/dreyev-vlink-upload.jks -alias upload` prints the upload key's SHA-1.

## Installing without Play

```
./gradlew :app:assemblePlayDebug       # public app
./gradlew :app:assembleSideloadDebug   # AA app
```

The two have different package names, so both can be installed at once. A debug build must be
uninstalled before installing the same app from Play, because the signatures differ.

## Target SDK

`targetSdk = 36` (Android 16). Google Play has required API 36 for new apps and updates since August 31, 2026. Expect to move to 37 around August 2027.

## Store graphics

* `docs/play-store/graphics/icon-512.png`: Play icon (512×512)
* `docs/play-store/graphics/feature-graphic-1024x500.png`: feature graphic
* `docs/play-store/screenshots/*.png`: phone screenshots, 500×1000 (2:1), rendered from the real UI with simulated data. The Map and Vehicle & GPS tabs aren't included (the renderer can't draw Google Maps); capture those on your phone. Regenerate with
  `VLINK_STORE_SHOTS=1 ./gradlew :app:testPlayDebugUnitTest --tests '*StoreScreenshotTest'`.
  Real screenshots from your phone (Power + Volume down) look sharper and are just as valid.
