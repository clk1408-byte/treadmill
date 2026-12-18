# Treadmill

Christian's own Android app for his **Horizon 7.0 AT** treadmill. It talks to the treadmill and a **Garmin heart-rate strap** directly over Bluetooth (no AT Zone, no accounts, no tracking) and uploads runs to **Strava** when you choose to.

## What it does
- Connects to the treadmill (standard Bluetooth FTMS) and the heart-rate strap at the same time.
- **App controls the treadmill**: set time, speed and incline; the app starts the belt, sets them, and stops it when the time is up. Speed and incline buttons on the live screen.
- **Or just record**: you use the console, the app records.
- Keeps recording when you switch to Zoom or another app (foreground service with a notification).
- **Crash-safe**: every second is written to the phone as it happens. If the app or phone stops, the run is offered back when you open the app (continue recording, save, or discard).
- At the end: **Upload to Strava** or **Don't upload**. Runs that aren't uploaded stay in History and can be uploaded later. FIT files can also be saved to Downloads.
- On Strava the run shows as a treadmill run with distance, pace, heart rate and the incline (as elevation and grade).

## Install on the Pixel
1. On the phone, open **github.com/clk1408-byte/treadmill**, go to the `apk` folder, tap **Treadmill.apk**, then **Download** (the "View raw" / download button).
2. Open the downloaded file and allow installing from your browser if Android asks.
3. Updates: download and install the new `Treadmill.apk` the same way; it installs over the old one and keeps your runs and settings.

## First-time setup
1. Open **Treadmill** and allow **Nearby devices** and **Notifications**.
2. **Force stop AT Zone** (Settings > Apps > AT Zone > Force stop): the treadmill takes only one app at a time.
3. Treadmill: turn it on, press a button on the console, then tap **Find** next to *Treadmill* and pick `HZ_7.0AT-05/-25_092C`.
4. Strap: put it on with wet contacts, tap **Find** next to *Heart-rate strap*, and pick the one starting with `HRM`. Keep your COROS watch away so it doesn't take the strap.
5. Strava (once):
   - On a computer, go to **strava.com/settings/api** and create an app: any name, category "Training", website `https://github.com/clk1408-byte/treadmill`, **Authorization Callback Domain: `localhost`**.
   - In the app: **Settings > Strava**, enter the **Client ID** and **Client Secret**, tap **Connect Strava**, and allow access (keep "Upload your activities" ticked).
6. Optional: **Settings > Phone > Let it run unrestricted in the background**.

## Notes
- The treadmill is only discoverable for a short time after it wakes up. If the app can't find it, press a button on the console.
- The console's emergency stop and safety key always work. The app never starts the belt unless you tap **Start** or **Resume**.
- Treadmill Bluetooth details: see the project note `treadmill-app/ble-profile.md`.

## Building
GitHub Actions builds `apk/Treadmill.apk` on every change to `android/` (workflow *Build Android app*) with the plain SDK tools (`android/build.sh`, no Gradle), and commits it with `apk/build-log.txt`. It first runs the core tests (`test/run.sh`): Bluetooth parsing, the workout journal, and the FIT file checked with an independent decoder.

Signing uses `android/treadmill-sideload.p12` (password `treadmill-sideload`), a throwaway key for sideloading. Keep the same key or updates won't install over the app.
