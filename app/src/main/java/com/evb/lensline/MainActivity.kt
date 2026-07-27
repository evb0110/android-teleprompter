package com.evb.lensline

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.Range
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.evb.lensline.asr.EmbeddedAsr
import com.evb.lensline.media.AudioCaptureResult
import com.evb.lensline.media.AudioCaptureSession
import com.evb.lensline.media.PublishedRecording
import com.evb.lensline.media.RecordingFinalizer
import com.evb.lensline.tracking.ScriptAligner
import com.evb.lensline.tracking.ScriptDocument
import com.evb.lensline.ui.TeleprompterPresenter
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private val backgroundExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val preferences by lazy { getSharedPreferences(PREFERENCES, MODE_PRIVATE) }
    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (REQUIRED_PERMISSIONS.all { result[it] == true }) {
            pendingSettings?.let(::showRecording)
        } else {
            showPermissionExplanation()
        }
    }

    private var screen = Screen.SETUP
    private var embeddedAsr: EmbeddedAsr? = null
    private var asrFailure: Throwable? = null
    private var asrInitializing = false
    private var pendingSettings: RecordingSettings? = null
    private var ultraHdSupported = false

    private var cameraProvider: ProcessCameraProvider? = null
    private var activeRecording: Recording? = null
    private var audioSession: AudioCaptureSession? = null
    private var audioPreparationFailure: Throwable? = null
    private var temporaryVideo: File? = null
    private var temporaryAudio: File? = null
    private var captureStarted = false
    private var stopping = false
    private var presenter: TeleprompterPresenter? = null
    private var aligner: ScriptAligner? = null
    private var publishedRecording: PublishedRecording? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        screen == Screen.FINALIZING -> {
                            Toast.makeText(
                                this@MainActivity,
                                "Please wait for the recording to finish saving",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }

                        screen == Screen.RECORDING && captureStarted -> {
                            stopRecording("Stopped by Back")
                        }

                        screen != Screen.SETUP -> showSetup()
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                }
            },
        )
        showSetup()
        initializeAsr()
        discoverCameraCapabilities()
    }

    override fun onStop() {
        super.onStop()
        if (screen == Screen.RECORDING && !stopping) {
            if (captureStarted) {
                stopRecording("Recording stopped because the app left the foreground")
            } else {
                stopping = true
                cameraProvider?.unbindAll()
                showSetup()
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing && screen != Screen.RECORDING) {
            embeddedAsr?.close()
            backgroundExecutor.shutdown()
        }
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (screen == Screen.RECORDING && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    manuallyAdjust(-MANUAL_STEP_WORDS)
                    return true
                }

                KeyEvent.KEYCODE_VOLUME_UP -> {
                    manuallyAdjust(MANUAL_STEP_WORDS)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showSetup() {
        screen = Screen.SETUP
        captureStarted = false
        stopping = false
        activeRecording = null
        audioSession = null
        publishedRecording = null
        cameraProvider?.unbindAll()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showSystemBars()
        setContentView(R.layout.activity_setup)

        val scriptEditor = findViewById<EditText>(R.id.scriptEditor)
        val qualitySpinner = findViewById<Spinner>(R.id.qualitySpinner)
        val mirrorSwitch = findViewById<CheckBox>(R.id.mirrorSwitch)
        val fontSeek = findViewById<SeekBar>(R.id.fontSizeSeek)
        val zoneSeek = findViewById<SeekBar>(R.id.readingZoneSeek)
        val sensitivitySeek = findViewById<SeekBar>(R.id.sensitivitySeek)
        val startButton = findViewById<Button>(R.id.startButton)

        scriptEditor.setText(preferences.getString(KEY_SCRIPT, "").orEmpty())
        mirrorSwitch.isChecked = preferences.getBoolean(KEY_MIRROR, false)
        val savedFontSize = preferences.getInt(KEY_FONT_SIZE, DEFAULT_FONT_SIZE)
        val migratedFontSize = if (savedFontSize == LEGACY_DEFAULT_FONT_SIZE) {
            DEFAULT_FONT_SIZE
        } else {
            savedFontSize.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)
        }
        fontSeek.progress = migratedFontSize - MIN_FONT_SIZE
        zoneSeek.progress = preferences.getInt(KEY_READING_ZONE, DEFAULT_READING_ZONE)
        sensitivitySeek.progress = preferences.getInt(KEY_SENSITIVITY, DEFAULT_SENSITIVITY)
        configureQualitySpinner(qualitySpinner)
        updateSeekLabels()
        listOf(fontSeek, zoneSeek, sensitivitySeek).forEach { seek ->
            seek.setOnSeekBarChangeListener(SimpleSeekListener(::updateSeekLabels))
        }
        updateModelStatus()

        startButton.setOnClickListener {
            val script = scriptEditor.text.toString().trim()
            if (ScriptDocument.from(script).tokens.size < 2) {
                scriptEditor.error = "Paste at least two words before recording"
                return@setOnClickListener
            }
            val settings = RecordingSettings(
                script = script,
                requestedQuality = if (
                    ultraHdSupported && qualitySpinner.selectedItemPosition == 1
                ) {
                    Quality.UHD
                } else {
                    Quality.FHD
                },
                mirrorRecording = mirrorSwitch.isChecked,
                fontSizeSp = MIN_FONT_SIZE + fontSeek.progress,
                readingZonePercent = zoneSeek.progress,
                sensitivity = sensitivitySeek.progress,
            )
            persist(settings)
            pendingSettings = settings
            if (hasRequiredPermissions()) {
                showRecording(settings)
            } else {
                permissionsLauncher.launch(REQUIRED_PERMISSIONS)
            }
        }
    }

    private fun showRecording(settings: RecordingSettings) {
        screen = Screen.RECORDING
        captureStarted = false
        stopping = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        setContentView(R.layout.activity_recording)

        val document = ScriptDocument.from(settings.script)
        aligner = ScriptAligner(
            scriptWords = document.tokens.map { it.value },
            sensitivity = settings.sensitivity,
        )
        val scroll = findViewById<ScrollView>(R.id.teleprompterScroll)
        val text = findViewById<TextView>(R.id.teleprompterText)
        text.textSize = settings.fontSizeSp.toFloat()
        val readingLineFraction = readingLineFraction(settings.readingZonePercent)
        presenter = TeleprompterPresenter(document, scroll, text, readingLineFraction)
        positionReadingZone(scroll, text, readingLineFraction)

        findViewById<Button>(R.id.stopButton).setOnClickListener {
            stopRecording("Stopped")
        }
        findViewById<TextView>(R.id.trackingStatus).text = if (embeddedAsr != null) {
            "OFFLINE TRACKING"
        } else {
            "MANUAL MODE · ASR UNAVAILABLE"
        }

        bindFrontCamera(settings)
    }

    private fun bindFrontCamera(settings: RecordingSettings) {
        val previewView = findViewById<PreviewView>(R.id.previewView)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener(
            {
                try {
                    val provider = future.get()
                    if (screen != Screen.RECORDING || stopping) {
                        provider.unbindAll()
                        return@addListener
                    }
                    cameraProvider = provider
                    provider.unbindAll()
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val qualitySelector = QualitySelector.from(
                        settings.requestedQuality,
                        FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD),
                    )
                    val recorder = Recorder.Builder()
                        .setQualitySelector(qualitySelector)
                        .build()
                    val videoCapture = VideoCapture.Builder(recorder)
                        .setTargetFrameRate(Range(30, 30))
                        .setMirrorMode(
                            if (settings.mirrorRecording) {
                                MirrorMode.MIRROR_MODE_ON
                            } else {
                                MirrorMode.MIRROR_MODE_OFF
                            },
                        )
                        .build()
                    provider.bindToLifecycle(
                        this,
                        CameraSelector.DEFAULT_FRONT_CAMERA,
                        preview,
                        videoCapture,
                    )
                    startCountdown(videoCapture)
                } catch (error: Throwable) {
                    Log.e(TAG, "Unable to bind the front camera", error)
                    showFatalResult("Camera unavailable", error.message.orEmpty())
                }
            },
            ContextCompat.getMainExecutor(this),
        )
    }

    private fun startCountdown(videoCapture: VideoCapture<Recorder>) {
        val countdown = findViewById<TextView>(R.id.countdownText)
        fun tick(number: Int) {
            if (screen != Screen.RECORDING || stopping) return
            if (number == 0) {
                countdown.text = ""
                startCapture(videoCapture)
                return
            }
            countdown.text = number.toString()
            countdown.postDelayed({ tick(number - 1) }, 1_000)
        }
        tick(3)
    }

    private fun startCapture(videoCapture: VideoCapture<Recorder>) {
        val workingDirectory = File(cacheDir, "recordings").apply { mkdirs() }
        val sessionId = System.currentTimeMillis()
        temporaryVideo = File(workingDirectory, "camera-$sessionId.mp4")
        temporaryAudio = File(workingDirectory, "microphone-$sessionId.m4a")
        audioPreparationFailure = null

        val speechSession = try {
            embeddedAsr?.createSession { hypothesis, isFinal ->
                onSpeechHypothesis(hypothesis, isFinal)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to create ASR session; continuing in manual mode", error)
            runOnUiThread {
                findViewById<TextView>(R.id.trackingStatus)?.text = "MANUAL MODE · ASR ERROR"
            }
            null
        }

        audioSession = try {
            AudioCaptureSession(
                outputFile = checkNotNull(temporaryAudio),
                speechSession = speechSession,
            )
        } catch (error: Throwable) {
            speechSession?.close()
            audioPreparationFailure = error
            Log.e(TAG, "Unable to prepare microphone audio", error)
            findViewById<TextView>(R.id.trackingStatus).apply {
                text = "AUDIO ERROR · VIDEO RECOVERY ONLY"
                setTextColor(Color.rgb(255, 73, 106))
            }
            null
        }

        val outputOptions = FileOutputOptions.Builder(checkNotNull(temporaryVideo)).build()
        activeRecording = videoCapture.output
            .prepareRecording(this, outputOptions)
            .start(ContextCompat.getMainExecutor(this)) { event ->
                handleVideoEvent(event, workingDirectory)
            }
    }

    private fun handleVideoEvent(event: VideoRecordEvent, workingDirectory: File) {
        when (event) {
            is VideoRecordEvent.Start -> {
                captureStarted = true
                findViewById<Button>(R.id.stopButton).isEnabled = true
                findViewById<TextView>(R.id.elapsedText).text = "REC 00:00"
                try {
                    audioSession?.start()
                } catch (error: Throwable) {
                    audioPreparationFailure = error
                    Log.e(TAG, "Microphone capture could not start", error)
                }
            }

            is VideoRecordEvent.Status -> {
                val seconds = event.recordingStats.recordedDurationNanos / 1_000_000_000L
                findViewById<TextView>(R.id.elapsedText).text = String.format(
                    Locale.US,
                    "REC %02d:%02d",
                    seconds / 60,
                    seconds % 60,
                )
            }

            is VideoRecordEvent.Finalize -> {
                captureStarted = false
                activeRecording = null
                audioSession?.requestStop()
                val video = checkNotNull(temporaryVideo)
                val audio = checkNotNull(temporaryAudio)
                val cameraError = if (event.hasError()) {
                    IllegalStateException(
                        "CameraX finalize error ${event.error}: ${event.cause?.message.orEmpty()}",
                    )
                } else {
                    null
                }
                finalizeRecording(video, audio, workingDirectory, cameraError)
            }
        }
    }

    private fun stopRecording(reason: String) {
        if (stopping) return
        stopping = true
        Log.i(TAG, "Stop requested: $reason")
        findViewById<Button>(R.id.stopButton)?.isEnabled = false
        findViewById<TextView>(R.id.elapsedText)?.text = "FINALIZING…"
        audioSession?.requestStop()
        activeRecording?.stop()
    }

    private fun finalizeRecording(
        video: File,
        audio: File,
        workingDirectory: File,
        cameraError: Throwable?,
    ) {
        screen = Screen.FINALIZING
        showFinalizing()
        backgroundExecutor.execute {
            val audioResult = audioSession?.awaitResult() ?: AudioCaptureResult(
                file = audio,
                sampleCount = 0,
                error = audioPreparationFailure ?: IllegalStateException("Microphone did not start"),
            )
            try {
                if (cameraError != null && (!video.exists() || video.length() == 0L)) {
                    throw cameraError
                }
                val published = RecordingFinalizer(applicationContext).finalizeAndPublish(
                    videoFile = video,
                    audioResult = audioResult,
                    workingDirectory = workingDirectory,
                )
                runOnUiThread { showPublishedResult(published, cameraError) }
            } catch (error: Throwable) {
                Log.e(TAG, "Recording could not be finalized", error)
                runOnUiThread {
                    showFatalResult(
                        "Recording could not be saved",
                        error.message ?: "Unknown media finalization error",
                    )
                }
            }
        }
    }

    private fun showFinalizing() {
        showSystemBars()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_result)
        findViewById<TextView>(R.id.resultTitle).text = "Finalizing recording"
        findViewById<TextView>(R.id.resultMessage).text =
            "Encoding microphone audio, muxing the MP4, and verifying both tracks…"
    }

    private fun showPublishedResult(published: PublishedRecording, cameraWarning: Throwable?) {
        screen = Screen.RESULT
        publishedRecording = published
        findViewById<ProgressBar>(R.id.finalizingProgress).visibility = View.GONE
        findViewById<View>(R.id.resultActions).visibility = View.VISIBLE
        val warning = published.warning ?: cameraWarning?.let {
            "The camera reported a finalization warning, but a recoverable file was published: " +
                it.message
        }
        findViewById<TextView>(R.id.resultTitle).text = if (warning == null) {
            "Recording saved"
        } else {
            "Recording preserved with a warning"
        }
        findViewById<TextView>(R.id.resultMessage).text = buildString {
            append(published.displayName)
            append("\nMovies/Teleprompter")
            if (warning != null) {
                append("\n\n")
                append(warning)
            } else {
                append("\n\nVerified MP4 with camera video and AAC microphone audio.")
            }
        }
        findViewById<Button>(R.id.playButton).setOnClickListener {
            openRecording(published.uri)
        }
        findViewById<Button>(R.id.filesButton).setOnClickListener {
            showRecordingInFiles()
        }
        findViewById<Button>(R.id.shareButton).setOnClickListener {
            shareRecording(published.uri)
        }
        findViewById<Button>(R.id.againButton).setOnClickListener { showSetup() }
    }

    private fun showFatalResult(title: String, message: String) {
        screen = Screen.RESULT
        showSystemBars()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_result)
        findViewById<ProgressBar>(R.id.finalizingProgress).visibility = View.GONE
        findViewById<TextView>(R.id.resultTitle).text = title
        findViewById<TextView>(R.id.resultMessage).text = message
        findViewById<View>(R.id.resultActions).visibility = View.VISIBLE
        findViewById<Button>(R.id.playButton).visibility = View.GONE
        findViewById<Button>(R.id.filesButton).visibility = View.GONE
        findViewById<Button>(R.id.shareButton).visibility = View.GONE
        findViewById<Button>(R.id.againButton).setOnClickListener { showSetup() }
    }

    private fun onSpeechHypothesis(hypothesis: String, isFinal: Boolean) {
        val update = aligner?.align(hypothesis, isFinal) ?: return
        val wordCount = hypothesis.trim().count { it.isWhitespace() } + 1
        Log.d(
            TAG,
            "ASR update final=$isFinal words=$wordCount matches=${update.matchedWords} " +
                "confidence=${(update.confidence * 100).toInt()} position=${update.position} " +
                "changed=${update.changed}",
        )
        runOnUiThread {
            if (screen != Screen.RECORDING) return@runOnUiThread
            if (update.changed) {
                presenter?.showPosition(update.position)
            }
            findViewById<TextView>(R.id.trackingStatus)?.text = when {
                update.changed -> String.format(
                    Locale.US,
                    "TRACKING · %d%%",
                    (update.confidence * 100).toInt(),
                )

                update.matchedWords > 0 -> "LISTENING · MATCHING"
                else -> "LISTENING"
            }
        }
    }

    private fun manuallyAdjust(deltaWords: Int) {
        val update = aligner?.adjustManually(deltaWords) ?: return
        presenter?.showPosition(update.position)
        findViewById<TextView>(R.id.trackingStatus)?.text =
            if (deltaWords < 0) "MANUAL · BACK" else "MANUAL · FORWARD"
    }

    private fun initializeAsr() {
        if (embeddedAsr != null || asrInitializing) return
        asrInitializing = true
        backgroundExecutor.execute {
            try {
                embeddedAsr = EmbeddedAsr(applicationContext)
            } catch (error: Throwable) {
                asrFailure = error
                Log.e(TAG, "Offline ASR initialization failed; manual mode remains available", error)
            } finally {
                asrInitializing = false
                runOnUiThread { if (screen == Screen.SETUP) updateModelStatus() }
            }
        }
    }

    private fun discoverCameraCapabilities() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener(
            {
                try {
                    val provider = future.get()
                    cameraProvider = provider
                    val frontInfo = CameraSelector.DEFAULT_FRONT_CAMERA
                        .filter(provider.availableCameraInfos)
                        .firstOrNull()
                    ultraHdSupported = frontInfo?.let {
                        Recorder.getVideoCapabilities(it)
                            .getSupportedQualities(DynamicRange.SDR)
                            .contains(Quality.UHD)
                    } == true
                    if (screen == Screen.SETUP) {
                        configureQualitySpinner(findViewById(R.id.qualitySpinner))
                    }
                } catch (error: Throwable) {
                    Log.w(TAG, "Could not query front camera quality; using 1080p fallback", error)
                    ultraHdSupported = false
                }
            },
            ContextCompat.getMainExecutor(this),
        )
    }

    private fun configureQualitySpinner(spinner: Spinner) {
        val options = buildList {
            add("1080p / 30 fps")
            if (ultraHdSupported) add("4K / 30 fps")
        }
        spinner.adapter = ArrayAdapter(
            this,
            R.layout.spinner_item,
            options,
        ).apply {
            setDropDownViewResource(R.layout.spinner_item)
        }
        val preferUhd = preferences.getBoolean(KEY_UHD, false)
        spinner.setSelection(if (preferUhd && ultraHdSupported) 1 else 0)
    }

    private fun updateModelStatus() {
        val status = findViewById<TextView>(R.id.modelStatus) ?: return
        val start = findViewById<Button>(R.id.startButton) ?: return
        when {
            embeddedAsr != null -> {
                status.text = "Offline English model ready · no network used"
                status.setTextColor(ContextCompat.getColor(this, R.color.accent))
                start.isEnabled = true
            }

            asrFailure != null -> {
                status.text = "Speech model failed to load; recording and manual controls remain available"
                status.setTextColor(ContextCompat.getColor(this, R.color.record))
                start.isEnabled = true
            }

            else -> {
                status.text = "Loading offline speech model…"
                status.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                start.isEnabled = false
            }
        }
    }

    private fun updateSeekLabels() {
        val fontSeek = findViewById<SeekBar>(R.id.fontSizeSeek)
        val zoneSeek = findViewById<SeekBar>(R.id.readingZoneSeek)
        val sensitivitySeek = findViewById<SeekBar>(R.id.sensitivitySeek)
        findViewById<TextView>(R.id.fontSizeLabel).text =
            "Font size · ${MIN_FONT_SIZE + fontSeek.progress} sp"
        findViewById<TextView>(R.id.readingZoneLabel).text =
            "Reading position · ${(readingLineFraction(zoneSeek.progress) * 100).toInt()}% from top"
        findViewById<TextView>(R.id.sensitivityLabel).text =
            "Speech tracking · ${sensitivitySeek.progress}%"
    }

    private fun readingLineFraction(percent: Int): Float =
        0.08f + percent.coerceIn(0, 50) / 200f

    private fun positionReadingZone(
        scroll: ScrollView,
        text: TextView,
        readingLineFraction: Float,
    ) {
        val root = findViewById<FrameLayout>(R.id.recordingRoot)
        root.post {
            val params = scroll.layoutParams as FrameLayout.LayoutParams
            params.width = FrameLayout.LayoutParams.MATCH_PARENT
            params.height = FrameLayout.LayoutParams.MATCH_PARENT
            params.topMargin = 0
            params.marginStart = 0
            params.marginEnd = 0
            params.gravity = Gravity.FILL
            scroll.layoutParams = params
            val readingLine = (root.height * readingLineFraction).toInt()
            text.setPadding(
                dp(24),
                readingLine,
                dp(24),
                maxOf(dp(24), root.height - readingLine),
            )
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val cutout = insets.getDisplayCutout()
            val safeLeft = maxOf(dp(24), cutout?.safeInsetLeft ?: 0)
            val safeRight = maxOf(dp(24), cutout?.safeInsetRight ?: 0)
            text.setPadding(safeLeft, text.paddingTop, safeRight, text.paddingBottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun persist(settings: RecordingSettings) {
        preferences.edit {
            putString(KEY_SCRIPT, settings.script)
            putBoolean(KEY_MIRROR, settings.mirrorRecording)
            putBoolean(KEY_UHD, settings.requestedQuality == Quality.UHD)
            putInt(KEY_FONT_SIZE, settings.fontSizeSp)
            putInt(KEY_READING_ZONE, settings.readingZonePercent)
            putInt(KEY_SENSITIVITY, settings.sensitivity)
        }
    }

    private fun openRecording(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, "No video player is available", Toast.LENGTH_LONG).show()
        }
    }

    private fun showRecordingInFiles() {
        val folderUri = DocumentsContract.buildDocumentUri(
            EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY,
            TELEPROMPTER_DOCUMENT_ID,
        )
        val folderIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(folderIntent)
        } catch (_: Throwable) {
            val pickerIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "video/mp4"
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, folderUri)
            }
            try {
                startActivity(pickerIntent)
            } catch (_: Throwable) {
                Toast.makeText(this, "No file manager is available", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun shareRecording(uri: Uri) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share recording"))
    }

    private fun hasRequiredPermissions(): Boolean = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun showPermissionExplanation() {
        AlertDialog.Builder(this)
            .setTitle("Camera and microphone access")
            .setMessage(R.string.camera_permission_reason)
            .setPositiveButton("Open app settings") { _, _ ->
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun showSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private data class RecordingSettings(
        val script: String,
        val requestedQuality: Quality,
        val mirrorRecording: Boolean,
        val fontSizeSp: Int,
        val readingZonePercent: Int,
        val sensitivity: Int,
    )

    private enum class Screen {
        SETUP,
        RECORDING,
        FINALIZING,
        RESULT,
    }

    private class SimpleSeekListener(
        private val changed: () -> Unit,
    ) : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = changed()
        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    }

    private companion object {
        const val TAG = "Lensline"
        const val PREFERENCES = "lensline_preferences"
        const val KEY_SCRIPT = "last_script"
        const val KEY_MIRROR = "mirror_recording"
        const val KEY_UHD = "prefer_uhd"
        const val KEY_FONT_SIZE = "font_size"
        const val KEY_READING_ZONE = "reading_zone"
        const val KEY_SENSITIVITY = "tracking_sensitivity"
        const val MIN_FONT_SIZE = 14
        const val MAX_FONT_SIZE = 30
        const val DEFAULT_FONT_SIZE = 22
        const val LEGACY_DEFAULT_FONT_SIZE = 38
        const val DEFAULT_READING_ZONE = 34
        const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY =
            "com.android.externalstorage.documents"
        const val TELEPROMPTER_DOCUMENT_ID = "primary:Movies/Teleprompter"
        const val DEFAULT_SENSITIVITY = 55
        const val MANUAL_STEP_WORDS = 6
        val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        )
    }
}
