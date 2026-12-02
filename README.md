# SkyShield – home air-awareness assistant (Android)

SkyShield uses the phone camera, an on-device AI model, GPS, the compass/orientation sensor and a public ADS-B
aircraft feed to help you notice aircraft and other flying objects around your home. It is an **awareness aid, not a
certified warning system**.

## Testing status – read this first
This project was written without access to an Android SDK, so **it has not been compiled, installed or run yet**.
Nothing here has been tested on a phone. Expect that the first build may need small fixes; if the GitHub build fails,
copy the red error text and ask for a fix. The detection logic is real (no simulated or fake detections anywhere).

## Get the APKs (no coding needed) – GitHub builds them for you
1. Create a free account at github.com and make a **new private repository** (e.g. `SkyShield`).
2. Upload everything from this folder (including the hidden `.github` folder) – "Add file → Upload files".
   If `.github/workflows/build-apk.yml` does not appear, use "Add file → Create new file", type the name
   `.github/workflows/build-apk.yml` and paste the file's contents.
3. Open the **Actions** tab → "Build SkyShield APKs" → wait ~10 minutes for the green tick
   (if it did not start, click it and press **Run workflow**).
4. Open the finished run → **Artifacts → SkyShield-APKs** → download the zip. It contains
   `app-debug.apk` and `app-release.apk`.
5. Copy an APK to the phone, open it, and allow "install unknown apps" for your file manager/browser when asked.
   Use the **debug** APK first for testing.

The release APK is signed with a throw-away key generated during the build (fine for sideloading). Each build gets a
different key, so uninstall the old app before installing a new build, or add your own keystore as repository secrets
`SKYSHIELD_KEYSTORE_B64`, `SKYSHIELD_STORE_PASS`, `SKYSHIELD_KEY_ALIAS`, `SKYSHIELD_KEY_PASS`.

## Build with Android Studio instead
Open this folder in Android Studio (Ladybug or newer, JDK 17) → let Gradle sync (needs internet; the first build
downloads the ~13 MB detection model automatically) → Build → Build APK(s). Or from a terminal with Gradle 8.9:
`gradle assembleDebug assembleRelease`.

## Using the app
Grant camera, location and notification permission. Hold the phone upright pointing at the sky (or prop it on a
window sill). The screen stays on while monitoring. First calibrate the compass by waving the phone in a figure-8.

Tabs: **Live** (camera, boxes, confidence, mini sky-plot, alert banner, zoom, pause), **Radar** (large sky plot),
**History** (alerts with screenshots and explanations, detections), **Status** (GPS, compass, camera, model, ADS-B),
**Settings**.

Visual detections (filled circles) and aircraft reported by the ADS-B feed (triangles) are always shown separately.

## Alert levels
| Level | Meaning |
|---|---|
| INFO | Normal activity: a visually detected plane that lines up with an ADS-B aircraft, a plane seen while ADS-B is unavailable (marked unverified), or a military-flagged aircraft nearby per the feed |
| CAUTION | Camera sees an object that matches no known aircraft (any drone/kite/unknown object, or a plane with no ADS-B match while the feed is live) |
| WARNING | Unusual visible movement: very fast apparent angular speed with no ADS-B match, or repeated sharp direction reversals |
| CRITICAL | Only from reliable external data: an aircraft within 15 km whose transponder broadcasts an emergency squawk (7500/7600/7700). The camera alone can never raise CRITICAL, and never labels anything a missile |

Every alert records time, method (camera vs ADS-B), classification, confidence, direction, a screenshot (optional)
and a plain-language statement of uncertainty. A track is alerted once per level; similar alerts within 20 s and 25°
are suppressed.

## Honest limitations
* **The built-in model (EfficientDet-Lite0, COCO) knows "airplane", "bird" and "kite" – not drones, helicopters or
  missiles.** It only sees objects that are reasonably large in the picture (the model works at 320×320 pixels), so
  a distant jet or a small drone will usually be missed. Use the zoom slider to help.
* To detect drones/helicopters you need a model trained for them. Any TFLite *object-detection* model with metadata
  placed at `Android/data/app.skyshield/files/custom_model.tflite` (copy with a USB cable) is used automatically;
  its class names containing "drone", "helicopter", "missile/rocket", "aircraft" etc. are mapped to alert classes.
* Bearings come from the phone compass and an estimated field of view; expect several degrees of error
  (adjust the FOV in Settings if boxes and the radar disagree). Altitude of ADS-B aircraft uses GPS/barometric
  altitude and has errors, so the camera/ADS-B match is approximate.
* ADS-B shows only aircraft that broadcast and are covered by community receivers. Many military aircraft, drones and
  all missiles do not appear. Feeds: airplanes.live (non-commercial use, 1 request/s) with adsb.fi as fallback.
* Wi-Fi, Bluetooth and ordinary phone radio cannot detect drones or missiles, and this app does not pretend to; it
  never transmits, jams, spoofs or intercepts radio signals.
* Monitoring runs only while the app is open on screen. Android does not let normal apps keep using the camera in the
  background; a foreground-service mode is not implemented.
* Camera detection needs daylight/twilight and a clear view; it will not work through cloud, at night or through glass
  reflections reliably.
* Do not rely on this for safety. Follow official civil-defence warnings.

## Privacy
Camera frames are analysed on the phone and never uploaded. The only network traffic is the ADS-B request, which sends
your approximate position (rounded to 4 decimals) to the feed provider. History and screenshots stay in the app's
private storage; Settings → "Clear history" deletes them.

## Code map
`MainActivity` UI + CameraX pipeline · `Detector` MediaPipe/TFLite · `Tracker` multi-object tracking + angular motion ·
`AlertEngine` levels, dedupe, screenshots · `AdsbClient` public feeds · `SensorHub` GPS + orientation ·
`RadarView`/`OverlayView` drawing · `Store` history (JSON lines).
