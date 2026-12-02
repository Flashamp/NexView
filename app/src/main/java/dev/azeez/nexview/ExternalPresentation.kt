package dev.azeez.nexview

import android.app.Presentation
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/**
 * Content rendered on a secondary display (TV / monitor over HDMI).
 *
 * This is the whole point of the project: the tablet keeps the controls while
 * this dialog owns the media surface on the external screen.
 */
class ExternalPresentation(
    context: Context,
    display: Display
) : Presentation(context, display) {

    lateinit var playerView: PlayerView
        private set

    private lateinit var photoView: ImageView
    private lateinit var messageView: TextView
    private var displayedPhotoUri: Uri? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT
        )
        window?.decorView?.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        // Never take input on the display we render to: all input is injected
        // through the Shizuku shell helper. FLAG_NOT_TOUCHABLE lets touches
        // pass through to the host window (e.g. the tablet activity when this
        // presentation mirrors onto the tablet screen).
        window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_SECURE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            )
            setBackgroundDrawableResource(android.R.color.transparent)
        }

        setContentView(R.layout.presentation_media)
        playerView = findViewById(R.id.presentationPlayer)
        photoView = findViewById(R.id.presentationPhoto)
        messageView = findViewById(R.id.presentationMessage)
        playerView.useController = false
    }

    fun render(media: MediaItemInfo?, aspectMode: AspectMode) {
        playerView.resizeMode = aspectMode.resizeMode
        photoView.scaleType = aspectMode.imageScale

        if (media == null) {
            playerView.visibility = View.GONE
            photoView.visibility = View.GONE
            clearDisplayedPhoto()
            showMessage("External display ready\nChoose media on your tablet")
            return
        }

        when (media.kind) {
            MediaKind.VIDEO -> {
                playerView.visibility = View.VISIBLE
                photoView.visibility = View.GONE
                messageView.visibility = View.GONE
                clearDisplayedPhoto()
            }

            MediaKind.PHOTO -> {
                playerView.visibility = View.GONE
                val loaded = if (displayedPhotoUri == media.uri && photoView.drawable != null) {
                    true
                } else {
                    PhotoLoader.display(photoView, media.uri).also { ok ->
                        displayedPhotoUri = if (ok) media.uri else null
                    }
                }
                if (loaded) {
                    photoView.visibility = View.VISIBLE
                    messageView.visibility = View.GONE
                } else {
                    photoView.visibility = View.GONE
                    showMessage("Could not load photo")
                }
            }

            MediaKind.AUDIO -> {
                playerView.visibility = View.GONE
                photoView.visibility = View.GONE
                clearDisplayedPhoto()
                showMessage("Now playing\n${media.title}")
            }
        }
    }

    fun attachPlayer(player: ExoPlayer) {
        playerView.player = player
    }

    fun detachPlayer() {
        playerView.player = null
    }

    private fun clearDisplayedPhoto() {
        if (displayedPhotoUri != null || photoView.drawable != null) {
            displayedPhotoUri = null
            PhotoLoader.clear(photoView)
        }
    }

    private fun showMessage(text: String) {
        messageView.text = text
        messageView.visibility = View.VISIBLE
    }
}
