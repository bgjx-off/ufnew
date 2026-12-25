# Ultraflow

A lightweight motion and video editor for Android, written in Kotlin with no third-party dependencies
(Android framework + Kotlin standard library only). Min SDK 23 (Android 6.0), target SDK 34.

## Build
Open the folder in Android Studio (Koala or newer) and run the `app` configuration, or:

    ./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk

## Source map (`app/src/main/java/app/ultraflow`)
| File | Responsibility |
|------|----------------|
| `SplashActivity`, `HomeActivity`, `EditorActivity` | Screens |
| `Model.kt` | Project data model: layers, keyframes, effects, media |
| `EditorEngine.kt` | Editing operations, undo/redo, playback clock, autosave |
| `VideoRendererEngine.kt` | EGL/GLES2 compositor, MediaCodec video decoding, live preview |
| `EffectsLibrary.kt` / `EffectsEngine.kt` | 28 effects as data + the GLSL pass executor shared by preview and export |
| `ExportEngine.kt` | Frame-by-frame H.264 + AAC MP4 export |
| `AudioEngine.kt` | Audio decode cache, mixer, preview playback |
| `ProjectStore.kt` | JSON project files, media folder, thumbnails |
| `AlightImporter.kt` | Alight Motion package / scene XML importer |
| `TimelineView.kt`, `PreviewOverlay.kt`, `EditorPanels.kt`, `UiKit.kt` | Editor UI |

Projects live in the app's private storage: `files/projects/<id>/{project.json, meta.json, thumb.jpg, media/}`.

Bundled fonts (assets/fonts) are licensed under the SIL Open Font License; see the `OFL-*.txt` files.

## Features at a glance
- **Home**: create project (canvas + fps), recent projects with thumbnail/name/date, rename, delete, empty state, **Import Alight Motion Project** (Storage Access Framework).
- **Editor**: live GLES2 preview, timeline with video / image / text / shape / audio / effect layers (select, move, trim, split, duplicate, delete, reorder, zoom, scroll with snapping), undo/redo, keyframes on every transform and effect parameter, on-canvas move/scale/rotate gestures, crop, flip, anchor, blend modes.
- **Effects** (28): Color, Blur, Distortion, Visual, Motion. Effect layers apply to everything below them.
- **Export**: MP4 (H.264 + AAC), 480p/720p/1080p/custom, 24/30/60 fps, bitrate, progress, cancel, saved to Movies/Ultraflow.
- **Storage**: JSON project files, autosave, media copied into the project, missing media flagged with a *Relink* action.

## Verification status
Checked in a sandbox without an Android device or the Android Gradle Plugin:
- All Kotlin compiles against the Android API 23 framework jar (kotlinc 2.0.21); resources and manifest link with `aapt2`; the classes dex and sign into an APK.
- All 38 GLSL shaders (28 effects + compositor) pass a GLSL ES 1.00 compiler (glslang).
- 27 JVM unit tests (`./gradlew test`): keyframes/easing, geometry, effect catalogue, JSON round-trip, Alight Motion scene conversion, zip package import (manifest, media extraction, path-traversal safety), project store.
- The importer converts all 8 sample Alight Motion scenes from the reference project.

**Not verified:** running on a device (GL preview, MediaCodec decode/encode, audio playback) and the Gradle/AGP build itself. Please run on hardware and report issues.

## Known limits
- Alight Motion import covers layers (media, shapes, text, audio), timing, transforms, keyframes (cubic-bezier exact; other curves approximated), blend modes, border/shadow and a mapped subset of effects. Layer parenting, masks, drawings, embedded scenes, cameras, gradients and pivots are reported but not reproduced. Effect parameter names are mapped by best effort.
- Export runs inside the app (screen kept on); it does not use a foreground service.

## Continuous integration
`.github/workflows/build.yml` runs on every push to `main`, on pull requests, and on manual dispatch. It installs JDK 17 and Android SDK 34, runs `:app:testDebugUnitTest :app:assembleDebug`, then uploads the debug APK (`Ultraflow-debug-apk`, only on success) and the Gradle reports/test results (`Ultraflow-build-diagnostics`, always).
