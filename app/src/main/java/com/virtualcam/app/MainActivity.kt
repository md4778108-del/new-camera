package com.virtualcam.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.LinearLayoutManager
import com.virtualcam.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var controller: VirtualCamController
    private lateinit var adapter: AppAdapter
    private var exoPlayer: ExoPlayer? = null
    private var allApps: List<TargetAppItem> = emptyList()

    private val pickVisualMedia = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val mime = contentResolver.getType(uri).orEmpty()
        val mediaType = if (mime.startsWith("video/")) FeedMediaType.VIDEO else FeedMediaType.PHOTO
        controller.saveCustomMedia(uri, mediaType)
        renderLivePreview(uri, mediaType)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        controller = VirtualCamController(this)
        setupRecyclerView()
        setupControls()
        restoreSavedMedia()
        loadApps()

        controller.startCameraAvailabilityMonitor { cameraId, available ->
            binding.tvCameraStatus.text = if (available) {
                "Camera $cameraId: Ready for feed"
            } else {
                "Camera $cameraId: Occupied by active app"
            }
        }
    }

    private fun setupRecyclerView() {
        adapter = AppAdapter(
            items = emptyList(),
            onToggleSelected = { _, _ ->
                val selected = allApps.filter { it.isSelected }.map { it.packageName }.toSet()
                controller.saveSelectedPackages(selected)
                updateSelectedSummary()
            },
            onToggleKillCamera = { app, killed ->
                lifecycleScope.launch {
                    val result = if (killed) {
                        controller.killCameraForPackage(app.packageName)
                    } else {
                        controller.restoreCameraForPackage(app.packageName)
                    }
                    Toast.makeText(this@MainActivity, result.getOrNull(), Toast.LENGTH_SHORT).show()
                    updateSelectedSummary()
                }
            },
            onLaunchApp = { app ->
                if (app.isCameraKilled) {
                    Toast.makeText(
                        this,
                        "${app.label}: Camera feed is KILLED before launch",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                val launch = packageManager.getLaunchIntentForPackage(app.packageName)
                if (launch != null) {
                    startActivity(launch)
                } else {
                    Toast.makeText(this, "Cannot launch ${app.packageName}", Toast.LENGTH_SHORT).show()
                }
            }
        )

        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = adapter
    }

    private fun setupControls() {
        binding.btnPickPhoto.setOnClickListener {
            pickVisualMedia.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnPickVideo.setOnClickListener {
            pickVisualMedia.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
            )
        }

        binding.switchMirror.isChecked = controller.isMirrorFeed()
        binding.switchMirror.setOnCheckedChangeListener { _, isChecked ->
            controller.setMirrorFeed(isChecked)
            val scaleX = if (isChecked) -1f else 1f
            binding.ivPhotoPreview.scaleX = scaleX
            binding.playerViewPreview.scaleX = scaleX
        }

        binding.btnKillSelectedApps.setOnClickListener {
            val targets = allApps.filter { it.isSelected }
            if (targets.isEmpty()) {
                Toast.makeText(this, "Select at least one target app first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                targets.forEach { app ->
                    app.isCameraKilled = true
                    controller.killCameraForPackage(app.packageName)
                }
                adapter.updateData(allApps)
                updateSelectedSummary()
                Toast.makeText(
                    this@MainActivity,
                    "Killed camera on ${targets.size} selected app(s)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun restoreSavedMedia() {
        val uri = controller.getCustomMediaUri() ?: return
        val type = controller.getCustomMediaType()
        if (type != FeedMediaType.NONE) {
            renderLivePreview(uri, type)
        }
    }

    private fun renderLivePreview(uri: Uri, type: FeedMediaType) {
        releasePlayer()
        val mirrorScale = if (controller.isMirrorFeed()) -1f else 1f
        if (type == FeedMediaType.PHOTO) {
            binding.playerViewPreview.visibility = View.GONE
            binding.ivPhotoPreview.visibility = View.VISIBLE
            binding.ivPhotoPreview.scaleX = mirrorScale
            binding.ivPhotoPreview.setImageURI(uri)
            binding.tvFeedCaption.text = "Live Virtual Photo Feed Active"
        } else if (type == FeedMediaType.VIDEO) {
            binding.ivPhotoPreview.visibility = View.GONE
            binding.playerViewPreview.visibility = View.VISIBLE
            binding.playerViewPreview.scaleX = mirrorScale

            exoPlayer = ExoPlayer.Builder(this).build().also { player ->
                binding.playerViewPreview.player = player
                player.setMediaItem(MediaItem.fromUri(uri))
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.volume = 0f
                player.prepare()
                player.play()
            }
            binding.tvFeedCaption.text = "Live Looping Video Feed Active"
        }
    }

    private fun loadApps() {
        allApps = controller.loadLaunchableApps()
        adapter.updateData(allApps)
        updateSelectedSummary()
    }

    private fun updateSelectedSummary() {
        val selectedCount = allApps.count { it.isSelected }
        val killedCount = allApps.count { it.isCameraKilled }
        binding.tvSelectionSummary.text =
            "$selectedCount selected · $killedCount camera killed"
    }

    private fun releasePlayer() {
        exoPlayer?.release()
        exoPlayer = null
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.stopCameraAvailabilityMonitor()
        releasePlayer()
    }
}
