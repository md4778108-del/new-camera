package com.virtualcam.app

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class TargetAppItem(
    val packageName: String,
    val label: String,
    var isSelected: Boolean,
    var isCameraKilled: Boolean
)

enum class FeedMediaType {
    NONE, PHOTO, VIDEO
}

class VirtualCamController(private val context: Context) {

    companion object {
        // World-readable prefs fallback allows Xposed hook modules to read state when enabled
        const val PREFS_NAME = "virtualcam_state"
        private const val KEY_SELECTED_PKGS = "selected_packages"
        private const val KEY_KILLED_PKGS = "killed_camera_packages"
        private const val KEY_MEDIA_URI = "custom_media_uri"
        private const val KEY_MEDIA_TYPE = "custom_media_type"
        private const val KEY_MIRROR_FEED = "mirror_feed"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null

    fun getSelectedPackages(): MutableSet<String> =
        prefs.getStringSet(KEY_SELECTED_PKGS, emptySet())?.toMutableSet() ?: mutableSetOf()

    fun saveSelectedPackages(packages: Set<String>) {
        prefs.edit().putStringSet(KEY_SELECTED_PKGS, packages).apply()
    }

    fun getKilledCameraPackages(): MutableSet<String> =
        prefs.getStringSet(KEY_KILLED_PKGS, emptySet())?.toMutableSet() ?: mutableSetOf()

    fun setCameraKilled(packageName: String, killed: Boolean) {
        val current = getKilledCameraPackages()
        if (killed) current.add(packageName) else current.remove(packageName)
        prefs.edit().putStringSet(KEY_KILLED_PKGS, current).apply()
    }

    fun saveCustomMedia(uri: Uri, type: FeedMediaType) {
        prefs.edit()
            .putString(KEY_MEDIA_URI, uri.toString())
            .putString(KEY_MEDIA_TYPE, type.name)
            .apply()
    }

    fun getCustomMediaUri(): Uri? =
        prefs.getString(KEY_MEDIA_URI, null)?.let { Uri.parse(it) }

    fun getCustomMediaType(): FeedMediaType =
        prefs.getString(KEY_MEDIA_TYPE, FeedMediaType.NONE.name)
            ?.let { runCatching { FeedMediaType.valueOf(it) }.getOrDefault(FeedMediaType.NONE) }
            ?: FeedMediaType.NONE

    fun setMirrorFeed(mirror: Boolean) {
        prefs.edit().putBoolean(KEY_MIRROR_FEED, mirror).apply()
    }

    fun isMirrorFeed(): Boolean = prefs.getBoolean(KEY_MIRROR_FEED, false)

    fun loadLaunchableApps(): List<TargetAppItem> {
        val pm = context.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL)
        val selectedSet = getSelectedPackages()
        val killedSet = getKilledCameraPackages()

        return resolved
            .asSequence()
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != context.packageName }
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || selectedSet.contains(it.packageName) }
            .map { info ->
                TargetAppItem(
                    packageName = info.packageName,
                    label = pm.getApplicationLabel(info).toString(),
                    isSelected = selectedSet.contains(info.packageName),
                    isCameraKilled = killedSet.contains(info.packageName)
                )
            }
            .sortedWith(compareByDescending<TargetAppItem> { it.isSelected }.thenBy { it.label.lowercase() })
            .toList()
    }

    /**
     * Kills camera access for a target package using privileged root shell if available,
     * and persists the package in killed_camera_packages for the LSPosed CameraHookEntry.
     * On standard non-rooted Android devices, third-party apps cannot revoke another app's
     * runtime camera permission without root/ADB/LSPosed.
     */
    suspend fun killCameraForPackage(packageName: String): Result<String> = withContext(Dispatchers.IO) {
        setCameraKilled(packageName, true)
        runCatching {
            val commands = arrayOf(
                "su", "-c",
                "cmd appops set $packageName CAMERA ignore && am force-stop $packageName"
            )
            val process = Runtime.getRuntime().exec(commands)
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                "Camera revoked and process stopped for $packageName"
            } else {
                "Marked $packageName as Camera Killed (enable LSPosed or Root for system enforcement)"
            }
        }.recover {
            "Marked $packageName as Camera Killed in VirtualCam state (LSPosed/Root required to force-stop external apps)"
        }
    }

    suspend fun restoreCameraForPackage(packageName: String): Result<String> = withContext(Dispatchers.IO) {
        setCameraKilled(packageName, false)
        runCatching {
            val process = Runtime.getRuntime().exec(
                arrayOf("su", "-c", "cmd appops set $packageName CAMERA allow")
            )
            process.waitFor()
            "Restored camera access for $packageName"
        }.recover {
            "Restored camera state for $packageName"
        }
    }

    fun startCameraAvailabilityMonitor(onCameraBusyChanged: (cameraId: String, available: Boolean) -> Unit) {
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                onCameraBusyChanged(cameraId, true)
            }

            override fun onCameraUnavailable(cameraId: String) {
                onCameraBusyChanged(cameraId, false)
            }
        }
        availabilityCallback = callback
        cameraManager.registerAvailabilityCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun stopCameraAvailabilityMonitor() {
        availabilityCallback?.let { cameraManager.unregisterAvailabilityCallback(it) }
        availabilityCallback = null
    }
}
