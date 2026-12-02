package dev.azeez.nexview

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Log
import android.view.Display
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.SeekBar
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioMixingUtil
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dev.azeez.nexview.databinding.ActivityMainBinding
import android.annotation.SuppressLint
import android.app.Presentation
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.InputDevice
import android.view.ContextThemeWrapper
import rikka.shizuku.Shizuku
import java.nio.ByteBuffer
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var player: ExoPlayer
    private lateinit var displayManager: DisplayManager

    private var presentation: ExternalPresentation? = null
    private var presentationDisplayId: Int = Display.DEFAULT_DISPLAY

    private var currentMedia: MediaItemInfo? = null
    private var displayedTabletPhotoUri: Uri? = null
    private var aspectMode: AspectMode = AspectMode.FIT
    private var isUserSeeking = false

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownTime = 0L

    /** Touchpad: single-finger = cursor/click, two-finger = scroll. */
    private var scrollAnchorX = 0f
    private var scrollAnchorY = 0f
    private var isScrolling = false
    private var wasTwoFingerGesture = false
    private var lastScrollMs = 0L

    /**
     * "Extended screen" relay for physical mouse and keyboard. When enabled,
     * real BT/USB mouse moves and keystrokes are captured here on the tablet
     * and injected into the TV app through the Shizuku shell, so the cursor is
     * effectively living on the TV display.
     */
    private var mouseRelayEnabled = false
    private var relayCursorX = 0f
    private var relayCursorY = 0f
    private var hasRelayCursorPos = false
    private var hasLastMousePos = false
    private var lastMouseX = 0f
    private var lastMouseY = 0f
    private var lastRelayLogMs = 0L
    private var lastRelayClickMs = 0L
    private var relayButtonDown = false
    private val consumedRelayKeys = mutableSetOf<Int>()
    private val keyRelayBuffer = StringBuilder()
    private val keyRelayFlusher = Runnable { flushKeyRelay() }
    private var cursorPresentation: CursorPresentation? = null
    private var cursorPresentationDisplayId: Int = Display.DEFAULT_DISPLAY

    /**
     * Mirror mode: while an external display is connected the tablet screen
     * mirrors the external display (through a second player + presentation) so
     * the tablet's own touchscreen can operate the app on the TV display.
     */
    private var mirrorPresentation: ExternalPresentation? = null
    private var mirrorPresentationDisplayId: Int = Display.DEFAULT_DISPLAY
    private var mirrorPlayer: ExoPlayer? = null
    private var mirrorEnabled = false
    private val exitMirrorModeOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            toggleMirrorDisplay()
        }
    }

    /**
     * Set while another app owns the external display. Our own Presentation is
     * dismissed during this time so it cannot draw over the handed-off app.
     */
    private var handedOffPackage: String? = null
    private var handedOffLabel: String? = null

    /** Preferred audio output for this app's own ExoPlayer. */
    @Volatile
    private var audioSink: DefaultAudioSink? = null
    @Volatile
    private var audioRoute: AudioRoute = AudioRoute.AUTO
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    /**
     * Route changes must wait until the player has actually reached IDLE.
     * Touching the AudioSink from the main thread while the playback thread is
     * still releasing its AudioTrack races with track teardown and shows up as
     * "AudioTrack write failed: -6" on this MIUI build.
     */
    private var routeChangePending = false
    private var pendingRoutePosition = 0L
    private var pendingRoutePlayWhenReady = false

    /** Shell-uid helper from Shizuku, used to inject input into the TV app. */
    private var shellService: IShellService? = null
    private var shizukuPermissionRequested = false

    private val shizukuBinderReceived = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            bindShellService()
        }
        updateNavUi()
    }

    private val shizukuBinderDead = Shizuku.OnBinderDeadListener {
        Log.i(TAG, "Shizuku binder dead")
        shellService = null
        syncMousePointerCapture()
        updateNavUi()
    }

    /**
     * The shell helper can be recycled by the system, and Shizuku itself may
     * come back after its manager process restarts. Keep retrying quietly so
     * the navigation buttons do not stay dead until the app is reopened.
     */
    private val rebindShellService = object : Runnable {
        override fun run() {
            if (isDestroyed || isFinishing) return
            if (shellService != null) return
            if (!isShizukuRunning()) return
            if (runCatching { Shizuku.checkSelfPermission() }.getOrDefault(-1) !=
                PackageManager.PERMISSION_GRANTED
            ) return
            Log.i(TAG, "Retrying Shizuku shell service bind")
            bindShellService()
            if (shellService == null) handler.postDelayed(this, REBIND_DELAY_MS)
        }
    }

    private val shizukuPermissionResult =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode != SHIZUKU_PERMISSION_REQUEST) return@OnRequestPermissionResultListener
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindShellService()
            } else {
                Snackbar.make(
                    binding.root,
                    R.string.nav_permission_denied,
                    Snackbar.LENGTH_LONG
                ).show()
            }
            updateNavUi()
        }

    private val shellConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null || !service.pingBinder()) {
                Log.w(TAG, "Shizuku user service returned an invalid binder")
                shellService = null
                syncMousePointerCapture()
                updateNavUi()
                return
            }
            shellService = IShellService.Stub.asInterface(service)
            handler.removeCallbacks(rebindShellService)
            Log.i(TAG, "Shizuku shell service connected")
            syncCursorOverlay()
            syncMousePointerCapture()
            updateNavUi()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.i(TAG, "Shizuku shell service disconnected")
            shellService = null
            syncMousePointerCapture()
            updateNavUi()
            handler.removeCallbacks(rebindShellService)
            handler.postDelayed(rebindShellService, REBIND_DELAY_MS)
        }
    }

    private val shellServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, ShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val shellExecutor = Executors.newSingleThreadExecutor()
    private val pointerCaptureVerifier = Runnable {
        if (mouseRelayEnabled) {
            Log.i(
                TAG,
                "Pointer capture check: windowFocus=${hasWindowFocus()} " +
                    "viewFocus=${binding.btnMouseRelay.hasFocus()} " +
                    "captured=${binding.btnMouseRelay.hasPointerCapture()}"
            )
            if (binding.btnMouseRelay.hasPointerCapture()) {
                Log.i(TAG, "Mouse pointer capture active")
            } else {
                Log.w(TAG, "Android did not grant mouse pointer capture")
            }
            updateNavUi()
        }
    }

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { openLocalMedia(it, MediaKind.VIDEO) }
        }

    private val pickAudio =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { openLocalMedia(it, MediaKind.AUDIO) }
        }

    private val pickPhoto =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { openLocalMedia(it, MediaKind.PHOTO) }
        }

    private val progressUpdater = object : Runnable {
        override fun run() {
            if (!isUserSeeking) {
                updateTransportUi()
            }
            handler.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            Log.i(TAG, "Display added: $displayId")
            refreshExternalDisplay()
        }

        override fun onDisplayRemoved(displayId: Int) {
            Log.i(TAG, "Display removed: $displayId")
            if (displayId == presentationDisplayId) {
                dismissPresentation()
            }
            refreshExternalDisplay()
        }

        override fun onDisplayChanged(displayId: Int) {
            refreshExternalDisplay()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.btnMouseRelay.isFocusableInTouchMode = true
        binding.btnMouseRelay.setOnCapturedPointerListener { _, event ->
            handleMouseMotionEvent(event, fromCapture = true)
        }
        onBackPressedDispatcher.addCallback(this, exitMirrorModeOnBack)

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

        handedOffPackage = savedInstanceState?.getString(STATE_HANDOFF_PACKAGE)
            ?: prefs.getString(KEY_HANDOFF_PACKAGE, null)
        handedOffLabel = savedInstanceState?.getString(STATE_HANDOFF_LABEL)
            ?: prefs.getString(KEY_HANDOFF_LABEL, null)
        if (findExternalDisplay() == null) {
            handedOffPackage = null
            handedOffLabel = null
            clearPersistedHandoff()
        }

        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceived)
        Shizuku.addBinderDeadListener(shizukuBinderDead)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionResult)

        player = ExoPlayer.Builder(this)
            .setRenderersFactory(
                AudioSinkRenderersFactory(
                    this,
                    onSinkCreated = { sink ->
                        audioSink = sink
                        applyAudioRoute()
                    },
                    isTabletRoute = {
                        audioRoute == AudioRoute.TABLET ||
                            (audioRoute == AudioRoute.AUTO && resolveAudioDevice(AudioRoute.AUTO) == null)
                    }
                )
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        binding.tabletPlayer.player = player

        mirrorEnabled = prefs.getBoolean(KEY_MIRROR_DISPLAY, false)

        audioRoute = runCatching {
            AudioRoute.valueOf(
                prefs.getString(KEY_AUDIO_ROUTE, AudioRoute.AUTO.name) ?: AudioRoute.AUTO.name
            )
        }.getOrDefault(AudioRoute.AUTO)
        applyAudioRoute()
        handler.postDelayed({
            if (!isDestroyed && !isFinishing) applyAudioRoute()
        }, 800)

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Log.i(TAG, "Player state=$playbackState")
                if (playbackState == Player.STATE_IDLE) {
                    applyPendingRouteChange()
                }
                if (playbackState == Player.STATE_READY) {
                    applyAudioRoute()
                }
                updateTransportUi()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                Log.i(TAG, "playWhenReady=$playWhenReady reason=$reason")
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                Log.i(TAG, "isPlaying=$isPlaying")
                if (isPlaying) applyAudioRoute()
                // Keep the tablet mirror in sync with playback state.
                mirrorPlayer?.let { mirror ->
                    if (isPlaying && kotlin.math.abs(mirror.currentPosition - player.currentPosition) > MIRROR_SYNC_DRIFT_MS) {
                        mirror.seekTo(player.currentPosition)
                    }
                    mirror.playWhenReady = isPlaying
                }
                updateTransportUi()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Playback failed", error)
                Snackbar.make(
                    binding.root,
                    "Playback error: ${error.errorCodeName}",
                    Snackbar.LENGTH_LONG
                ).show()
                updateTransportUi()
            }
        })

        binding.toolbar.inflateMenu(R.menu.menu_main)
        binding.toolbar.setOnMenuItemClickListener { item ->
            handleMenuItem(item.itemId)
        }

        binding.btnDiagnostics.setOnClickListener { showDisplayDiagnostics() }
        binding.btnOpenMedia.setOnClickListener { showMediaPicker() }
        binding.btnOpenAppOnTv.setOnClickListener { showAppPicker() }
        binding.btnReclaimTv.setOnClickListener { reclaimTv() }
        binding.playPause.setOnClickListener { togglePlayPause() }
        binding.stop.setOnClickListener { stopPlayback() }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val duration = player.duration
                if (duration > 0) {
                    val targetMs = duration * progress.toLong() / PROGRESS_MAX
                    player.seekTo(targetMs)
                    mirrorPlayer?.seekTo(targetMs)
                    binding.position.text = formatTime(targetMs)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                updateTransportUi()
            }
        })

        aspectMode = savedInstanceState?.getString(STATE_ASPECT_MODE)?.let { name ->
            runCatching { AspectMode.valueOf(name) }.getOrNull()
        } ?: AspectMode.FIT

        binding.aspectGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            aspectMode = when (checkedId) {
                R.id.aspectFit -> AspectMode.FIT
                R.id.aspectFill -> AspectMode.FILL
                else -> AspectMode.CROP
            }
            applyAspectMode()
        }
        binding.aspectGroup.check(
            when (aspectMode) {
                AspectMode.FIT -> R.id.aspectFit
                AspectMode.FILL -> R.id.aspectFill
                AspectMode.CROP -> R.id.aspectCrop
            }
        )

        binding.audioGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectAudioRoute(
                when (checkedId) {
                    R.id.audioTv -> AudioRoute.TV
                    R.id.audioTablet -> AudioRoute.TABLET
                    else -> AudioRoute.AUTO
                }
            )
        }
        binding.audioGroup.check(
            when (audioRoute) {
                AudioRoute.AUTO -> R.id.audioAuto
                AudioRoute.TV -> R.id.audioTv
                AudioRoute.TABLET -> R.id.audioTablet
            }
        )

        binding.btnPlayFileOnTv.setOnClickListener { showPlayFileOnTvPicker() }
        binding.remotePlayPause.setOnClickListener {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }
        binding.remoteRewind.setOnClickListener {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_REWIND)
        }
        binding.remoteForward.setOnClickListener {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        }
        binding.remoteStop.setOnClickListener {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
        }
        binding.remotePrev.setOnClickListener {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
        binding.remoteNext.setOnClickListener {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        }
        binding.remoteVolDown.setOnClickListener { adjustVolume(-1) }
        binding.remoteVolUp.setOnClickListener { adjustVolume(1) }

        binding.btnEnableNav.setOnClickListener { onEnableNavigationClicked() }
        binding.btnMouseRelay.setOnClickListener { toggleMouseRelay() }
        binding.btnMirrorDisplay.setOnClickListener { toggleMirrorDisplay() }
        binding.navUp.setOnClickListener { injectKey("KEYCODE_DPAD_UP") }
        binding.navDown.setOnClickListener { injectKey("KEYCODE_DPAD_DOWN") }
        binding.navLeft.setOnClickListener { injectKey("KEYCODE_DPAD_LEFT") }
        binding.navRight.setOnClickListener { injectKey("KEYCODE_DPAD_RIGHT") }
        binding.navOk.setOnClickListener { injectKey("KEYCODE_DPAD_CENTER") }
        binding.navBack.setOnClickListener { injectKey("KEYCODE_BACK") }
        binding.navMenu.setOnClickListener { injectKey("KEYCODE_MENU") }
        binding.navSendText.setOnClickListener { sendNavText() }
        binding.navEnter.setOnClickListener { injectKey("KEYCODE_ENTER") }
        binding.navTextInput.setOnEditorActionListener { _, actionId, event ->
            val isSend = actionId == EditorInfo.IME_ACTION_SEND ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                    event.action == KeyEvent.ACTION_DOWN)
            if (isSend) {
                sendNavText()
                true
            } else {
                false
            }
        }
        binding.navTouchpad.setOnTouchListener { view, event -> handleTouchpad(view, event) }

        mouseRelayEnabled = prefs.getBoolean(KEY_MOUSE_RELAY, false)
        restoreMediaState(savedInstanceState)
        updateDisplayStatus()
        updateStage()
        syncCursorOverlay()
        syncMousePointerCapture()
        if (savedInstanceState == null) {
            handleViewIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_HANDOFF_PACKAGE, handedOffPackage)
        outState.putString(STATE_HANDOFF_LABEL, handedOffLabel)
        outState.putString(STATE_ASPECT_MODE, aspectMode.name)
        currentMedia?.let { media ->
            outState.putString(STATE_MEDIA_URI, media.uri.toString())
            outState.putString(STATE_MEDIA_KIND, media.kind.name)
            outState.putString(STATE_MEDIA_TITLE, media.title)
            outState.putLong(STATE_MEDIA_POSITION, player.currentPosition.coerceAtLeast(0L))
            outState.putBoolean(STATE_MEDIA_PLAY_WHEN_READY, player.playWhenReady)
        }
    }

    private fun restoreMediaState(savedInstanceState: Bundle?) {
        val uriString = savedInstanceState?.getString(STATE_MEDIA_URI) ?: return
        val kindName = savedInstanceState.getString(STATE_MEDIA_KIND) ?: return
        val title = savedInstanceState.getString(STATE_MEDIA_TITLE) ?: return
        val kind = runCatching { MediaKind.valueOf(kindName) }.getOrNull() ?: return
        val media = MediaItemInfo(Uri.parse(uriString), kind, title)
        val position = savedInstanceState.getLong(STATE_MEDIA_POSITION, 0L)
        val playWhenReady = savedInstanceState.getBoolean(STATE_MEDIA_PLAY_WHEN_READY, false)

        currentMedia = media
        if (media.kind != MediaKind.PHOTO) {
            player.setMediaItem(MediaItem.fromUri(media.uri))
            player.prepare()
            if (position > 0L) {
                player.seekTo(position)
            }
            player.playWhenReady = playWhenReady
        }
    }

    override fun onStart() {
        super.onStart()
        displayManager.registerDisplayListener(displayListener, handler)
        registerAudioDeviceCallbackIfNeeded()
        refreshExternalDisplay()
        handler.removeCallbacks(progressUpdater)
        handler.post(progressUpdater)
    }

    override fun onResume() {
        super.onResume()
        applyAudioRoute()
        syncCursorOverlay()
        syncMousePointerCapture()
        updateNavUi()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::binding.isInitialized) return
        Log.i(TAG, "Window focus changed: $hasFocus")
        if (hasFocus) {
            syncMousePointerCapture()
        } else {
            handler.removeCallbacks(pointerCaptureVerifier)
            relayButtonDown = false
            hasLastMousePos = false
            consumedRelayKeys.clear()
            if (binding.btnMouseRelay.hasPointerCapture()) {
                binding.btnMouseRelay.releasePointerCapture()
            }
        }
        updateNavUi()
    }

    override fun onStop() {
        Log.i(TAG, "Activity onStop")
        handler.removeCallbacks(pointerCaptureVerifier)
        handler.removeCallbacks(progressUpdater)
        displayManager.unregisterDisplayListener(displayListener)
        unregisterAudioDeviceCallbackIfNeeded()
        relayButtonDown = false
        hasLastMousePos = false
        consumedRelayKeys.clear()
        if (binding.btnMouseRelay.hasPointerCapture()) {
            binding.btnMouseRelay.releasePointerCapture()
        }
        if (player.isPlaying) {
            player.pause()
        }
        mirrorPlayer?.let { mirror ->
            if (mirror.isPlaying) {
                mirror.pause()
            }
        }
        flushKeyRelay()
        // Keep relay cursor coordinates; dismiss the overlay windows until resume.
        dismissCursorPresentation()
        dismissMirrorPresentation()
        dismissPresentation()
        super.onStop()
    }

    override fun onDestroy() {
        flushKeyRelay()
        handler.removeCallbacksAndMessages(null)
        keyRelayBuffer.setLength(0)
        Shizuku.removeBinderReceivedListener(shizukuBinderReceived)
        Shizuku.removeBinderDeadListener(shizukuBinderDead)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionResult)
        if (shellService != null) {
            runCatching { Shizuku.unbindUserService(shellServiceArgs, shellConnection, true) }
            shellService = null
        }
        if (binding.btnMouseRelay.hasPointerCapture()) {
            binding.btnMouseRelay.releasePointerCapture()
        }
        dismissCursorPresentation()
        dismissPresentation()
        dismissMirrorPresentation()
        releaseMirrorPlayer()
        shellExecutor.shutdown()
        player.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Media selection
    // ---------------------------------------------------------------------

    private fun handleMenuItem(itemId: Int): Boolean = when (itemId) {
        R.id.action_open_video -> {
            pickVideo.launch(arrayOf("video/*"))
            true
        }

        R.id.action_open_audio -> {
            pickAudio.launch(arrayOf("audio/*"))
            true
        }

        R.id.action_open_photo -> {
            pickPhoto.launch(arrayOf("image/*"))
            true
        }

        R.id.action_open_url -> {
            showUrlDialog()
            true
        }

        R.id.action_diagnostics -> {
            showDisplayDiagnostics()
            true
        }

        R.id.action_stop -> {
            stopPlayback()
            true
        }

        else -> false
    }

    private fun showMediaPicker() {
        val choices = arrayOf(
            getString(R.string.open_video),
            getString(R.string.open_music),
            getString(R.string.open_photo),
            getString(R.string.open_network_url)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.open_media)
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> pickVideo.launch(arrayOf("video/*"))
                    1 -> pickAudio.launch(arrayOf("audio/*"))
                    2 -> pickPhoto.launch(arrayOf("image/*"))
                    3 -> showUrlDialog()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Handles ACTION_VIEW so media can be opened from other apps, e.g.
     * `adb shell am start -a android.intent.action.VIEW -d <uri> -t video/mp4`.
     */
    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return

        val mime = intent.type ?: contentResolver.getType(uri)
        val kind = when {
            mime?.startsWith("video/") == true -> MediaKind.VIDEO
            mime?.startsWith("audio/") == true -> MediaKind.AUDIO
            mime?.startsWith("image/") == true -> MediaKind.PHOTO
            looksLikeAudio(uri.toString()) -> MediaKind.AUDIO
            looksLikePhoto(uri.toString()) -> MediaKind.PHOTO
            else -> MediaKind.VIDEO
        }

        if (kind == MediaKind.PHOTO &&
            uri.scheme != "content" &&
            uri.scheme != "file"
        ) {
            Snackbar.make(
                binding.root,
                "Remote image URLs are not supported yet",
                Snackbar.LENGTH_LONG
            ).show()
            return
        }

        val title = queryDisplayName(uri)
            ?: uri.lastPathSegment
            ?: "Opened media"
        play(MediaItemInfo(uri, kind, title))
    }

    private fun openLocalMedia(uri: Uri, kind: MediaKind) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            // Some providers (e.g. the system photo picker) do not offer persisted grants.
            Log.d(TAG, "No persistable grant for $uri", e)
        }

        val title = queryDisplayName(uri)
            ?: uri.lastPathSegment
            ?: "Local ${kind.name.lowercase()}"

        play(MediaItemInfo(uri, kind, title))
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun showUrlDialog() {
        val input = EditText(this).apply {
            hint = "https://example.com/video.mp4"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val padding = (24 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(padding, padding / 3, padding, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Open network media")
            .setView(container)
            .setPositiveButton("Play") { _, _ ->
                val raw = input.text.toString().trim()
                val uri = Uri.parse(raw)
                val scheme = uri.scheme?.lowercase()
                if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
                    Snackbar.make(
                        binding.root,
                        "Enter an http:// or https:// URL",
                        Snackbar.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                val kind = if (looksLikeAudio(raw)) MediaKind.AUDIO else MediaKind.VIDEO
                play(MediaItemInfo(uri, kind, raw))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun looksLikeAudio(url: String): Boolean {
        val path = Uri.parse(url).lastPathSegment?.lowercase() ?: return false
        return AUDIO_EXTENSIONS.any { path.endsWith(it) }
    }

    private fun looksLikePhoto(url: String): Boolean {
        val path = Uri.parse(url).lastPathSegment?.lowercase() ?: return false
        return PHOTO_EXTENSIONS.any { path.endsWith(it) }
    }

    private fun play(media: MediaItemInfo) {
        routeChangePending = false
        currentMedia = media
        if (handedOffPackage != null) {
            handedOffPackage = null
            handedOffLabel = null
            clearPersistedHandoff()
            refreshExternalDisplay()
        }
        when (media.kind) {
            MediaKind.PHOTO -> {
                player.stop()
                player.clearMediaItems()
            }

            MediaKind.VIDEO, MediaKind.AUDIO -> {
                Log.i(TAG, "play() uri=${media.uri}")
                player.setMediaItem(MediaItem.fromUri(media.uri))
                player.prepare()
                player.play()
            }
        }
        if (mirrorEnabled && mirrorPlayer != null) {
            syncMirrorPlayer()
        }
        presentation?.render(media, aspectMode)
        updateStage()
    }

    private fun togglePlayPause() {
        val media = currentMedia
        if (media == null) {
            Snackbar.make(binding.root, "Choose media first", Snackbar.LENGTH_SHORT).show()
            return
        }
        if (media.kind == MediaKind.PHOTO) {
            Snackbar.make(binding.root, "Photo is already on screen", Snackbar.LENGTH_SHORT).show()
            return
        }
        if (player.isPlaying) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_ENDED) {
                player.seekTo(0)
                mirrorPlayer?.seekTo(0)
            }
            if (player.playbackState == Player.STATE_IDLE) {
                player.prepare()
            }
            player.play()
        }
    }

    private fun stopPlayback() {
        routeChangePending = false
        player.stop()
        player.clearMediaItems()
        currentMedia = null
        displayedTabletPhotoUri = null
        PhotoLoader.clear(binding.tabletPhoto)
        presentation?.render(null, aspectMode)
        updateStage()
    }

    // ---------------------------------------------------------------------
    // Launching existing apps on the TV
    // ---------------------------------------------------------------------

    private fun showAppPicker() {
        val display = findExternalDisplay()
        if (display == null) {
            Snackbar.make(
                binding.root,
                R.string.external_display_required,
                Snackbar.LENGTH_LONG
            ).show()
            return
        }

        val pm = packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcherIntent, 0)
            .asSequence()
            .filter { it.activityInfo.packageName != packageName }
            .filter { it.activityInfo.enabled }
            .filter {
                it.activityInfo.applicationInfo.category == ApplicationInfo.CATEGORY_AUDIO ||
                    it.activityInfo.applicationInfo.category == ApplicationInfo.CATEGORY_VIDEO
            }
            .map {
                LaunchableApp(
                    label = it.loadLabel(pm).toString(),
                    packageName = it.activityInfo.packageName,
                    activityName = it.activityInfo.name
                )
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
            .toList()

        if (apps.isEmpty()) {
            Snackbar.make(binding.root, R.string.no_launchable_media_apps, Snackbar.LENGTH_LONG).show()
            return
        }

        val labels = apps.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.choose_app)
            .setItems(labels) { _, which ->
                launchOnExternalDisplay(apps[which], display.displayId)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchOnExternalDisplay(app: LaunchableApp, displayId: Int) {
        val launchIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(app.packageName, app.activityName))
        beginHandoff(app, launchIntent, displayId)
    }

    private fun launchMediaOnExternalDisplay(
        app: LaunchableApp,
        viewIntent: Intent,
        displayId: Int
    ) {
        // Clone so the component/display flags do not leak into a later launch.
        val launchIntent = Intent(viewIntent)
            .setComponent(ComponentName(app.packageName, app.activityName))
        beginHandoff(app, launchIntent, displayId)
    }

    private fun beginHandoff(app: LaunchableApp, launchIntent: Intent, displayId: Int) {
        // Release the TV first. Otherwise our Presentation would stay on top of
        // the app we are about to launch.
        if (player.isPlaying) player.pause()
        dismissPresentation()
        handedOffPackage = app.packageName
        handedOffLabel = app.label
        prefs.edit()
            .putString(KEY_HANDOFF_PACKAGE, app.packageName)
            .putString(KEY_HANDOFF_LABEL, app.label)
            .apply()
        syncCursorOverlay()
        updateStage()
        updateDisplayStatus()

        // MULTIPLE_TASK keeps the launch on the requested display even if the
        // app already has a task on the tablet display.
        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        )

        val options = ActivityOptions.makeBasic()
            .setLaunchDisplayId(displayId)
            .toBundle()

        try {
            startActivity(launchIntent, options)
            Snackbar.make(
                binding.root,
                getString(R.string.handoff_active, app.label),
                Snackbar.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch ${app.packageName} on display $displayId", e)
            handedOffPackage = null
            handedOffLabel = null
            clearPersistedHandoff()
            updateStage()
            updateDisplayStatus()
            Snackbar.make(
                binding.root,
                getString(R.string.handoff_failed, app.label),
                Snackbar.LENGTH_LONG
            ).show()
        }
    }

    private fun reclaimTv() {
        // Taking the TV back means killing whatever was playing on the display.
        val offPackage = handedOffPackage
        if (offPackage != null) {
            runShell(arrayOf<String>("am", "force-stop", offPackage))
        }
        stopPlayback()
        handedOffPackage = null
        handedOffLabel = null
        clearPersistedHandoff()
        refreshExternalDisplay()
        updateStage()
        updateDisplayStatus()
    }

    private fun clearPersistedHandoff() {
        prefs.edit()
            .remove(KEY_HANDOFF_PACKAGE)
            .remove(KEY_HANDOFF_LABEL)
            .apply()
    }

    // ---------------------------------------------------------------------
    // External display handling
    // ---------------------------------------------------------------------

    private fun findExternalDisplay(): Display? {
        val presentationDisplays = displayManager
            .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .filter { it.displayId != Display.DEFAULT_DISPLAY && it.state == Display.STATE_ON }

        if (presentationDisplays.isNotEmpty()) {
            return presentationDisplays.first()
        }

        // Some vendor ROMs expose the HDMI display without the presentation flag.
        return displayManager.displays.firstOrNull {
            it.displayId != Display.DEFAULT_DISPLAY && it.state == Display.STATE_ON
        }
    }

    private fun refreshExternalDisplay() {
        syncCursorOverlay()
        syncMousePointerCapture()
        val external = findExternalDisplay()

        if (external == null) {
            dismissPresentation()
            handedOffPackage = null
            handedOffLabel = null
            clearPersistedHandoff()
            updateDisplayStatus()
            updateStage()
            return
        }

        if (handedOffPackage != null) {
            // Another app owns the TV. Keep our presentation out of its way.
            dismissPresentation()
            updateDisplayStatus()
            updateStage()
            return
        }

        if (presentation != null && presentationDisplayId == external.displayId) {
            updateDisplayStatus()
            return
        }

        dismissPresentation(reattach = false)

        val next = ExternalPresentation(this, external)
        next.setOnDismissListener {
            if (presentation === next) {
                presentation = null
                presentationDisplayId = Display.DEFAULT_DISPLAY
                updateStage()
                updateDisplayStatus()
            }
        }

        try {
            next.show()
        } catch (e: WindowManager.InvalidDisplayException) {
            Log.w(TAG, "Display ${external.displayId} rejected the presentation", e)
            Snackbar.make(
                binding.root,
                "External display rejected the presentation",
                Snackbar.LENGTH_LONG
            ).show()
            updateDisplayStatus()
            return
        }

        presentation = next
        presentationDisplayId = external.displayId
        next.render(currentMedia, aspectMode)
        updateStage()
        updateDisplayStatus()
    }

    private fun dismissPresentation(reattach: Boolean = true) {
        val current = presentation ?: return
        presentation = null
        presentationDisplayId = Display.DEFAULT_DISPLAY
        current.detachPlayer()
        current.setOnDismissListener(null)
        runCatching { current.dismiss() }
            .onFailure { Log.w(TAG, "Presentation dismissal failed", it) }
        if (reattach) {
            updateStage()
        }
    }

    private fun applyAspectMode() {
        binding.tabletPlayer.resizeMode = aspectMode.resizeMode
        binding.tabletPhoto.scaleType = aspectMode.imageScale
        presentation?.render(currentMedia, aspectMode)
        mirrorPresentation?.render(currentMedia, aspectMode)
    }

    // ---------------------------------------------------------------------
    // Audio routing
    // ---------------------------------------------------------------------

    /**
     * Changing the preferred device while a direct multichannel track is live
     * can kill that track on this platform. Rebuild the audio output so the
     * new device and the downmix processor are applied to a fresh track.
     */
    private fun selectAudioRoute(route: AudioRoute) {
        if (route == audioRoute) return
        audioRoute = route
        prefs.edit().putString(KEY_AUDIO_ROUTE, route.name).apply()

        if (currentMedia != null && player.mediaItemCount > 0) {
            pendingRoutePosition = player.currentPosition
            pendingRoutePlayWhenReady = player.playWhenReady
            routeChangePending = true
            player.stop()
            // stop() is asynchronous. If the player is already idle there will
            // be no state callback, so apply the change ourselves.
            if (player.playbackState == Player.STATE_IDLE) {
                handler.post { applyPendingRouteChange() }
            }
        } else {
            applyAudioRoute()
        }
        updateStage()
    }

    /**
     * Called once the player has fully stopped, so the old AudioTrack is gone
     * and setting a preferred device cannot race with its teardown.
     */
    private fun applyPendingRouteChange() {
        if (!routeChangePending) return
        routeChangePending = false
        val position = pendingRoutePosition
        val playWhenReady = pendingRoutePlayWhenReady
        applyAudioRoute()
        if (player.mediaItemCount == 0) return
        player.prepare()
        player.seekTo(position)
        player.playWhenReady = playWhenReady
        mirrorPlayer?.seekTo(position)
    }

    private fun applyAudioRoute() {
        if (isDestroyed || isFinishing) return
        val sink = audioSink ?: return
        val device = resolveAudioDevice(audioRoute)
        Log.i(
            TAG,
            "Audio route ${audioRoute.name} -> device=${device?.productName ?: "default"} " +
                "type=${device?.type ?: -1} external=${findExternalDisplay()?.displayId ?: -1}"
        )
        try {
            sink.setPreferredDevice(device)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to set preferred audio device for ${audioRoute.name}", e)
        }
    }

    private fun resolveAudioDevice(route: AudioRoute): AudioDeviceInfo? {
        val outputs = audioOutputs()
        val chosen = when (route) {
            AudioRoute.AUTO -> {
                if (findExternalDisplay() != null) {
                    outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_HDMI }
                        ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_HDMI_ARC }
                        ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_LINE_DIGITAL }
                } else null
            }
            AudioRoute.TV -> outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_HDMI }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_HDMI_ARC }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_LINE_DIGITAL }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
            AudioRoute.TABLET -> outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        }
        if (chosen == null && route != AudioRoute.AUTO) {
            Log.w(TAG, "No output device found for $route; outputs=${outputs.map { "${it.type}:${it.productName}" }}")
        }
        return chosen
    }

    private fun audioOutputs(): List<AudioDeviceInfo> {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            handler.post { applyAudioRoute() }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            handler.post { applyAudioRoute() }
        }
    }
    private var audioDeviceCallbackRegistered = false

    private fun registerAudioDeviceCallbackIfNeeded() {
        if (audioDeviceCallbackRegistered) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching { audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler) }
            .onSuccess { audioDeviceCallbackRegistered = true }
            .onFailure { Log.w(TAG, "Audio device callback registration failed", it) }
    }

    private fun unregisterAudioDeviceCallbackIfNeeded() {
        if (!audioDeviceCallbackRegistered) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
        audioDeviceCallbackRegistered = false
    }

    private fun findAudioDevice(type: Int): AudioDeviceInfo? =
        audioOutputs().firstOrNull { it.type == type }

    // ---------------------------------------------------------------------
    // Remote for a handed-off app
    // ---------------------------------------------------------------------

    private fun sendMediaKey(keyCode: Int) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val eventTime = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0)
        )
    }

    private fun adjustVolume(direction: Int) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
    }

    // ---------------------------------------------------------------------
    // Keyboard / mouse for the TV app (via Shizuku's shell user service)
    // ---------------------------------------------------------------------

    private fun updateNavUi() {
        val external = findExternalDisplay()
        val connected = shellService != null
        val label = handedOffLabel
        val hasExternalDisplay = external != null
        binding.navCard.visibility = if (hasExternalDisplay) View.VISIBLE else View.GONE
        binding.navControls.visibility = if (connected) View.VISIBLE else View.GONE
        binding.btnEnableNav.visibility = if (connected) View.GONE else View.VISIBLE
        binding.btnEnableNav.text = when {
            !isShizukuInstalled() -> getString(R.string.nav_install)
            !isShizukuRunning() -> getString(R.string.nav_start)
            else -> getString(R.string.nav_enable)
        }
        if (!hasExternalDisplay) return

        binding.navStatus.text = when {
            connected && mouseRelayEnabled && binding.btnMouseRelay.hasPointerCapture() ->
                getString(R.string.nav_status_mouse_ready, tvDisplayId())
            connected && mouseRelayEnabled ->
                getString(R.string.nav_status_mouse_pending)
            connected -> getString(R.string.nav_status_ready, label ?: "the TV app")
            !isShizukuInstalled() -> getString(R.string.nav_status_setup)
            !isShizukuRunning() -> getString(R.string.nav_status_no_service)
            else -> getString(R.string.nav_status_setup)
        }
        binding.btnMouseRelay.text = getString(
            if (mouseRelayEnabled) R.string.nav_mouse_on else R.string.nav_mouse_off
        )
        binding.btnMouseRelay.isEnabled = connected && findExternalDisplay() != null
        binding.btnMirrorDisplay.text = getString(
            if (mirrorEnabled) R.string.nav_mirror_on else R.string.nav_mirror_off
        )
        binding.btnMirrorDisplay.isEnabled = findExternalDisplay() != null
    }

    private fun isShizukuInstalled(): Boolean = runCatching {
        packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
    }.isSuccess

    private fun isShizukuRunning(): Boolean = runCatching {
        Shizuku.pingBinder()
    }.getOrDefault(false)

    private fun onEnableNavigationClicked() {
        if (!isShizukuInstalled()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.nav_install)
                .setMessage(R.string.nav_install_message)
                .setPositiveButton(R.string.nav_open_shizuku) { _, _ ->
                    openShizukuInstallPage()
                }
                .setNegativeButton("Close", null)
                .show()
            return
        }

        if (!isShizukuRunning()) {
            showShizukuStartDialog()
            return
        }

        when (runCatching { Shizuku.checkSelfPermission() }.getOrDefault(-1)) {
            PackageManager.PERMISSION_GRANTED -> bindShellService()
            else -> {
                shizukuPermissionRequested = true
                runCatching {
                    Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST)
                }.onFailure {
                    Log.w(TAG, "Could not request Shizuku permission", it)
                    shizukuPermissionRequested = false
                }
            }
        }
    }

    private fun showShizukuStartDialog() {
        val command = shizukuStartCommand()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.nav_start)
            .setMessage(
                "Shizuku's shell service must be running. Pick either way:\n\n"
                    + "1. On the tablet, no PC: open Shizuku, use “Start via Wireless debugging”, "
                    + "finish Pairing, then tap Start.\n\n"
                    + "2. Over ADB (wireless ADB is fine):\n\n$command\n\n"
                    + "Then come back and tap Enable navigation."
            )
            .setPositiveButton(R.string.nav_copy_command) { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Shizuku start", command))
                Snackbar.make(binding.root, R.string.nav_copied, Snackbar.LENGTH_SHORT).show()
            }
            .setNeutralButton(R.string.nav_open_shizuku) { _, _ ->
                openShizukuInstallPage()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /**
     * Shizuku 13 no longer ships start.sh. The lib itself is the starter, and
     * its exact path depends on the installed APK, so build it from the package
     * info instead of hardcoding a path that changes on every update.
     */
    private fun shizukuStartCommand(): String {
        val nativeLibDir = runCatching {
            packageManager.getApplicationInfo(SHIZUKU_PACKAGE, 0).nativeLibraryDir
        }.getOrNull()
        return if (nativeLibDir != null) {
            "adb shell $nativeLibDir/libshizuku.so"
        } else {
            "adb shell <path shown by Shizuku's “View command”>"
        }
    }

    private fun openShizukuInstallPage() {
        val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        if (launch != null) {
            runCatching { startActivity(launch) }
            return
        }
        runCatching {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://shizuku.rikka.app/download/")
                )
            )
        }
    }

    private fun bindShellService() {
        if (shellService != null) return
        // Clear any stale binding first; otherwise Shizuku can think the
        // service is already bound and never call back after a recycle.
        runCatching { Shizuku.unbindUserService(shellServiceArgs, shellConnection, true) }
        runCatching {
            Shizuku.bindUserService(shellServiceArgs, shellConnection)
        }.onFailure {
            Log.w(TAG, "Could not bind Shizuku shell service", it)
            Snackbar.make(
                binding.root,
                "Navigation helper failed: ${it.message}",
                Snackbar.LENGTH_LONG
            ).show()
            handler.removeCallbacks(rebindShellService)
            handler.postDelayed(rebindShellService, REBIND_DELAY_MS)
        }
    }

    private fun runShell(command: Array<String>) {
        val service = shellService
        if (service == null) {
            updateNavUi()
            handler.removeCallbacks(rebindShellService)
            handler.post(rebindShellService)
            return
        }
        // Shizuku exec() is a synchronous AIDL call that blocks the caller
        // until the shell process finishes. MIUI's `input` command can take
        // a couple of seconds, which used to freeze the whole UI (the 2s
        // pause users felt after every tap). Fire it off a worker thread so
        // touches, drags and scrolls stay responsive.
        shellExecutor.execute {
            try {
                service.exec(command)
                Log.d(TAG, "Shell: ${command.joinToString(" ")}")
            } catch (e: RemoteException) {
                Log.w(TAG, "Shell command failed: ${command.joinToString(" ")}", e)
                shellService = null
                handler.post {
                    syncMousePointerCapture()
                    updateNavUi()
                }
                handler.removeCallbacks(rebindShellService)
                handler.postDelayed(rebindShellService, REBIND_DELAY_MS)
            }
        }
    }

    private fun tvDisplayId(): Int = findExternalDisplay()?.displayId ?: Display.DEFAULT_DISPLAY

    private fun injectKey(keyCodeName: String) {
        runShell(arrayOf("input", "-d", tvDisplayId().toString(), "keyevent", keyCodeName))
    }

    private fun injectTap(x: Int, y: Int, inputSource: String = "touchscreen") {
        val id = tvDisplayId().toString()
        val size = tvDisplaySize()
        val maxX = (size.x - 1).coerceAtLeast(0)
        val maxY = (size.y - 1).coerceAtLeast(0)
        val tvX = x.coerceIn(0, maxX)
        val tvY = y.coerceIn(0, maxY)
        runShell(
            arrayOf(
                "input", inputSource, "-d", id, "tap", tvX.toString(), tvY.toString()
            )
        )
    }

    private fun injectSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        val id = tvDisplayId().toString()
        val size = tvDisplaySize()
        val maxX = (size.x - 1).coerceAtLeast(0)
        val maxY = (size.y - 1).coerceAtLeast(0)
        runShell(
            arrayOf(
                "input", "touchscreen", "-d", id, "swipe",
                x1.coerceIn(0, maxX).toString(), y1.coerceIn(0, maxY).toString(),
                x2.coerceIn(0, maxX).toString(), y2.coerceIn(0, maxY).toString(),
                durationMs.toString()
            )
        )
    }

    private fun sendNavText() {
        val text = binding.navTextInput.text?.toString().orEmpty()
        if (text.isEmpty()) return
        runShell(arrayOf("input", "-d", tvDisplayId().toString(), "text", encodeInputText(text)))
        binding.navTextInput.text?.clear()
        Snackbar.make(binding.root, R.string.nav_text_sent, Snackbar.LENGTH_SHORT).show()
    }

    private fun encodeInputText(text: String): String = text.replace(" ", "%s")

    private var touchLastX = 0f
    private var touchLastY = 0f
    private var isTouchDragging = false
    private var touchMoved = false

    private fun handleTouchpad(view: View, event: MotionEvent): Boolean {
        val external = findExternalDisplay()
        if (external == null) {
            Snackbar.make(binding.root, R.string.nav_mouse_no_display, Snackbar.LENGTH_SHORT).show()
            return false
        }
        if (shellService == null) {
            Snackbar.make(binding.root, R.string.nav_mouse_no_service, Snackbar.LENGTH_SHORT).show()
            updateNavUi()
            return false
        }
        val size = tvDisplaySize()
        val maxX = (size.x - 1).coerceAtLeast(0).toFloat()
        val maxY = (size.y - 1).coerceAtLeast(0).toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                (view.parent as? ViewGroup)?.requestDisallowInterceptTouchEvent(true)
                touchDownX = event.x
                touchDownY = event.y
                touchLastX = event.x
                touchLastY = event.y
                touchDownTime = event.eventTime
                touchMoved = false
                isTouchDragging = false
                isScrolling = false
                wasTwoFingerGesture = false
                if (!hasRelayCursorPos) {
                    relayCursorX = size.x / 2f
                    relayCursorY = size.y / 2f
                    hasRelayCursorPos = true
                }
                syncCursorOverlay()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    scrollAnchorX = (event.getX(0) + event.getX(1)) / 2f
                    scrollAnchorY = (event.getY(0) + event.getY(1)) / 2f
                    isScrolling = true
                    wasTwoFingerGesture = true
                    touchMoved = true
                    lastScrollMs = event.eventTime
                    return true
                }
                return false
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val remainingCount = event.pointerCount - 1
                if (remainingCount >= 2) {
                    val indices = (0 until event.pointerCount).filter { it != event.actionIndex }
                    val i0 = indices[0]
                    val i1 = indices[1]
                    scrollAnchorX = (event.getX(i0) + event.getX(i1)) / 2f
                    scrollAnchorY = (event.getY(i0) + event.getY(i1)) / 2f
                } else {
                    isScrolling = false
                    val remainingIdx = if (event.actionIndex == 0 && event.pointerCount > 1) 1 else 0
                    touchLastX = event.getX(remainingIdx)
                    touchLastY = event.getY(remainingIdx)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (isScrolling && event.pointerCount >= 2) {
                    val now = event.eventTime
                    if (now - lastScrollMs < 50L) return true
                    val cx = (event.getX(0) + event.getX(1)) / 2f
                    val cy = (event.getY(0) + event.getY(1)) / 2f
                    val dy = cy - scrollAnchorY
                    if (kotlin.math.abs(dy) > 5f) {
                        scrollAnchorX = cx
                        scrollAnchorY = cy
                        lastScrollMs = now
                        injectScrollAtCursor(dy.toInt())
                        Log.i(TAG, "Touchpad scroll dy=${dy.toInt()} tv=(${relayCursorX.toInt()},${relayCursorY.toInt()}) display=${tvDisplayId()}")
                    }
                    return true
                }
                if (wasTwoFingerGesture) {
                    // Ignore leftover single-finger drift immediately after lifting a scroll finger.
                    touchLastX = event.x
                    touchLastY = event.y
                    return true
                }
                val dx = event.x - touchLastX
                val dy = event.y - touchLastY
                touchLastX = event.x
                touchLastY = event.y
                val dist = Math.hypot((event.x - touchDownX).toDouble(), (event.y - touchDownY).toDouble()).toFloat()
                if (dist > 8f) {
                    touchMoved = true
                    isTouchDragging = true
                }
                if (isTouchDragging) {
                    val gain = 3.0f
                    relayCursorX = (relayCursorX + dx * gain).coerceIn(0f, maxX)
                    relayCursorY = (relayCursorY + dy * gain).coerceIn(0f, maxY)
                    cursorPresentation?.movePointerPx(relayCursorX.toInt(), relayCursorY.toInt())
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!touchMoved && !wasTwoFingerGesture && event.eventTime - touchDownTime < 300L) {
                    val tvPoint = if (view === binding.root) {
                        // Mirror mode maps tablet screen touch directly onto the mirrored TV coordinates.
                        val tablet = tabletDisplaySize()
                        Point(
                            (event.rawX / tablet.x.coerceAtLeast(1) * size.x).toInt()
                                .coerceIn(0, (size.x - 1).coerceAtLeast(0)),
                            (event.rawY / tablet.y.coerceAtLeast(1) * size.y).toInt()
                                .coerceIn(0, (size.y - 1).coerceAtLeast(0))
                        )
                    } else {
                        // Touchpad tap clicks at the displayed cursor position.
                        Point(
                            relayCursorX.toInt().coerceIn(0, (size.x - 1).coerceAtLeast(0)),
                            relayCursorY.toInt().coerceIn(0, (size.y - 1).coerceAtLeast(0))
                        )
                    }
                    relayCursorX = tvPoint.x.toFloat()
                    relayCursorY = tvPoint.y.toFloat()
                    hasRelayCursorPos = true
                    cursorPresentation?.movePointerPx(tvPoint.x, tvPoint.y)
                    injectTap(tvPoint.x, tvPoint.y, inputSource = "mouse")
                    Log.i(TAG, "Touchpad tap tv=(${tvPoint.x},${tvPoint.y}) display=${tvDisplayId()} shell=${shellService != null}")
                }
                touchMoved = false
                isTouchDragging = false
                isScrolling = false
                wasTwoFingerGesture = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isScrolling = false
                touchMoved = false
                isTouchDragging = false
                wasTwoFingerGesture = false
                return true
            }
        }
        return true
    }

    /** Inject a vertical scroll at the current TV cursor position. */
    private fun injectScrollAtCursor(dy: Int) {
        val size = tvDisplaySize()
        val maxX = (size.x - 1).coerceAtLeast(0)
        val maxY = (size.y - 1).coerceAtLeast(0)
        val x = relayCursorX.toInt().coerceIn(0, maxX)
        val safeMargin = minOf(80, maxY / 2)
        val y = relayCursorY.toInt().coerceIn(safeMargin, (maxY - safeMargin).coerceAtLeast(safeMargin))
        val dir = if (dy > 0) 1 else -1
        val distance = (kotlin.math.abs(dy) * 2).coerceIn(120, 420)
        injectSwipe(
            x,
            (y + dir * distance / 2).coerceIn(0, maxY),
            x,
            (y - dir * distance / 2).coerceIn(0, maxY),
            180
        )
        Log.i(TAG, "Touchpad scroll injected dy=$dy dir=$dir dist=$distance tv=($x,$y) display=${tvDisplayId()}")
    }

    private fun mapToTv(x: Float, y: Float, view: View): Point {
        val size = tvDisplaySize()
        return Point(
            (x / view.width.coerceAtLeast(1) * size.x).toInt().coerceIn(0, (size.x - 1).coerceAtLeast(0)),
            (y / view.height.coerceAtLeast(1) * size.y).toInt().coerceIn(0, (size.y - 1).coerceAtLeast(0))
        )
    }

    private fun tvDisplaySize(): Point {
        val display = findExternalDisplay() ?: return Point(1920, 1080)
        val size = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(size)
        return size
    }

    private fun tabletDisplaySize(): Point {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return Point(1920, 1080)
        val size = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(size)
        return size
    }

    /**
     * While the relay is ON, the mouse belongs to the TV and cannot touch
     * the tablet UI at all — clicks become TV taps at the TV cursor, moves
     * are not allowed to reach the tablet. Escape hatch: toggle "Mouse → TV"
     * OFF.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (
            isTabletMirrorInputActive() &&
            (event.source and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN
        ) {
            return handleTouchpad(binding.root, event)
        }
        if (inputRelayActive() &&
            (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
        ) {
            if (binding.btnMouseRelay.hasPointerCapture()) return true
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                if (!relayButtonDown) {
                    relayButtonDown = true
                    injectRelayTapOnce()
                }
            } else if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                relayButtonDown = false
            }
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    /**
     * Extended-screen relay. Physical mouse events that normally drive the
     * tablet's own pointer are converted here and injected into the TV app,
     * with a cursor we draw on the TV display so the user always has feedback.
     */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (handleMouseMotionEvent(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    private fun handleMouseMotionEvent(event: MotionEvent, fromCapture: Boolean = false): Boolean {
        val isMouseSource = event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
        if (!inputRelayActive() || (!fromCapture && !isMouseSource)) {
            return false
        }
        return when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE -> {
                relayPointerEvent(event)
                true
            }

            MotionEvent.ACTION_SCROLL -> {
                relayScrollEvent(event)
                true
            }

            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_DOWN -> {
                if (!relayButtonDown) {
                    relayButtonDown = true
                    relayButtonPress(event.actionButton)
                }
                true
            }

            MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val handled = relayButtonDown
                relayButtonDown = false
                handled
            }

            else -> false
        }
    }

    /**
     * Physical keyboard relay. Letters are batched briefly so typing into the
     * TV app does not pay one shell-exec per keystroke; special keys (Enter,
     * Backspace, arrows, Esc→Back, Tab) are forwarded as key events.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (inputRelayActive() && relayMouseWheelKey(event)) return true
        val typingLocally = binding.navTextInput.hasFocus() && !mouseRelayEnabled
        val shouldRelay = inputRelayActive() &&
            !typingLocally &&
            (event.source and InputDevice.SOURCE_ANY) != 0 &&
            !event.isSystem &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_UP &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_MUTE
        if (shouldRelay) {
            if (relayKeyEvent(event)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun inputRelayActive(): Boolean {
        if (mouseRelayEnabled && shellService != null && findExternalDisplay() != null) return true
        return isTabletMirrorInputActive()
    }

    private fun isTabletMirrorInputActive(): Boolean =
        mirrorEnabled && mirrorPresentation != null && handedOffPackage == null &&
            shellService != null && findExternalDisplay() != null

    private fun relayGain(): Float = 2.75f

    private fun relayPointerEvent(event: MotionEvent) {
        // Prefer raw relative deltas (AXIS_RELATIVE_X/Y): HyperOS's global
        // mouse controller pollutes absolute positions but relative motion
        // survives untouched — this keeps cursor tracking stable on both
        // halves of the screen. Sum batched historical samples as well so fast
        // movements do not drop deltas.
        var relX = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
        var relY = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        for (i in 0 until event.historySize) {
            relX += event.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, i)
            relY += event.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, i)
        }
        if (relX != 0f || relY != 0f) {
            applyRelayDelta(relX, relY)
            maybeLogRelayInput(event, "capture")
            return
        }

        // Fallback: absolute delta (touchpad-style hover). Re-anchor on each
        // event so small movements always advance; discard a teleport sample
        // but re-anchor so subsequent movement can recover.
        if (!hasLastMousePos) {
            lastMouseX = event.x
            lastMouseY = event.y
            hasLastMousePos = true
            return
        }
        val dx = event.x - lastMouseX
        val dy = event.y - lastMouseY
        if (kotlin.math.abs(dx) > RELAY_JUMP_PX || kotlin.math.abs(dy) > RELAY_JUMP_PX) {
            // Drop the jump without moving the TV cursor, then recover from
            // the new tablet coordinate on the next event.
            Log.d(TAG, "Relay teleport ignored d=(${dx.toInt()},${dy.toInt()})")
            lastMouseX = event.x
            lastMouseY = event.y
            return
        }
        if (dx == 0f && dy == 0f) return
        applyRelayDelta(dx, dy)
        lastMouseX = event.x
        lastMouseY = event.y
        maybeLogRelayInput(event, "hover")
    }

    /** Move the TV cursor by the given delta, clamped to the TV bounds. */
    private fun applyRelayDelta(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        val gain = relayGain()
        val size = tvDisplaySize()
        val tabletSize = tabletDisplaySize()
        val scaleX = size.x.toFloat() / tabletSize.x.coerceAtLeast(1)
        val scaleY = size.y.toFloat() / tabletSize.y.coerceAtLeast(1)
        val maxX = (size.x - 1).coerceAtLeast(0).toFloat()
        val maxY = (size.y - 1).coerceAtLeast(0).toFloat()
        relayCursorX = (relayCursorX + dx * gain * scaleX).coerceIn(0f, maxX)
        relayCursorY = (relayCursorY + dy * gain * scaleY).coerceIn(0f, maxY)
        cursorPresentation?.movePointerPx(relayCursorX.toInt(), relayCursorY.toInt())
    }

    /** Rate-limited: what the app *received* vs what it computed. */
    private fun maybeLogRelayInput(event: MotionEvent, path: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRelayLogMs < RELAY_LOG_MIN_MS) return
        lastRelayLogMs = now
        Log.i(
            TAG,
            "Relay $path rel=(${event.getAxisValue(MotionEvent.AXIS_RELATIVE_X).toInt()}," +
                "${event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y).toInt()}) " +
                "pos=(${event.x.toInt()},${event.y.toInt()}) hist=${event.historySize} " +
                "cursor=(${relayCursorX.toInt()},${relayCursorY.toInt()})"
        )
    }

    /**
     * The on-TV cursor is only our own overlay; no shell moves are injected
     * while the pointer glides. Continuous mouse-source (or even touchscreen-
     * source) MOVE injections get mirrored by HyperOS's global mouse-cursor
     * controller back to the tablet pointer, which used to teleport the
     * physical cursor and trash the deltas. Interaction events (clicks,
     * scrolls, text) still inject, one-shot at the cursor position.
     */

    private fun relayButtonPress(button: Int) {
        when (button) {
            MotionEvent.BUTTON_SECONDARY -> injectKey("KEYCODE_BACK")
            MotionEvent.BUTTON_TERTIARY -> injectKey("KEYCODE_DPAD_CENTER")
            else -> injectRelayTapOnce()
        }
    }

    private fun injectRelayTapOnce() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRelayClickMs < RELAY_CLICK_DEDUPE_MS) return
        lastRelayClickMs = now
        Log.i(TAG, "Relay click at (${relayCursorX.toInt()},${relayCursorY.toInt()})")
        injectTap(relayCursorX.toInt(), relayCursorY.toInt(), inputSource = "mouse")
    }

    private fun relayScrollEvent(event: MotionEvent) {
        Log.d(
            TAG,
            "Mouse scroll axes: v=${event.getAxisValue(MotionEvent.AXIS_VSCROLL)} " +
                "h=${event.getAxisValue(MotionEvent.AXIS_HSCROLL)}"
        )
        injectScrollAtCursor(
            event.getAxisValue(MotionEvent.AXIS_VSCROLL),
            event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        )
    }

    private fun relayMouseWheelKey(event: KeyEvent): Boolean {
        val device = InputDevice.getDevice(event.deviceId) ?: return false
        if (!device.supportsSource(InputDevice.SOURCE_MOUSE)) return false

        val axes = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> 1f to 0f
            KeyEvent.KEYCODE_DPAD_DOWN -> -1f to 0f
            KeyEvent.KEYCODE_DPAD_LEFT -> 0f to -1f
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0f to 1f
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            Log.i(
                TAG,
                "Mouse wheel key mapped to scroll: device=${device.name} " +
                    "key=${event.keyCode} repeat=${event.repeatCount}"
            )
            injectScrollAtCursor(axes.first, axes.second)
        }
        return event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP
    }

    private fun injectScrollAtCursor(vertical: Float, horizontal: Float) {
        if (kotlin.math.abs(vertical) < 0.01f && kotlin.math.abs(horizontal) < 0.01f) return
        val size = tvDisplaySize()
        val x = relayCursorX.toInt().coerceIn(0, (size.x - 1).coerceAtLeast(0))
        val y = relayCursorY.toInt().coerceIn(0, (size.y - 1).coerceAtLeast(0))
        val service = shellService ?: return
        val displayId = tvDisplayId()
        shellExecutor.execute {
            try {
                if (!service.injectScroll(displayId, x, y, vertical, horizontal)) {
                    Log.w(TAG, "Mouse-wheel injection was rejected on display $displayId")
                }
            } catch (e: RemoteException) {
                Log.w(TAG, "Mouse-wheel injection failed on display $displayId", e)
                shellService = null
                handler.post {
                    syncMousePointerCapture()
                    updateNavUi()
                }
                handler.removeCallbacks(rebindShellService)
                handler.postDelayed(rebindShellService, REBIND_DELAY_MS)
            }
        }
    }

    private fun relayKeyEvent(event: KeyEvent): Boolean {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                consumedRelayKeys.remove(event.keyCode)
                val mapped = when (event.keyCode) {
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "KEYCODE_ENTER"
                    KeyEvent.KEYCODE_SPACE -> "KEYCODE_SPACE"
                    KeyEvent.KEYCODE_DEL -> "KEYCODE_DEL"
                    KeyEvent.KEYCODE_FORWARD_DEL -> "KEYCODE_FORWARD_DEL"
                    KeyEvent.KEYCODE_DPAD_UP -> "KEYCODE_DPAD_UP"
                    KeyEvent.KEYCODE_DPAD_DOWN -> "KEYCODE_DPAD_DOWN"
                    KeyEvent.KEYCODE_DPAD_LEFT -> "KEYCODE_DPAD_LEFT"
                    KeyEvent.KEYCODE_DPAD_RIGHT -> "KEYCODE_DPAD_RIGHT"
                    KeyEvent.KEYCODE_DPAD_CENTER -> "KEYCODE_DPAD_CENTER"
                    KeyEvent.KEYCODE_ESCAPE -> "KEYCODE_BACK"
                    KeyEvent.KEYCODE_TAB -> "KEYCODE_TAB"
                    else -> null
                }
                if (mapped != null) {
                    flushKeyRelay()
                    injectKey(mapped)
                    consumedRelayKeys.add(event.keyCode)
                    return true
                }
                val unicode = event.getUnicodeChar()
                val isCombining = (unicode and KeyCharacterMap.COMBINING_ACCENT) != 0
                if (unicode >= 0x20 && !isCombining) {
                    keyRelayBuffer.append(unicode.toChar())
                    if (keyRelayBuffer.length >= RELAY_KEY_BATCH) {
                        flushKeyRelay()
                    } else {
                        handler.removeCallbacks(keyRelayFlusher)
                        handler.postDelayed(keyRelayFlusher, RELAY_KEY_FLUSH_MS)
                    }
                    consumedRelayKeys.add(event.keyCode)
                    return true
                }
                // Unknown/system key (e.g. volume): let the tablet keep it.
                return false
            }

            KeyEvent.ACTION_UP -> return consumedRelayKeys.remove(event.keyCode)
        }
        return false
    }

    private fun flushKeyRelay() {
        handler.removeCallbacks(keyRelayFlusher)
        val text = keyRelayBuffer.toString()
        keyRelayBuffer.setLength(0)
        if (text.isNotEmpty()) {
            runShell(
                arrayOf("input", "-d", tvDisplayId().toString(), "text", encodeInputText(text))
            )
        }
    }

    private fun toggleMouseRelay() {
        if (mouseRelayEnabled) {
            mouseRelayEnabled = false
            prefs.edit().putBoolean(KEY_MOUSE_RELAY, false).apply()
            hasLastMousePos = false
            relayButtonDown = false
            consumedRelayKeys.clear()
            if (binding.btnMouseRelay.hasPointerCapture()) {
                binding.btnMouseRelay.releasePointerCapture()
            }
            restoreLocalInput()
            updateNavUi()
            Snackbar.make(
                binding.root, R.string.nav_mouse_handle_off, Snackbar.LENGTH_SHORT
            ).show()
            return
        }
        if (findExternalDisplay() == null) {
            Snackbar.make(
                binding.root, R.string.nav_mouse_no_display, Snackbar.LENGTH_SHORT
            ).show()
            return
        }
        if (shellService == null) {
            Snackbar.make(
                binding.root, R.string.nav_mouse_no_service, Snackbar.LENGTH_SHORT
            ).show()
            return
        }
        mouseRelayEnabled = true
        hasLastMousePos = false
        relayButtonDown = false
        hasRelayCursorPos = true
        prefs.edit().putBoolean(KEY_MOUSE_RELAY, true).apply()
        val size = tvDisplaySize()
        relayCursorX = size.x / 2f
        relayCursorY = size.y / 2f
        syncCursorOverlay()
        cursorPresentation?.movePointerPx(size.x / 2, size.y / 2)
        syncMousePointerCapture()
        updateNavUi()
        Snackbar.make(
            binding.root, R.string.nav_mouse_hint, Snackbar.LENGTH_SHORT
        ).show()
    }

    /**
     * Relay is going off: drop the batched key buffer and let the tablet have
     * its mouse and keyboard back.
     */
    private fun restoreLocalInput() {
        flushKeyRelay()
        syncCursorOverlay()
    }

    private fun syncMousePointerCapture() {
        if (!::binding.isInitialized) return
        val shouldCapture = mouseRelayEnabled &&
            shellService != null &&
            findExternalDisplay() != null &&
            hasWindowFocus()
        if (shouldCapture) {
            if (!binding.btnMouseRelay.hasFocus()) {
                Log.i(TAG, "Mouse relay view focus request=${binding.btnMouseRelay.requestFocus()}")
            }
            if (!binding.btnMouseRelay.hasPointerCapture()) {
                Log.i(
                    TAG,
                    "Requesting mouse pointer capture: windowFocus=${hasWindowFocus()} " +
                        "viewFocus=${binding.btnMouseRelay.hasFocus()}"
                )
                binding.btnMouseRelay.requestPointerCapture()
                handler.removeCallbacks(pointerCaptureVerifier)
                handler.postDelayed(pointerCaptureVerifier, POINTER_CAPTURE_CHECK_MS)
            }
        } else {
            handler.removeCallbacks(pointerCaptureVerifier)
            if (binding.btnMouseRelay.hasPointerCapture()) {
                binding.btnMouseRelay.releasePointerCapture()
            }
        }
    }

    // ---------------------------------------------------------------------
    // Display mirroring (external display content on the tablet screen)
    // ---------------------------------------------------------------------

    private fun toggleMirrorDisplay() {
        if (mirrorEnabled) {
            mirrorEnabled = false
            prefs.edit().putBoolean(KEY_MIRROR_DISPLAY, false).apply()
            releaseMirrorPlayer()
            dismissMirrorPresentation()
            updateStage()
            updateNavUi()
            Snackbar.make(
                binding.root, R.string.nav_mirror_off, Snackbar.LENGTH_SHORT
            ).show()
            return
        }
        if (findExternalDisplay() == null) {
            Snackbar.make(
                binding.root, R.string.nav_mouse_no_display, Snackbar.LENGTH_SHORT
            ).show()
            return
        }
        if (currentMedia == null) {
            Snackbar.make(
                binding.root, R.string.nav_mirror_no_media, Snackbar.LENGTH_LONG
            ).show()
            return
        }
        mirrorEnabled = true
        prefs.edit().putBoolean(KEY_MIRROR_DISPLAY, true).apply()
        updateStage()
        updateNavUi()
        Snackbar.make(
            binding.root, R.string.nav_mirror_hint, Snackbar.LENGTH_SHORT
        ).show()
    }

    private fun updateMirrorSurface() {
        val external = findExternalDisplay()
        val shouldMirror = mirrorEnabled && external != null && handedOffPackage == null && currentMedia != null

        if (mirrorPresentation != null && (!shouldMirror || mirrorPresentationDisplayId != Display.DEFAULT_DISPLAY)) {
            dismissMirrorPresentation()
        }
        if (!shouldMirror) {
            releaseMirrorPlayer()
            return
        }

        val mirror = mirrorPlayer
        if (mirror == null) {
            val defaultDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return
            val created = ensureMirrorPlayer()
            val next = ExternalPresentation(this, defaultDisplay)
            next.setOnDismissListener {
                if (mirrorPresentation === next) {
                    mirrorPresentation = null
                    mirrorPresentationDisplayId = Display.DEFAULT_DISPLAY
                    exitMirrorModeOnBack.isEnabled = false
                }
            }
            try {
                next.show()
            } catch (e: WindowManager.InvalidDisplayException) {
                Log.w(TAG, "Tablet mirror presentation rejected by display ${Display.DEFAULT_DISPLAY}", e)
                runCatching { next.dismiss() }
                releaseMirrorPlayer()
                return
            }
            mirrorPresentation = next
            mirrorPresentationDisplayId = Display.DEFAULT_DISPLAY
            exitMirrorModeOnBack.isEnabled = true
            next.render(currentMedia, aspectMode)
            next.attachPlayer(created)
            syncMirrorPlayer()
        } else {
            mirrorPresentation?.render(currentMedia, aspectMode)
        }
    }

    private fun dismissMirrorPresentation() {
        val current = mirrorPresentation ?: return
        mirrorPresentation = null
        mirrorPresentationDisplayId = Display.DEFAULT_DISPLAY
        exitMirrorModeOnBack.isEnabled = false
        current.detachPlayer()
        current.setOnDismissListener(null)
        runCatching { current.dismiss() }
            .onFailure { Log.w(TAG, "Mirror presentation dismissal failed", it) }
    }

    private fun releaseMirrorPlayer() {
        val mirror = mirrorPlayer
        mirrorPlayer = null
        if (mirror != null) {
            runCatching { mirror.release() }
                .onFailure { Log.w(TAG, "Mirror player release failed", it) }
        }
    }

    private fun ensureMirrorPlayer(): ExoPlayer {
        mirrorPlayer?.let { return it }
        val created = ExoPlayer.Builder(this)
            .setRenderersFactory(
                AudioSinkRenderersFactory(
                    this,
                    onSinkCreated = { },
                    isTabletRoute = { false }
                )
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                false
            )
            .build()
        // The mirror is silent and must not steal audio focus or open an AudioTrack.
        created.trackSelectionParameters = created.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        created.setVolume(0f)
        mirrorPlayer = created
        return created
    }

    private fun syncMirrorPlayer() {
        val mirror = mirrorPlayer ?: return
        val media = currentMedia ?: return
        if (media.kind == MediaKind.PHOTO) {
            runCatching { mirror.stop() }
            return
        }
        if (mirror.mediaItemCount > 0) {
            runCatching { mirror.stop() }
        }
        mirror.setMediaItem(MediaItem.fromUri(media.uri))
        mirror.prepare()
        mirror.playWhenReady = player.playWhenReady
        mirror.seekTo(player.currentPosition)
    }

    /**
     * A transparent, non-input window that only draws the relay cursor on the
     * TV. Type presentations sit above the TV app but do not take input, so
     * the handed-off app stays fully interactive underneath.
     */
    private fun syncCursorOverlay() {
        val external = findExternalDisplay()
        val hasShell = shellService != null
        val shouldShow = hasShell && (
            mouseRelayEnabled ||
                handedOffPackage != null ||
                (mirrorEnabled && handedOffPackage == null)
            )
        if (!shouldShow || external == null) {
            dismissCursorPresentation()
            return
        }
        if (!hasRelayCursorPos) {
            val size = tvDisplaySize()
            relayCursorX = size.x / 2f
            relayCursorY = size.y / 2f
            hasRelayCursorPos = true
        }
        if (cursorPresentation != null && cursorPresentationDisplayId == external.displayId) {
            cursorPresentation?.movePointerPx(relayCursorX.toInt(), relayCursorY.toInt())
            return
        }
        dismissCursorPresentation()
        val next = CursorPresentation(this, external)
        try {
            next.show()
            Log.i(TAG, "Cursor overlay shown on display ${external.displayId} at (${relayCursorX.toInt()},${relayCursorY.toInt()}) relay=$mouseRelayEnabled handoff=$handedOffPackage")
        } catch (e: Exception) {
            Log.w(TAG, "Cursor overlay rejected by display ${external.displayId}", e)
            cursorPresentation = null
            cursorPresentationDisplayId = Display.DEFAULT_DISPLAY
            return
        }
        cursorPresentation = next
        cursorPresentationDisplayId = external.displayId
        next.movePointerPx(relayCursorX.toInt(), relayCursorY.toInt())
    }

    private fun dismissCursorPresentation() {
        cursorPresentation?.let { current ->
            runCatching { current.dismiss() }
                .onFailure { Log.w(TAG, "Cursor overlay dismissal failed", it) }
        }
        cursorPresentation = null
        cursorPresentationDisplayId = Display.DEFAULT_DISPLAY
    }

    /**
     * Presentation that draws only the relayed mouse cursor. FLAG_SECURE is
     * required because the HDMI display is protected; the window flags keep
     * it from ever taking focus or touches.
     */
    private class CursorPresentation(context: Context, display: Display) :
        Presentation(ContextThemeWrapper(context, R.style.Theme_NexView), display) {

        private val cursorView by lazy { CursorView(this.context) }
        val displayId: Int = display.displayId

        init {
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
        }

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(
                cursorView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        fun movePointerPx(x: Int, y: Int) {
            cursorView.setCursor(x, y)
        }
    }

    /**
     * Traditional arrow pointer drawn at absolute TV coordinates: white with
     * a black outline so it reads on any background the TV might show.
     */
    private class CursorView(context: Context) : View(context) {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
            setShadowLayer(4f, 1f, 2f, 0xB4000000.toInt())
        }

        private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * resources.displayMetrics.density
            color = Color.BLACK
        }

        private val pointerPath = Path()
        private var px = 0f
        private var py = 0f

        fun setCursor(x: Int, y: Int) {
            px = x.toFloat()
            py = y.toFloat()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Fixed ~30 px arrows, standard cursor size on any TV resolution.
            val s = 1.8f
            pointerPath.reset()
            pointerPath.moveTo(px, py)
            pointerPath.lineTo(px, py + 17f * s)      // back edge
            pointerPath.lineTo(px + 4f * s, py + 13.2f * s)   // notch
            pointerPath.lineTo(px + 6.6f * s, py + 19.4f * s) // tail
            pointerPath.lineTo(px + 9.2f * s, py + 18.1f * s)
            pointerPath.lineTo(px + 6.6f * s, py + 12f * s)
            pointerPath.lineTo(px + 13.6f * s, py + 12f * s)
            pointerPath.close()
            canvas.drawPath(pointerPath, fillPaint)
            canvas.drawPath(pointerPath, outlinePaint)
        }
    }

    /**
     * Hands a selected local/remote file to an installed player on the TV, so
     * the TV app does not need library navigation on a touch-less screen.
     */
    private fun showPlayFileOnTvPicker() {
        val media = currentMedia
        if (media == null) {
            Snackbar.make(
                binding.root,
                R.string.choose_media_first,
                Snackbar.LENGTH_SHORT
            ).show()
            return
        }

        val display = findExternalDisplay()
        if (display == null) {
            Snackbar.make(
                binding.root,
                R.string.external_display_required,
                Snackbar.LENGTH_LONG
            ).show()
            return
        }

        val mime = contentResolver.getType(media.uri) ?: when (media.kind) {
            MediaKind.VIDEO -> "video/*"
            MediaKind.AUDIO -> "audio/*"
            MediaKind.PHOTO -> "image/*"
        }

        val viewIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(media.uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        val pm = packageManager
        val handlers = pm.queryIntentActivities(viewIntent, PackageManager.MATCH_DEFAULT_ONLY)
            .asSequence()
            .filter { it.activityInfo.packageName != packageName }
            .filter { it.activityInfo.enabled }
            .map {
                LaunchableApp(
                    label = it.loadLabel(pm).toString(),
                    packageName = it.activityInfo.packageName,
                    activityName = it.activityInfo.name
                )
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
            .toList()

        if (handlers.isEmpty()) {
            Snackbar.make(
                binding.root,
                R.string.no_app_for_media,
                Snackbar.LENGTH_LONG
            ).show()
            return
        }

        val labels = handlers.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.open_file_on_tv)
            .setItems(labels) { _, which ->
                launchMediaOnExternalDisplay(
                    handlers[which],
                    viewIntent,
                    display.displayId
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * ExoPlayer can only drive one PlayerView surface at a time. Video goes to
     * the external screen when a presentation exists; otherwise it stays local.
     */
    private fun syncPlayerSurface() {
        val media = currentMedia
        val external = presentation

        if (external != null && media?.kind == MediaKind.VIDEO) {
            if (binding.tabletPlayer.player === player) {
                binding.tabletPlayer.player = null
            }
            external.attachPlayer(player)
        } else {
            external?.detachPlayer()
            if (binding.tabletPlayer.player !== player) {
                binding.tabletPlayer.player = player
            }
        }
    }

    // ---------------------------------------------------------------------
    // UI state
    // ---------------------------------------------------------------------

    private fun updateStage() {
        val media = currentMedia
        val onExternal = presentation != null
        val handoffLabel = handedOffLabel
        val mirroring = mirrorEnabled && handedOffPackage == null &&
            findExternalDisplay() != null && currentMedia != null

        // While the TV owns playback the tablet is a controller, not a second
        // screen: no duplicate video/photo surface, just title and controls.
        // While mirroring is on, the tablet screen hosts the mirrored content
        // and touches are routed to the external display instead.
        val showLocalVideo =
            media?.kind == MediaKind.VIDEO && !onExternal && !mirroring && handoffLabel == null
        binding.tabletPlayer.visibility = if (showLocalVideo) View.VISIBLE else View.GONE

        val showPhotoLocally =
            media?.kind == MediaKind.PHOTO && !onExternal && !mirroring && handoffLabel == null
        binding.tabletPhoto.visibility = if (showPhotoLocally) View.VISIBLE else View.GONE

        val showStage =
            handoffLabel == null && !onExternal && !mirroring && media?.kind != MediaKind.AUDIO
        binding.tabletStage.visibility = if (showStage) View.VISIBLE else View.GONE

        // While mirroring, the tablet screen is an input surface for the TV:
        // the scrollable content area must not steal touches meant for the TV.
        binding.root.requestDisallowInterceptTouchEvent(mirroring)

        binding.tabletStageMessage.visibility =
            if (media == null) View.VISIBLE else View.GONE
        binding.tabletStageMessage.text = getString(R.string.stage_idle)

        val photoMedia = if (showPhotoLocally) media else null
        if (photoMedia != null) {
            val loaded = if (displayedTabletPhotoUri == photoMedia.uri && binding.tabletPhoto.drawable != null) {
                true
            } else {
                PhotoLoader.display(binding.tabletPhoto, photoMedia.uri).also { ok ->
                    displayedTabletPhotoUri = if (ok) photoMedia.uri else null
                }
            }
            if (!loaded) {
                binding.tabletPhoto.visibility = View.GONE
                binding.tabletStageMessage.visibility = View.VISIBLE
                binding.tabletStageMessage.text = "Could not load photo"
            }
        } else if (displayedTabletPhotoUri != null || binding.tabletPhoto.drawable != null) {
            displayedTabletPhotoUri = null
            PhotoLoader.clear(binding.tabletPhoto)
        }

        binding.mediaTitle.text = media?.title ?: getString(R.string.no_media)
        val kindText = when (media?.kind) {
            MediaKind.VIDEO -> "Video"
            MediaKind.AUDIO -> "Audio"
            MediaKind.PHOTO -> "Photo"
            null -> ""
        }
        binding.mediaKind.text = when {
            media == null -> ""
            handoffLabel != null -> "$kindText · TV is showing $handoffLabel"
            onExternal && media.kind == MediaKind.AUDIO ->
                "$kindText · playing on " +
                    if (audioRoute == AudioRoute.TABLET) "tablet speakers" else "TV / HDMI"
            onExternal -> "$kindText · playing on the TV"
            else -> kindText
        }

        syncPlayerSurface()
        updateTransportUi()
        updateHandoffUi()
        updateMirrorSurface()
    }

    private fun updateTransportUi() {
        val playable = currentMedia != null && currentMedia?.kind != MediaKind.PHOTO

        binding.playPause.isEnabled = playable
        binding.stop.isEnabled = currentMedia != null
        binding.seekBar.isEnabled = playable
        binding.playPause.text =
            if (player.isPlaying) getString(R.string.pause) else getString(R.string.play)

        val duration = player.duration
        if (duration > 0 && !isUserSeeking) {
            val progress = (player.currentPosition * PROGRESS_MAX / duration).toInt()
            binding.seekBar.progress = progress.coerceIn(0, PROGRESS_MAX)
            binding.duration.text = formatTime(duration)
        } else if (duration <= 0) {
            binding.seekBar.progress = 0
            binding.duration.text = "--:--"
        }

        binding.position.text = formatTime(player.currentPosition)
    }

    private fun formatTime(positionMs: Long): String {
        if (positionMs <= 0 || positionMs == C.TIME_UNSET) return "00:00"
        val totalSeconds = positionMs / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    private fun updateDisplayStatus() {
        val external = findExternalDisplay()

        if (external != null) {
            val mode = external.mode
            binding.displayStatusTitle.text = "External display detected"
            binding.displayStatusDetail.text = buildString {
                append(external.name)
                append(" · id ")
                append(external.displayId)
                append(" · ")
                append(mode.physicalWidth)
                append("×")
                append(mode.physicalHeight)
                append(" @ ")
                append(mode.refreshRate.toInt())
                append(" Hz")
                when {
                    handedOffLabel != null -> {
                        append(" · handed to ")
                        append(handedOffLabel)
                    }

                    presentation != null -> append(" · independent rendering active")
                    else -> append(" · presentation not active")
                }
            }
        } else {
            val count = displayManager.displays.size
            binding.displayStatusTitle.text = "No external display"
            binding.displayStatusDetail.text =
                "$count display(s) exposed including the built-in panel. " +
                    "Connect HDMI and tap Inspect displays."
        }

        updateHandoffUi()
    }

    private fun updateHandoffUi() {
        val label = handedOffLabel
        val hasExternal = findExternalDisplay() != null
        binding.btnReclaimTv.visibility = if (label != null) View.VISIBLE else View.GONE
        binding.handoffDetail.text = if (label != null) {
            getString(R.string.handoff_active, label)
        } else {
            getString(R.string.handoff_detail)
        }
        binding.btnOpenAppOnTv.isEnabled = hasExternal
        binding.remoteCard.visibility = if (label != null) View.VISIBLE else View.GONE
        binding.remoteDetail.text = if (label != null) {
            getString(R.string.remote_controlling, label)
        } else {
            getString(R.string.remote_detail)
        }
        binding.btnPlayFileOnTv.visibility =
            if (currentMedia != null && hasExternal) View.VISIBLE else View.GONE
        updateNavUi()
    }

    // ---------------------------------------------------------------------
    // Diagnostics (the Case A / Case B checkpoint)
    // ---------------------------------------------------------------------

    private fun showDisplayDiagnostics() {
        val report = buildDisplayReport()
        Log.i(TAG, report)

        MaterialAlertDialogBuilder(this)
            .setTitle("Display diagnostics")
            .setMessage(report)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy") { _, _ -> copyToClipboard(report) }
            .show()
    }

    private fun buildDisplayReport(): String = buildString {
        val presentationDisplays =
            displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)

        appendLine("DISPLAY MANAGER")
        appendLine("Presentation category: ${presentationDisplays.size} display(s)")
        appendLine("All displays: ${displayManager.displays.size}")
        appendLine()

        displayManager.displays.forEach { display ->
            appendLine("• ${display.name}")
            appendLine(
                "  id=${display.displayId}  state=${stateLabel(display.state)}  " +
                    "flags=${flagLabels(display.flags)}"
            )
            val mode = display.mode
            appendLine(
                "  ${mode.physicalWidth}×${mode.physicalHeight} @ " +
                    "${mode.refreshRate.toInt()} Hz"
            )
            appendLine("  HDR: ${hdrLabel(display)}")
            appendLine()
        }

        appendLine("CASE A: a display with id != 0 and flag PRESENTATION appears above.")
        appendLine("        Independent rendering should work.")
        appendLine("CASE B: only the built-in display is listed. HyperOS is")
        appendLine("        mirroring the tablet; no Presentation surface exists.")
        appendLine()
        appendLine("Audio: Android routes playback to hdmi when media renders on")
        appendLine("       the external display (verified via dumpsys audio).")
    }

    private fun stateLabel(state: Int): String = when (state) {
        Display.STATE_OFF -> "off"
        Display.STATE_ON -> "on"
        Display.STATE_DOZE -> "doze"
        Display.STATE_DOZE_SUSPEND -> "doze-suspend"
        Display.STATE_VR -> "vr"
        else -> "unknown($state)"
    }

    private fun flagLabels(flags: Int): String {
        val labels = mutableListOf<String>()
        if ((flags and Display.FLAG_SECURE) != 0) labels += "SECURE"
        if ((flags and Display.FLAG_SUPPORTS_PROTECTED_BUFFERS) != 0) labels += "PROTECTED"
        if ((flags and Display.FLAG_PRIVATE) != 0) labels += "PRIVATE"
        if ((flags and Display.FLAG_PRESENTATION) != 0) labels += "PRESENTATION"
        if ((flags and Display.FLAG_ROUND) != 0) labels += "ROUND"
        return if (labels.isEmpty()) "none" else labels.joinToString("|")
    }

    @Suppress("DEPRECATION")
    private fun hdrLabel(display: Display): String {
        val types = display.hdrCapabilities?.supportedHdrTypes ?: return "none"
        if (types.isEmpty()) return "none"
        return types.joinToString { type ->
            when (type) {
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
                Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
                Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
                Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
                else -> "type $type"
            }
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Mi Pad display diagnostics", text))
        Snackbar.make(binding.root, "Diagnostics copied", Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "NexView"
        private const val PROGRESS_MAX = 1000
        private const val PROGRESS_INTERVAL_MS = 500L
        private const val STATE_HANDOFF_PACKAGE = "handoff_package"
        private const val STATE_HANDOFF_LABEL = "handoff_label"
        private const val STATE_ASPECT_MODE = "aspect_mode"
        private const val STATE_MEDIA_URI = "media_uri"
        private const val STATE_MEDIA_KIND = "media_kind"
        private const val STATE_MEDIA_TITLE = "media_title"
        private const val STATE_MEDIA_POSITION = "media_position"
        private const val STATE_MEDIA_PLAY_WHEN_READY = "media_play_when_ready"
        private const val PREFS_NAME = "mipad_media_settings"
        private const val KEY_AUDIO_ROUTE = "audio_route"
        private const val KEY_HANDOFF_PACKAGE = "handoff_package"
        private const val KEY_HANDOFF_LABEL = "handoff_label"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PERMISSION_REQUEST = 4201
        private const val REBIND_DELAY_MS = 2_000L
        private const val CENTER_GAIN = 0.707f
        private const val SURROUND_GAIN = 0.707f
        private const val KEY_MOUSE_RELAY = "mouse_relay"
        private const val KEY_MIRROR_DISPLAY = "mirror_display"
        private const val RELAY_JUMP_PX = 200f
        private const val RELAY_CLICK_DEDUPE_MS = 80L
        private const val POINTER_CAPTURE_CHECK_MS = 300L
        private const val MIRROR_SYNC_DRIFT_MS = 500L

        private const val RELAY_KEY_BATCH = 8
        private const val RELAY_KEY_FLUSH_MS = 150L
        private const val RELAY_LOG_MIN_MS = 500L

        private val AUDIO_EXTENSIONS = listOf(
            ".mp3", ".m4a", ".aac", ".flac", ".ogg", ".wav", ".opus"
        )
        private val PHOTO_EXTENSIONS = listOf(
            ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".heic", ".heif"
        )
    }

    private enum class AudioRoute { AUTO, TV, TABLET }

    /**
     * Keeps a handle to the ExoPlayer audio sink so the app can force PCM
     * playback through the tablet speaker or HDMI, independent of the display
     * the video is rendered on.
     */
    private class AudioSinkRenderersFactory(
        context: Context,
        private val onSinkCreated: (DefaultAudioSink) -> Unit,
        private val isTabletRoute: () -> Boolean
    ) : DefaultRenderersFactory(context) {

        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink {
            val sink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(
                    arrayOf(RouteDownmixAudioProcessor(isTabletRoute))
                )
                .build()
            onSinkCreated(sink)
            return sink
        }
    }

    /**
     * Keeps multichannel PCM mixable with the built-in speaker. A 5.1 direct
     * track cannot be routed to the stereo speaker, so downmix before the
     * AudioTrack is created while the tablet output is selected.
     */
    private class RouteDownmixAudioProcessor(
        private val downmixEnabled: () -> Boolean
    ) : BaseAudioProcessor() {

        private var matrix: ChannelMixingMatrix? = null

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            val inputChannels = inputAudioFormat.channelCount
            val supportedEncoding = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
                inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
            val outputFormat = AudioProcessor.AudioFormat(
                inputAudioFormat.sampleRate,
                2,
                inputAudioFormat.encoding
            )
            val shouldDownmix = downmixEnabled() && inputChannels > 2 &&
                supportedEncoding &&
                AudioMixingUtil.canMix(inputAudioFormat, outputFormat)
            matrix = if (shouldDownmix) stereoDownmixMatrix(inputChannels) else null
            return if (shouldDownmix) outputFormat else AudioProcessor.AudioFormat.NOT_SET
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val mixingMatrix = matrix ?: return
            val frames = inputBuffer.remaining() / inputAudioFormat.bytesPerFrame
            val output = replaceOutputBuffer(frames * outputAudioFormat.bytesPerFrame)
            AudioMixingUtil.mix(
                inputBuffer,
                inputAudioFormat,
                output,
                outputAudioFormat,
                mixingMatrix,
                frames,
                /* accumulate= */ false,
                /* clipFloatOutput= */ true
            )
            output.flip()
        }

        override fun onReset() {
            matrix = null
        }

        /**
         * Media3 only ships default coefficients for mono and stereo, so a
         * 6-channel track switched to the speaker used to crash in
         * ChannelMixingMatrix.create. Build the fold-down ourselves from the
         * Android channel order (FL, FR, FC, LFE, BL, BR, ...), then normalise
         * so a loud passage cannot clip the little speaker.
         */
        private fun stereoDownmixMatrix(inputChannels: Int): ChannelMixingMatrix {
            val roles = channelRoles(inputChannels)
            val left = FloatArray(inputChannels)
            val right = FloatArray(inputChannels)
            if (roles != null) {
                roles.forEachIndexed { index, role ->
                    when (role) {
                        Role.FL -> left[index] = 1f
                        Role.FR -> right[index] = 1f
                        Role.FC -> {
                            left[index] = CENTER_GAIN
                            right[index] = CENTER_GAIN
                        }
                        Role.SURROUND_LEFT -> left[index] = SURROUND_GAIN
                        Role.SURROUND_RIGHT -> right[index] = SURROUND_GAIN
                        Role.BACK_CENTER -> {
                            left[index] = 0.5f
                            right[index] = 0.5f
                        }
                        Role.LFE -> Unit // Bass is not reproducible on a tablet speaker.
                    }
                }
            } else {
                // Unknown layout: split channels evenly rather than fail.
                for (index in 0 until inputChannels) {
                    if (index % 2 == 0) left[index] = 1f else right[index] = 1f
                }
            }
            val scale = maxOf(left.sum(), right.sum(), 1f)
            val coefficients = FloatArray(inputChannels * 2)
            for (index in 0 until inputChannels) {
                coefficients[index * 2] = left[index] / scale
                coefficients[index * 2 + 1] = right[index] / scale
            }
            return ChannelMixingMatrix(inputChannels, 2, coefficients)
        }

        private fun channelRoles(channels: Int): Array<Role>? = when (channels) {
            3 -> arrayOf(Role.FL, Role.FR, Role.FC)
            4 -> arrayOf(Role.FL, Role.FR, Role.SURROUND_LEFT, Role.SURROUND_RIGHT)
            5 -> arrayOf(Role.FL, Role.FR, Role.FC, Role.SURROUND_LEFT, Role.SURROUND_RIGHT)
            6 -> arrayOf(
                Role.FL, Role.FR, Role.FC, Role.LFE, Role.SURROUND_LEFT, Role.SURROUND_RIGHT
            )
            7 -> arrayOf(
                Role.FL, Role.FR, Role.FC, Role.LFE, Role.SURROUND_LEFT, Role.SURROUND_RIGHT,
                Role.BACK_CENTER
            )
            8 -> arrayOf(
                Role.FL, Role.FR, Role.FC, Role.LFE, Role.SURROUND_LEFT, Role.SURROUND_RIGHT,
                Role.SURROUND_LEFT, Role.SURROUND_RIGHT
            )
            10 -> arrayOf(
                Role.FL, Role.FR, Role.FC, Role.LFE, Role.SURROUND_LEFT, Role.SURROUND_RIGHT,
                Role.SURROUND_LEFT, Role.SURROUND_RIGHT, Role.SURROUND_LEFT, Role.SURROUND_RIGHT
            )
            12 -> arrayOf(
                Role.FL, Role.FR, Role.FC, Role.LFE, Role.SURROUND_LEFT, Role.SURROUND_RIGHT,
                Role.SURROUND_LEFT, Role.SURROUND_RIGHT, Role.SURROUND_LEFT, Role.SURROUND_RIGHT,
                Role.SURROUND_LEFT, Role.SURROUND_RIGHT
            )
            else -> null
        }

        private enum class Role { FL, FR, FC, LFE, SURROUND_LEFT, SURROUND_RIGHT, BACK_CENTER }
    }

    private data class LaunchableApp(
        val label: String,
        val packageName: String,
        val activityName: String
    )
}
