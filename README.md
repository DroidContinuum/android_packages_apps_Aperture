# Aperture Camera

A standalone ARM64 camera app for Realme 6 Pro (RMX2061), 7 Pro (RMX2170) and 8 Pro (RMX3081). The app uses the camera and encoder metadata on the phone. It has a separate application ID, `org.realmeatoll.aperture`, and leaves the system camera and capture intents alone.

The `android/17` branch starts from [LineageOS Aperture](https://github.com/LineageOS/android_packages_apps_Aperture/commit/767ab91bf6cb1f77928752f24994a6deede6467e). A single package covers all three products. The app reads Camera2 capabilities and the product overlay to exclude private cameras. RMX2061 retains its rear telephoto and front ultrawide.

## Lens selection and app switching

| Device | Selectable IDs | Vendor portrait pairs | Dedicated mono |
| --- | --- | --- | --- |
| RMX2061 | 0, 1, 2, 3, 4, 5 | 6 rear main + ultrawide, 7 front + front ultrawide | None |
| RMX2170 and RMX3081 | 0, 1, 2, 4 | 5 main + ultrawide, 6 main + mono | 3 |

The app filters those vendor pairs even on ROMs that list them as ordinary cameras. A dual-camera session requires vendor-specific preview and capture streams. The app leaves that processing to compatible system clients. A native Bokeh extension takes priority when provided by the ROM. Otherwise the separate Portrait control uses the offline model described below.

The app releases idle previews when paused or when another activity gains priority. Effects apply across compatible lenses during a foreground session. Returning to the app starts a regular preview so it does not reclaim the shared camera extensions service. If the service rejects an effect, the app retries once without it. The Android 16 and 17 builds use the same package ID, so installing one updates the other when signatures and version codes permit.

## Camera controls

- **Photo → Pro settings → MP** lists every distinct regular and high-resolution JPEG size reported by the active camera. Auto lets CameraX choose. Sizes are sorted from highest to lowest megapixel count. MP describes the saved JPEG dimensions. The HAL may crop or scale a binned frame for some sizes. Effects limit the list to compatible sizes. The aspect ratio button toggles directly between 4:3 and 16:9. A new lens, aspect, format or effect clears incompatible manual selections. Choose **None** and JPEG for maximum-resolution capture. CameraX can trim a few pixels for alignment.
- **Photo → Pro settings → effect** cycles the installed Camera Extensions modes. The optional SM7125 extension provides brackets for HDR, burst noise reduction and adaptive shadow recovery for Night, and exposure-based Auto. These require a compatible ROM. HDR saves a processed SDR JPEG. Selecting an effect restricts the list to sizes supported by the extension.
- **Settings → Photos → Enable RAW image capture** requests RAW + JPEG on compatible cameras. Enabling RAW unlocks **Disable JPEG with RAW** for DNG-only capture. CameraX effects and ZSL are unavailable during RAW capture. RAW requires consistent sensor dimensions. The app uses ordinary capture when a lens has no compatible RAW output.
- **Photo → Pro settings → Portrait** is available for ordinary JPEGs with effects set to None. It saves the original. When a person and a background are detected, it also writes a separate portrait JPEG up to 8 MP with a softened background. It does not measure depth. The bundled model works offline. Avoid overlapping subjects and busy backgrounds when checking mask boundaries.
- **Video → Pro settings → FPS** lists real-time options for the selected resolution. New settings prefer 1080p at 30 FPS, falling back to 720p at 24 FPS when available. Supported saved selections take priority.
- **Hold the video quality button** in SDR video mode to choose an exact Camera2 recording size and frame rate. The menu checks recorder outputs, fixed AE ranges, frame durations and hardware AVC encoder support. A nearby preset only supplies the bitrate for sizes without a named Android profile. Regular recordings follow the microphone setting. High-speed recordings are silent. Tap Done to return to CameraX.
- **Video → Pro settings → Slo-mo** shows the eligible SDR capture modes on the selected lens, independent of the current resolution. The app checks both fixed high-speed Camera2 ranges and matching AVC profiles. Capture at 120 or 240 FPS for nominal 4× or 8× playback at 30 FPS. High-speed recording uses its own silent Camera2 session and shutter. Select Done to return to the regular viewfinder.
- The camera provider and product profiles control which modes appear. Proprietary Realme processing, multi-camera depth, AI effects, video HDR and interpolated frame rates are outside the capabilities established by these tests.

## Build

Use JDK 17, Android SDK 37 and the checked-in Gradle wrapper. Set ANDROID_HOME or sdk.dir. The first build needs network access for dependencies.

```sh
./gradlew :app:assembleDebug :app:assembleRelease
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The release artifact is `app/build/outputs/apk/release/app-release-unsigned.apk`. Align and sign it using your distribution key. Keep that key outside this repository. An installation with a different signing certificate cannot receive an in-place update. Neither signing material nor built APKs belong in the fork.

### Optional ROM packaging

Build the APK outside the ROM source checkout. To include it, put the production-signed, zip-aligned release APK in a prebuilt directory as `ApertureCamera.apk`. Copy [the sample import](rom/Android.bp.example) beside it as `Android.bp`, then add `PRODUCT_PACKAGES += ApertureCamera` in the product makefile. Verify the product's optional shared libraries and the APK certificate. This package needs ordinary runtime camera permissions. It requires no privileged allowlist, platform key, launcher replacement or system overlay. Test the resulting image before distribution.

## Model provenance

The bundled [MediaPipe Selfie Segmenter](https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter/float16/1/selfie_segmenter.tflite) is Google's float16 square model, revision 1. It uses the [MediaPipe image segmentation API](https://ai.google.dev/edge/mediapipe/solutions/vision/image_segmenter/android). The [maintainers confirmed Apache 2.0 coverage](https://github.com/google-ai-edge/mediapipe/issues/6404) for the model weights. See [the license](LICENSES/Apache-2.0.txt).

SHA-256 `191ac9529ae506ee0beefa6b2c945a172dab9d07d1e802a290a4e4038226658b`
