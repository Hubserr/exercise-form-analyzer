# Form Analyzer

Android application for real-time analysis of squat technique using the phone camera.
Developed as part of an engineering thesis.

The app tracks the body with MediaPipe Pose Landmarker, counts repetitions and detects
three common squat errors, giving spoken feedback during the set. Finished sets are
saved locally and can be reviewed in the training history.

## Features

- Real-time pose estimation (MediaPipe Pose Landmarker, 33 body landmarks)
- Repetition counting based on the knee angle
- Detection of three errors:
    - **insufficient depth** (side view)
    - **knees caving in** (knee valgus, front view)
    - **sudden back rounding** (side view)
- Automatic detection of the camera view (side / front)
- Framing check before the analysis starts (head, torso, legs and feet must be visible)
- Voice feedback (Text-to-Speech), each error announced at most once per repetition
- Set summary: repetitions, correct repetitions, error counts, duration, calorie estimate
- Training history stored in a local database
- Optional body profile for a personal calorie estimate

## How the analysis works

All analysis code is in the `squat` package and is pure Kotlin (no Android
dependencies), so it is covered by JVM unit tests.

1. **Landmarks** from MediaPipe are converted to an internal model and smoothed with an
   exponential moving average (α = 0.5). The x axis is corrected by the image aspect ratio
   so that angles are measured in true proportions.
2. **Leg selection** – while standing, the better visible leg is used. The leg chosen at
   the start of the descent is kept until the repetition ends. If it stays hidden for
   15 frames, the repetition is dropped.
3. **State machine** based on the knee angle (hip–knee–ankle):
   `STANDING → DESCENDING` below 150°, `DESCENDING → ASCENDING` when the angle rises 5°
   above the minimum, `ASCENDING → STANDING` at 160° or more (repetition counted).
   Repetitions closer than 1 s to the previous one are ignored.
4. **Error rules**:

   | Error | View | Rule |
      |---|---|---|
   | Insufficient depth | side | minimum knee angle in the rep > 90° |
   | Knee valgus | front | knee moves towards the body midline and the knee angle drops ≥ 10° relative to the standing reference of that leg |
   | Back rounding | side | trunk lean velocity > 100°/s while the knee angle is below 90° |

All thresholds are defined in `SquatAnalyzerConfig` (`squat/SquatModels.kt`).

## Tech stack

- Kotlin, Android SDK, ViewBinding, Navigation Component
- CameraX
- MediaPipe Tasks Vision – Pose Landmarker (full model by default, GPU delegate)
- Room (local database), SharedPreferences (settings)
- Kotlin Coroutines / Flow
- Android Text-to-Speech
- JUnit 4

## Project structure

```
app/src/main/java/com/formanalyzer/app/
├── MainActivity.kt, MainViewModel.kt, OverlayView.kt
├── estimation/   MediaPipe integration and landmark mapping
├── squat/        analysis logic (pure Kotlin, unit-tested)
├── fragment/     screens: home, camera, summary, history, settings, permissions
├── data/         Room database, entities, repositories
├── voice/        Text-to-Speech feedback
└── debug/        diagnostic logging (disabled by default)
```

## Building and running

Requirements:
- Android Studio with its bundled JDK (Gradle JDK 17–21).
- An Android phone with a camera (the emulator camera is not suitable for pose tracking).

Steps:
1. Clone the repository and open it in Android Studio.
2. Run the `app` configuration on a connected device.
3. Grant the camera permission when asked.

The MediaPipe models (`pose_landmarker_full/lite/heavy.task`) are included in
`app/src/main/assets`.

## Tests

Unit tests cover the analysis logic (angles, smoothing, state machine, error rules,
view detection, framing check, set recording, calorie estimation) and data mapping.

From Android Studio: right-click `app/src/test/java` → **Run 'Tests in…'**

From the command line:
```
./gradlew :app:testDebugUnitTest
```

## Usage tips

- **Side view** – for depth and back rounding. Place the phone at hip height, about 2–3 m away.
- **Front view** – for knee valgus.
- The whole body, including the feet, must be in the frame before the analysis starts.

## Credits

- Camera and pose estimation code is based on the
  [MediaPipe Pose Landmarker Android example](https://github.com/google-ai-edge/mediapipe-samples)
  (Apache License 2.0).
- Home screen photo: <!-- add author and source, e.g. "Photo by NAME on Unsplash" -->