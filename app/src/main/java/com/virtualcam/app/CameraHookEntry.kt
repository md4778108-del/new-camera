package com.virtualcam.app

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.util.Properties
import java.util.concurrent.Executors

/**
 * LSPosed / Xposed entry point.
 * 1. Hooks VirtualCamController.isXposedActive() so VirtualCam UI detects active module.
 * 2. Blocks Camera1 (Camera.open) and Camera2 (all CameraManager.openCamera overloads)
 *    for any package in killed_packages.
 * 3. Redirects preview Surfaces for selected packages to the copied custom photo or looping video.
 */
class CameraHookEntry : IXposedHookLoadPackage {

    private val renderExecutor = Executors.newSingleThreadScheduledExecutor()

    private data class HookState(
        val selected: Set<String>,
        val killed: Set<String>,
        val mediaPath: String,
        val mediaType: String
    )

    private fun readHookState(): HookState {
        // Primary: shared properties file written by VirtualCamController
        val stateFile = File(VirtualCamController.SHARED_STATE_FILE)
        if (stateFile.exists() && stateFile.canRead()) {
            val props = Properties()
            runCatching { stateFile.inputStream().use { props.load(it) } }
            val selected = props.getProperty("selected_packages", "")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val killed = props.getProperty("killed_packages", "")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val mediaPath = props.getProperty("media_path", "")
            val mediaType = props.getProperty("media_type", "NONE")
            return HookState(selected, killed, mediaPath, mediaType)
        }

        // Fallback: LSPosed New XSharedPreferences
        val prefs = XSharedPreferences("com.virtualcam.app", VirtualCamController.PREFS_NAME)
        prefs.reload()
        return HookState(
            selected = prefs.getStringSet("selected_packages", emptySet()) ?: emptySet(),
            killed = prefs.getStringSet("killed_camera_packages", emptySet()) ?: emptySet(),
            mediaPath = prefs.getString("custom_media_path", "") ?: "",
            mediaType = prefs.getString("custom_media_type", "NONE") ?: "NONE"
        )
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName

        if (pkg == "com.virtualcam.app") {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    "com.virtualcam.app.VirtualCamController",
                    lpparam.classLoader,
                    "isXposedActive",
                    XC_MethodReplacement.returnConstant(true)
                )
            }
            return
        }

        val initial = readHookState()
        if (!initial.selected.contains(pkg) && !initial.killed.contains(pkg)) return

        // 1. Block ALL Camera2 openCamera overloads (Handler & Executor) when killed
        XposedBridge.hookAllMethods(
            CameraManager::class.java,
            "openCamera",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (!state.killed.contains(pkg)) return

                    val callback = param.args.firstOrNull { it is CameraDevice.StateCallback }
                    if (callback != null) {
                        XposedHelpers.callMethod(
                            callback,
                            "onError",
                            arrayOf<Class<*>>(
                                CameraDevice::class.java,
                                Int::class.javaPrimitiveType!!
                            ),
                            null,
                            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED
                        )
                    }
                    param.result = null
                    XposedBridge.log("VirtualCam: Killed Camera2 openCamera() for $pkg")
                }
            }
        )

        // 2. Block ALL legacy Camera1 Camera.open() overloads when killed
        XposedBridge.hookAllMethods(
            Camera::class.java,
            "open",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (state.killed.contains(pkg)) {
                        XposedBridge.log("VirtualCam: Killed Camera1 open() for $pkg")
                        param.throwable = RuntimeException("Camera killed by VirtualCam")
                    }
                }
            }
        )

        // 3. Inject custom photo/video into Camera2 CaptureSession surfaces
        XposedBridge.hookAllMethods(
            CameraDevice::class.java,
            "createCaptureSession",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (state.killed.contains(pkg) || !state.selected.contains(pkg)) return
                    if (state.mediaPath.isBlank() || state.mediaType == "NONE") return

                    val surfaces = param.args.firstOrNull { it is List<*> } as? List<*> ?: return
                    val targetSurface = surfaces.filterIsInstance<Surface>().firstOrNull() ?: return
                    startVirtualFeedOnSurface(targetSurface, state.mediaPath, state.mediaType == "VIDEO")
                }
            }
        )

        // 4. Inject custom photo/video into Camera1 setPreviewTexture / setPreviewDisplay
        XposedHelpers.findAndHookMethod(
            Camera::class.java,
            "setPreviewTexture",
            SurfaceTexture::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (state.killed.contains(pkg)) {
                        param.result = null
                        return
                    }
                    if (!state.selected.contains(pkg) || state.mediaPath.isBlank()) return
                    val texture = param.args[0] as? SurfaceTexture ?: return
                    startVirtualFeedOnSurface(Surface(texture), state.mediaPath, state.mediaType == "VIDEO")
                }
            }
        )

        XposedHelpers.findAndHookMethod(
            Camera::class.java,
            "setPreviewDisplay",
            SurfaceHolder::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (state.killed.contains(pkg)) {
                        param.result = null
                        return
                    }
                    if (!state.selected.contains(pkg) || state.mediaPath.isBlank()) return
                    val holder = param.args[0] as? SurfaceHolder ?: return
                    startVirtualFeedOnSurface(holder.surface, state.mediaPath, state.mediaType == "VIDEO")
                }
            }
        )
    }

    private fun startVirtualFeedOnSurface(surface: Surface, mediaPath: String, isVideo: Boolean) {
        val file = File(mediaPath)
        if (!file.exists()) return
        val fileUri = Uri.fromFile(file)

        Handler(Looper.getMainLooper()).post {
            val appContext = runCatching {
                val activityThread = Class.forName("android.app.ActivityThread")
                activityThread.getMethod("currentApplication").invoke(null) as? Context
            }.getOrNull() ?: return@post

            if (isVideo) {
                val player = ExoPlayer.Builder(appContext).build()
                player.setVideoSurface(surface)
                player.setMediaItem(MediaItem.fromUri(fileUri))
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.volume = 0f
                player.prepare()
                player.play()
            } else {
                renderExecutor.execute {
                    runCatching {
                        val bitmap = BitmapFactory.decodeFile(mediaPath) ?: return@execute
                        while (surface.isValid) {
                            val canvas: Canvas = surface.lockCanvas(null)
                            canvas.drawBitmap(
                                bitmap,
                                null,
                                Rect(0, 0, canvas.width, canvas.height),
                                null
                            )
                            surface.unlockCanvasAndPost(canvas)
                            Thread.sleep(33)
                        }
                    }
                }
            }
        }
    }
}
