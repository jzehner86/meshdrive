# MeshDrive

Android app for drive-testing MeshCore coverage. It connects to a MeshCore companion radio
(built for the Elecrow ThinkNode M1) over Bluetooth LE, runs tests while you drive, and logs
every result with the phone's GPS position. It keeps running with the screen off as a
foreground service.

## What it tests

1. **Discover probe (active), every 60 s by default.** The app asks the radio to send a
   zero-hop "node discover" request. Every repeater in direct radio range answers with its
   key and the SNR it heard you at. The app records who answered, both SNRs (out and back)
   and RSSI. No answer is logged as a timeout.
2. **Everything heard (passive), all the time.** The companion firmware pushes every packet
   it decodes (`PUSH_CODE_LOG_RX_DATA`) with SNR and RSSI. The app logs each one, including the
   repeater you actually heard it from (`via`), and the name and position from any adverts.

GPS track points are logged every 5 s or 50 m, so roads with no coverage show up too.

## Log format

One JSON Lines file per drive in `Android/data/net.meshdrive.app/files/drives/`, in the
format the coverage map viewer reads (`coverage-viewer/drive-log-format.md` in the project
files). Use **Share all** in the app to send the logs to your computer or Drive.

## Viewing logs

Open the logs in the viewer at https://jzehner86.github.io/meshdrive/ (source in `viewer/`).
It maps coverage squares, where adverts were heard and how strong they were. See `viewer/README.md`.

## Using it

1. Close the official MeshCore app (the radio serves one app at a time).
2. Open MeshDrive, grant Bluetooth and location, tap **Find my radio** and pick the M1.
   It should already be paired with your phone. If not, Android asks for the radio's PIN.
3. Fill in the antenna setup, tap **Start drive**, and drive. Tap **Mark** to add a note for a spot.
4. Tap **Stop drive** (or Stop in the notification) at the end.

## Guesses to check on a real drive

- 60 s between probes. Repeaters answer at most 4 discovers per 2 minutes, shared with anyone
  else probing them, so the minimum is 30 s.
- 12 s reply window. Repeaters wait a random few seconds before answering.
- Repeaters on older firmware never answer discover. Passive logging still sees them.
- Discover needs companion firmware protocol v8 or newer. Older firmware falls back to passive only.

## Building

CI (`.github/workflows/build.yml`) runs the protocol unit tests and builds a debug APK, which
it uploads as a build artifact. Locally: Android Studio, or `gradle :app:assembleDebug` with
JDK 17 and the Android SDK (API 35).

Code layout:
- `protocol/` plain Kotlin: MeshCore companion frames, packet parsing, log lines. Unit tested.
- `app/` Android: `BleLink` (Nordic UART GATT), `DriveService` (test loop, GPS, log file),
  `MainActivity` (screen).
