# VirtualCam (Remade)

Remade Android project with:
- Multi-app selection and local persistence via SharedPreferences
- Per-app and batch **Kill Camera** controls (`VirtualCamController` + `CameraHookEntry`)
- Custom selected **Photo or Video** live feed preview and Surface injection (`Media3 ExoPlayer` + `Bitmap` Surface rendering)

## Important Android Platform Notes
1. **Standalone Mode (Non-Rooted Devices)**: Android's public SDK restricts ordinary third-party apps from killing another app's camera process or injecting frames into another app's `Camera2` session. In standalone mode, `MainActivity` lets you pick target apps, launch them, and preview your custom photo or looping video feed inside VirtualCam.
2. **System-Wide Hook / Kill Mode (Root + LSPosed)**: `CameraHookEntry.kt` declares an Xposed/LSPosed module (`xposedmodule=true` in `AndroidManifest.xml`). When enabled in LSPosed for your selected target apps, it intercepts `CameraManager.openCamera`, `CameraDevice.createCaptureSession`, and `Camera.setPreviewTexture` to block killed apps or stream your selected photo/video live. `VirtualCamController.killCameraForPackage` also attempts `cmd appops set <pkg> CAMERA ignore` and `am force-stop <pkg>` when root (`su`) is granted.

## Build
Open in Android Studio (JDK 17, Android SDK 34, AGP 8.2.2, Kotlin 1.9.22) and build the `:app` debug variant.
