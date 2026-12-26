# Permissions, foreground service declaration and Data safety

For the public app, **dreyev VLink** (`com.dreyev.vlink`), as of 1.0.99. The AA app stays on internal
testing and also has Gemini, so don't copy these answers to it if it ever leaves that track.

## Why each permission is needed

Paste these where Play Console asks, and use them in the privacy policy.

| Permission | Why |
|---|---|
| `BLUETOOTH_CONNECT` (Android 12+), `BLUETOOTH` / `BLUETOOTH_ADMIN` (Android 11 and older) | Connect to the OBD-II Bluetooth adapter the user paired. |
| `BLUETOOTH_SCAN` (flagged `neverForLocation`) | Find BLE OBD-II adapters nearby. Scan results are never used to work out location. |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | Show GPS speed, heading, altitude and the drive trace next to the car's own data. On Android 9–11 the system also requires location for Bluetooth LE scans. Only while the app or its dashboard service is running; the app does not request background location. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Keep the link to the adapter alive with a visible notification while the screen is off or the user switches apps. |
| `FOREGROUND_SERVICE_LOCATION` | Keep phone GPS readings going during that same session (speed comparison, trace, trip logs). |
| `POST_NOTIFICATIONS` | Show the required "connected to adapter" notification for the foreground service. |
| `WRITE_EXTERNAL_STORAGE` (Android 9 only, `maxSdkVersion 28`) | Copy trip and signal-finder logs to Downloads/dreyev-vlink. Android 10+ uses MediaStore and needs no storage permission. |
| `INTERNET`, `ACCESS_NETWORK_STATE` | Load Google Maps tiles, and posted speed limits from OpenStreetMap servers. |
| `CAMERA` | Optional. Rear camera: vehicles, people and signs ahead, close calls, event clips. Front camera (off by default): driver looking away or closing their eyes. Analyzed on the phone. |
| `FOREGROUND_SERVICE_CAMERA` | Keep that analysis running during a trip when another page or app is on screen, or the screen is off. |
| `RECORD_AUDIO` | Optional. Voice commands after tapping the mic, or "Hey Drive" if the user turns it on. Speech is turned into text by the phone's own speech service. |
| `ACTIVITY_RECOGNITION` | Notice that a drive started, to connect to the adapter. |
| `RECEIVE_BOOT_COMPLETED` | Optional "Start when the phone starts" setting (off by default), and to re-enable drive detection after a restart. |
| `WAKE_LOCK` | Keep connection retries going for a few minutes when the car's Bluetooth appears. |

The app does **not** request `ACCESS_BACKGROUND_LOCATION`, contacts, or broad storage access.

## Foreground service declaration

Play Console › App content › **Foreground service permissions**. Declare all three types:

**Connected device**
* Task: "Maintains the Bluetooth connection to the user's OBD-II adapter and reads live car data while the dashboard runs with the screen off or in the background."
* User impact if deferred/interrupted: "Live gauges and trip logs would stop and the adapter would disconnect mid-drive."
* How it starts: the user taps Connect once and picks the adapter. After that the app reconnects to that adapter by itself when it is opened, when the car's Bluetooth connects or when a drive is detected. A persistent notification shows while it runs.
* Use case: Continuous data transfer to an external device (car).

**Location**
* Task: "Reads phone GPS speed, heading and position during a drive session, to compare with the car's speed and record the drive trace."
* Same impact/initiation as above.

**Camera**
* Task: "During a trip, analyzes the road ahead on the phone to log close calls and, if the user turned it on, saves short event clips. Optional: needs camera permission and the Road camera setting."
* User impact: "Close calls and clips in the middle of a drive would be missed."
* Use case: Background camera streaming, or **Other** with "dash camera". The video must show the user turning on the camera.

Play asks for a short video link for each. Record a 30-second screen capture (Demo mode is fine): open app → Connect/Demo → notification appears → go to home screen → gauges keep updating when you come back. Upload as an unlisted YouTube video and paste the link.

## Data safety form

Play defines "collected" as data sent off the device. Data that stays on the phone (settings, logs in Downloads, the VIN) is not collected. Android's own backup to the user's Google account is also exempt.

### Current app (use this)

* Does your app collect or share user data? **Yes** (through Google Maps, OpenStreetMap and the speech service)
* Is all data encrypted in transit? **Yes** (HTTPS)
* Can users request deletion? **No**: there is no account and nothing on a server of ours. Uninstalling removes what the app stores.

| Data type | Collected | Shared | Optional | Purpose | Why |
|---|---|---|---|---|---|
| Location › Approximate location | Yes | Yes | No | App functionality | Map requests to Google, and speed limit requests to OpenStreetMap servers (an area about 5 km wide). |
| Audio › Voice or sound recordings | Yes, processed ephemerally | No | Yes | App functionality | The phone's speech service, usually Google's, may process voice commands online. Cautious answer: the app itself doesn't upload audio. |
| App activity › App interactions | Yes | No | No | Analytics | Maps SDK: map panning and zooming. |
| App info and performance › Crash logs, Diagnostics | Yes | No | No | Analytics | Maps SDK crash and usage metrics. |
| Device or other IDs | Yes | No | No | Analytics | Maps SDK's own pseudonymous identifier. |

Source for the Maps rows: [Google's Maps SDK disclosure](https://developers.google.com/maps/documentation/android-sdk/play-data-disclosure).
Check it again before submitting.

* Precise location, photos and videos, VIN, car data and driver attention: **not** collected; they stay on the phone.
* If Gemini is ever added to the public app, this form and the privacy policy must change first.

## Other App content answers

* Ads: **No ads**
* Target audience: **18 and over** (drivers)
* Content rating questionnaire: category **Utility, Productivity, Communication, or Other**; answer **No** to violence, sexuality, language, controlled substances, gambling, user interaction/sharing, location sharing with other users, and digital purchases. Expected rating: Everyone / PEGI 3.
* News app: No. Government app: No. Financial features: None. Health: the Health apps form is mandatory for every app. The cabin camera estimates sleepiness for driving, which is not a medical feature; read the form's choices with that in mind.
* COVID-19 contact tracing: No.
