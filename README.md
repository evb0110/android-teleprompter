# Lensline Teleprompter

Lensline is a one-off, offline Android teleprompter/camera app built for a
specific Oppo Find X7 Ultra running ColorOS. It records the front camera while
a local streaming speech recognizer follows a prepared English script.

No network permission, account, system speech recognizer, Google service,
analytics, advertising, or cloud API is used.

## One-off project status

This repository is a public source archive of a personal, single-purpose app.
It is not a general Android product, a Play Store project, or a supported
library. The implementation deliberately targets Android 14+ and arm64-v8a,
and its camera, layout, audio, and performance decisions were tuned through
hands-on testing on one Oppo Find X7 Ultra.

The code may be useful as a reference or starting point, but there is no
compatibility or support promise for other phones, Android releases, camera
HALs, screen cutouts, accents, or recording workflows.

## Architecture

- **Camera:** CameraX `Preview` + silent `VideoCapture`. The front-camera
  preview is mirrored. Saved-video mirroring is independently configurable and
  defaults to off.
- **One microphone owner:** a single 48 kHz mono `AudioRecord` instance owns the
  microphone using Android's speech-tuned input preset and system automatic
  gain control when available. Each PCM block is queued to the AAC encoder and
  copied to a bounded recognition-only queue. Recognition receives a
  downsampled 16 kHz copy with conservative adaptive gain; if recognition falls
  behind, only its queue drops a block and recorded audio remains continuous.
- **Audio/video output:** Android `MediaCodec` encodes 96 kbps AAC. CameraX
  writes a silent temporary MP4. After Stop, `MediaExtractor`/`MediaMuxer`
  normalize the first sample timestamps and create a verified MP4 containing
  both video and audio tracks. The result is copied through MediaStore to
  `Movies/Teleprompter`.
- **Failure behavior:** ASR failure switches to manual controls without
  interrupting recording. Audio or mux failure publishes any recoverable camera
  video with `_RECOVERED_SILENT` in its name and shows a warning; the UI never
  reports that file as a normal successful recording.
- **Teleprompter isolation:** the prompt is a normal Android view layered over
  CameraX's preview. CameraX encodes only the camera surface, so prompt text and
  controls are not burned into the MP4.
- **File access:** the result screen can play, share, or open the system Files
  app directly at `Movies/Teleprompter`.

## Offline ASR choice

The bundled engine is
[sherpa-onnx 1.13.2](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.2)
with the Apache-2.0-licensed
[`sherpa-onnx-streaming-zipformer-en-20M-2023-02-17-mobile`](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models)
English transducer model.

This was selected over Android's system recognizer (not reliably offline),
Whisper-style chunk transcription (higher streaming latency), and Vosk's older
40 MB English mobile model. sherpa-onnx is actively maintained, exposes a
caller-fed streaming PCM API in Kotlin, supports arm64 Android, and lets the
audio recorder remain the only microphone consumer. Only the int8 encoder,
int8 joiner, decoder, and tokens are bundled: about 35 MB of model data. The
complete APK is about 63 MB.

Recognition hypotheses are not treated as ground truth transcription. They are
normalized and locally aligned to the known script with:

- punctuation/case removal and common contraction/recognition-variant expansion;
- fuzzy word comparison and gap-tolerant local sequence alignment;
- a rolling look-behind/forward window;
- monotonic commits, confidence thresholds, two-hypothesis hysteresis, and a
  12-word maximum accepted advance;
- cheap optional skips for articles/function words, cautious distinctive-word
  recovery anchors, endpoint-aware final hypotheses, and manual six-word
  correction steps.

Recognizer updates can arrive in uneven multi-word bursts. The visible
single-word cursor advances through those bursts at an adaptive cadence so it
does not teleport across the prompt. Only text color changes: the current word
is teal, completed text is dimmed, and future text remains bright. Font weight
never changes, so tracking does not shift line wrapping.

## Controls

Setup:

- paste/edit a script (the latest script and settings persist locally);
- choose 1080p/30, or 4K/30 only when CameraX reports front-camera UHD support;
- choose whether the saved file is mirrored;
- adjust font size, reading-zone height, and tracking sensitivity.

Recording:

- three-second countdown, recording indicator, timer, and compact Stop button;
- the prompt uses an edge-to-edge translucent overlay with compact line spacing
  and the active word near the upper quarter of the screen;
- extra blank paragraphs from pasted web text collapse to single line breaks;
- a compact Stop button is the only on-screen recording control;
- Volume Down/Up move six normalized words backward/forward without occupying
  prompt space;
- screen stays awake until finalization begins.

Result:

- Play/Open, Show in Files, Share, and Record Again;
- meaningful warning and a recoverable file when media finalization degrades.

## Build

The project was built with JDK 21 and Android SDK 36. Point `JAVA_HOME` and
`sdk.dir` (in your untracked `local.properties`) at your own installations.

```sh
./gradlew test lint assembleRelease
```

The release variant is intentionally signed with the local Android debug key.
That makes it directly installable for this personal one-off use, but it is not
a production/store signing configuration.

Install the release build:

```sh
adb install -r app/build/outputs/apk/release/app-release.apk
```

## Verification

Unit tests cover normalization, contractions/variants, partial-result
hysteresis, repeated phrases, skipped words, paraphrases, recognition
corrections, false matches, compact pasted text, and manual movement. Android
lint, unit tests, and release assembly are build gates.

The APK was repeatedly installed over ADB and exercised on the target Oppo.
The tested flow includes the landscape front-camera preview, live offline
tracking, smooth prompt movement, manual correction, recording finalization,
verified video and AAC tracks, MediaStore publication, playback/sharing, and
opening the output folder in Android's system Files app.

## Known limitations

- English speech only; accuracy varies with accent, room noise, delivery, and
  phone thermals.
- Tracking is an approximate alignment aid, not a verbatim transcription
  guarantee. Volume keys remain the recovery control.
- 4K availability and exact frame-rate behavior depend on what CameraX reports
  for the front camera.
- Android has no universal Finder-style API for selecting a file in place.
  “Show in Files” opens the exact output folder, where the latest recording is
  visible.
- Interruption, exhausted-storage, and every camera-HAL edge case have not been
  exhaustively tested.

Before the real take, make a 30-second test recording in both landscape
directions, speak while clapping once near the start, verify audible synchronized
audio in the gallery, check saved mirroring, and confirm the prompt position.

Third-party licensing is recorded in `THIRD_PARTY_NOTICES.md` and the APK's
`assets/licenses` directory.
