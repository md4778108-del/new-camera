package com.virtualcam.app

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.Executors

/**
 * Optional LSPosed / Xposed entry point.
 * When active on a rooted/LSPosed device:
 * 1. If the target package is in killed_camera_packages, openCamera() is blocked/aborted.
 * 2. If the target package is in selected_packages, preview Surfaces receive the selected
 *    custom photo or looping video via ExoPlayer instead of the hardware sensor stream.
 */
class CameraHookEntry : IXposedHookLoadPackage {

    private val renderExecutor = Executors.newSingleThreadScheduledExecutor()

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val prefs = XSharedPreferences("com.virtualcam.app", VirtualCamController.PREFS_NAME)
        prefs.reload()

        val selectedPackages = prefs.getStringSet("selected_packages", emptySet()) ?: emptySet()
        val killedPackages = prefs.getStringSet("killed_camera_packages", emptySet()) ?: emptySet()

        val pkg = lpparam.packageName
        if (!selectedPackages.contains(pkg) && !killedPackages.contains(pkg)) return

        // Hook Camera2 openCamera for Kill Camera + Virtual Feed
        XposedHelpers.findAndHookMethod(
            CameraManager::class.java,
            "openCamera",
            String::class.java,
            CameraDevice.StateCallback::class.java,
            Handler::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    prefs.reload()
                    val currentKilled = prefs.getStringSet("killed_camera_packages", emptySet()) ?: emptySet()
                    if (currentKilled.contains(pkg)) {
                        val callback = param.args[1] as? CameraDevice.StateCallback
                        callback?.onError(
                            null as CameraDevice,
                            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED
                        )
                        param.result = null
                        XposedBridge.log("VirtualCam: Killed camera openCamera() for $pkg")
                    }
                }
            }
        )

        // Hook Camera2 CaptureSession surface injection for custom photo/video live on camera
        XposedBridge.hookAllMethods(
            CameraDevice::class.java,
            "createCaptureSession",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    prefs.reload()
                    val currentSelected = prefs.getStringSet("selected_packages", emptySet()) ?: emptySet()
                    val currentKilled = prefs.getStringSet("killed_camera_packages", emptySet()) ?: emptySet()
                    if (currentKilled.contains(pkg) || !currentSelected.contains(pkg)) return

                    val mediaUriStr = prefs.getString("custom_media_uri", null) ?: return
                    val mediaType = prefs.getString("custom_media_type", "NONE")
                    val surfaces = param.args.firstOrNull { it is List<*> } as? List<*> ?: return
                    val targetSurface = surfaces.filterIsInstance<Surface>().firstOrNull() ?: return

                    startVirtualFeedOnSurface(targetSurface, Uri.parse(mediaUriStr), mediaType == "VIDEO")
                }
            }
        )

        // Hook legacy Camera1 API setPreviewTexture
        XposedHelpers.findAndHookMethod(
            Camera::class.java,
            "setPreviewTexture",
            SurfaceTexture::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    prefs.reload()
                    val currentKilled = prefs.getStringSet("killed_camera_packages", emptySet()) ?: emptySet()
                    if (currentKilled.contains(pkg)) {
                        param.result = null
                        return
                    }
                    val texture = param.args[0] as? SurfaceTexture ?: return
                    val mediaUriStr = prefs.getString("custom_media_uri", null) ?: return
                    val mediaType = prefs.getString("custom_media_type", "NONE")
                    startVirtualFeedOnSurface(Surface(texture), Uri.parse(mediaUriStr), mediaType == "VIDEO")
                }
            }
        )
    }

    private fun startVirtualFeedOnSurface(surface: Surface, uri: Uri, isVideo: Boolean) {
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            val appContext = runCatching {
                val activityThread = Class.forName("android.app.ActivityThread")
                activityThread.getMethod("currentApplication").invoke(null) as? Context
            }.getOrNull() ?: return@post

            if (isVideo) {
                val player = ExoPlayer.Builder(appContext).build()
                player.setVideoSurface(surface)
                player.setMediaItem(MediaItem.fromUri(uri))
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.volume = 0f
                player.prepare()
                player.play()
            } else {
                renderExecutor.execute {
                    runCatching {
                        appContext.contentResolver.openInputStream(uri)?.use { stream ->
                            val bitmap = BitmapFactory.decodeStream(stream) ?: return@use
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
}
