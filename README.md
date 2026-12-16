# Datra Capture for Android

A Kotlin and Jetpack Compose prototype for recording a multi-camera Trinet take on a USB-host Android phone. It uses the Android Trinet SDK 0.5.3 bundled under `app/libs/`. The app opens a USB device and recorder per camera.

## Build and install

Open this folder in Android Studio with JDK 17 or 21 and Android SDK Platform 35 and Build Tools 35.0.0 installed. Choose **Run** with a connected Android 9 or newer device, or from the project folder run:

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Use Android Studio wireless debugging if the hub occupies the phone's USB port. The SDK AAR and the license bundled in the app come from [Panoculon Labs' Trinet SDK repository](https://github.com/Panoculon-Labs/Trinet-SDK). AAR source [download](https://raw.githubusercontent.com/Panoculon-Labs/Trinet-SDK/main/aar/trinet-sdk-0.5.3.aar).

## First capture

1. Put the cameras in USB webcam mode. Start with one camera and a short take to verify phone compatibility.
2. Connect all three cameras through a powered USB-C data hub. Confirm the screen lists three cameras. Tap **Record 3 cameras** and grant the Android camera and USB prompts.
3. Wait until all cameras are streaming. Clap in view of all cameras at the start and end of a 30-second take.
4. Tap **Stop and save**. Wait until the app finishes saving, then tap **Export take as ZIP** under the take you want and choose a shared folder such as Downloads.
5. Open `session.json` to compare video-frame counts, IMU sample counts, and audio-track availability. Check each video and its sidecars. Compare the clap at both ends to measure offset and drift before treating streams as synchronized.

The screen stays awake during capture. Keep the app open during this prototype test. The phone and hub must support three simultaneous H.264 USB streams. The app requests 3840 × 1080 with a 1920 × 1080 fallback at 30 fps for mono and stereo variants. A USB permission, a negotiated stream, or a successfully compiled app does not establish multi-camera throughput.

## On-device output

Sessions are saved in `files/recordings/` inside the app's storage. An exported ZIP contains paths like:

```text
session_…/
  session.json
  camera_1/<sdk-take>/video.mp4
  camera_1/<sdk-take>/imu.bin
  camera_1/<sdk-take>/frames.bin
  camera_1/<sdk-take>/meta.json
  camera_2/<sdk-take>/…
  camera_3/<sdk-take>/…
```

The SDK adds an AAC track when a compatible camera supplies audio. Each camera has its own capture process and keeps its startup footage. After all cameras deliver a recordable frame, the app writes a shared start marker to the session manifest in the phone's elapsed realtime clock. Each camera's `host_frame_times.csv` records frame indices and phone receipt times on that clock. For exposure timing, use the SDK's frame timestamp sidecars with a verified camera clock alignment. Camera roles can be associated later using the serial numbers in the manifest.

A disconnected or stalled camera is reported in the app and flagged in the manifest. Stop and save to keep the usable footage from the remaining cameras.
