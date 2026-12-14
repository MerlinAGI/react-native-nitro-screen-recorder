package com.margelo.nitro.nitroscreenrecorder

import android.app.*
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.margelo.nitro.nitroscreenrecorder.utils.RecorderUtils
import com.margelo.nitro.nitroscreenrecorder.utils.RecordingProfile
import java.io.File
import java.util.concurrent.atomic.AtomicReference

class ScreenRecordingService : Service() {

  private var mediaProjection: MediaProjection? = null
  private var mediaRecorder: MediaRecorder? = null
  private var virtualDisplay: VirtualDisplay? = null
  private var observationRouter: RecordingSurfaceRouter? = null
  private var observationRouterGeneration: Any? = null
  private var isRecording = false
  private var currentRecordingFile: File? = null
  private var enableMic = false
  
  // Separate audio file extraction (done post-recording)
  private var separateAudioFile = false
  private var currentAudioFile: File? = null

  // Chunking state
  // NOTE: On Android 14+ (API 34+), MediaProjection only allows ONE VirtualDisplay per token.
  // We use timestamp-based chunking: markChunkStart records timestamp, finalizeChunk stops & returns file.
  private var isCapturing = false
  private var chunkStartedAt: Double = 0.0
  private var recordingStartedAt: Double = 0.0
  
  // Capture mode (Android 14+)
  // Defaults to ENTIRESCREEN on Android 14+, updated to SINGLEAPP when visibility callback fires with false
  private var captureMode: CaptureMode = CaptureMode.UNKNOWN
  private var isSingleAppMode = false

  private var screenWidth = 0
  private var screenHeight = 0
  private var screenDensity = 0
  private var recordingProfile = RecordingProfile(0, 0, 8 * 1024 * 1024, 30)
  private var startId: Int = -1
  private val mainHandler = Handler(Looper.getMainLooper())

  private val binder = LocalBinder()

  private val mediaProjectionCallback = object : MediaProjection.Callback() {
    override fun onStop() {
      Log.d(TAG, "📱 MediaProjection stopped")
      stopRecording()
    }
    
    // Android 14+ (API 34): Called when captured content visibility changes
    // On Android 14/15, this callback fires for BOTH modes:
    // - isVisible=true fires initially for both modes
    // - isVisible=false ONLY fires in single-app mode when user navigates away
    // So we can only reliably detect single-app mode when isVisible=false
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
      super.onCapturedContentVisibilityChanged(isVisible)
      Log.d(TAG, "📱 Captured content visibility changed: isVisible=$isVisible")
      
      if (!isVisible) {
        // isVisible=false ONLY happens in single-app mode when user navigates away
        Log.d(TAG, "📱 isVisible=false → Confirmed SINGLE APP mode")
        isSingleAppMode = true
        captureMode = CaptureMode.SINGLEAPP
      } else {
        // isVisible=true fires for both modes initially, not conclusive
        Log.d(TAG, "📱 isVisible=true → Could be either mode, keeping current: $captureMode")
      }
    }
    
    // Android 14+ (API 34): Called when captured content is resized
    // NOTE: This callback fires for both entire screen and single-app mode with varying dimensions
    // due to status bar, navigation bar, etc. It's NOT a reliable indicator of capture mode.
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onCapturedContentResize(width: Int, height: Int) {
      super.onCapturedContentResize(width, height)
      Log.d(TAG, "📱 Captured content resized: ${width}x${height} (screen: ${screenWidth}x${screenHeight})")
      // Don't use this to determine capture mode - onCapturedContentVisibilityChanged is the reliable indicator
    }
  }

  companion object {
    private const val TAG = "ScreenRecordingService"
    private const val NOTIFICATION_ID = 1001
    private const val CHANNEL_ID = "screen_recording_channel"
    const val ACTION_START_RECORDING = "START_RECORDING"
    const val ACTION_STOP_RECORDING = "STOP_RECORDING"
    const val ACTION_MARK_CHUNK_START = "MARK_CHUNK_START"
    const val ACTION_FINALIZE_CHUNK = "FINALIZE_CHUNK"
    const val EXTRA_RESULT_CODE = "RESULT_CODE"
    const val EXTRA_RESULT_DATA = "RESULT_DATA"
    const val EXTRA_ENABLE_MIC = "ENABLE_MIC"
    const val EXTRA_SEPARATE_AUDIO = "SEPARATE_AUDIO"

    val observationChunkId = AtomicReference<String?>(null)

    var observationRouterFactory: ((() -> Unit) -> RecordingSurfaceRouter)? = null

    @Volatile
    var isSessionActive = false
      private set
  }

  inner class LocalBinder : Binder() {
    fun getService(): ScreenRecordingService = this@ScreenRecordingService
  }

  override fun onCreate() {
    super.onCreate()
    Log.d(TAG, "🚀 ScreenRecordingService onCreate called")
    RecorderUtils.createNotificationChannel(
      this,
      CHANNEL_ID,
      "Screen Recording",
      "Screen recording notification"
    )
    val metrics = RecorderUtils.initializeScreenMetrics(this)
    screenWidth = metrics.width
    screenHeight = metrics.height
    screenDensity = metrics.density
    recordingProfile = RecorderUtils.buildRecordingProfile(screenWidth, screenHeight)
    Log.d(TAG, "✅ ScreenRecordingService created successfully")
  }

  override fun onBind(intent: Intent?): IBinder {
    Log.d(TAG, "🔗 onBind called")
    return binder
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    Log.d(TAG, "🚀 onStartCommand called with action: ${intent?.action}")

    this.startId = startId

    when (intent?.action) {
      ACTION_START_RECORDING -> {
        val resultCode =
          intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        val enableMicrophone = intent.getBooleanExtra(EXTRA_ENABLE_MIC, false)
        val separateAudio = intent.getBooleanExtra(EXTRA_SEPARATE_AUDIO, false)

        Log.d(
          TAG,
          "🎬 Start recording: resultCode=$resultCode, enableMic=$enableMicrophone, separateAudio=$separateAudio"
        )

        // CRITICAL: Call startForeground IMMEDIATELY to satisfy Android's timing requirements
        // This must happen within 5 seconds of startForegroundService()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
          val serviceType = if (enableMicrophone) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
          } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
          }
          startForeground(NOTIFICATION_ID, createForegroundNotification(false), serviceType)
        } else {
          startForeground(NOTIFICATION_ID, createForegroundNotification(false))
        }
        Log.d(TAG, "✅ startForeground called immediately in onStartCommand")

        if (resultData != null) {
          startRecording(resultCode, resultData, enableMicrophone, separateAudio)
        } else {
          Log.e(TAG, "❌ ResultData is null, cannot start recording")
        }
      }
      ACTION_STOP_RECORDING -> {
        Log.d(TAG, "🛑 Stop recording action received")
        stopRecording()
      }
      ACTION_MARK_CHUNK_START -> {
        Log.d(TAG, "📍 Mark chunk start action received")
        markChunkStart()
      }
      ACTION_FINALIZE_CHUNK -> {
        Log.d(TAG, "📦 Finalize chunk action received")
        // Note: finalizeChunk returns file synchronously, but we handle it via callback
      }
    }

    return START_NOT_STICKY
  }

  private fun createForegroundNotification(isRecording: Boolean): Notification {
    Log.d(TAG, "🔔 Creating foreground notification: isRecording=$isRecording")

    val stopIntent = Intent(this, ScreenRecordingService::class.java).apply {
      action = ACTION_STOP_RECORDING
    }
    val stopPendingIntent = PendingIntent.getService(
      this,
      0,
      stopIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle(if (isRecording) "Recording screen..." else "Screen recording")
      .setContentText(
        if (isRecording) "Tap to stop recording" else "Preparing to record"
      )
      .setSmallIcon(android.R.drawable.ic_media_play)
      .setOngoing(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .apply {
        if (isRecording) {
          addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
        }
      }
      .build()
  }

  fun startRecording(
    resultCode: Int,
    resultData: Intent,
    enableMicrophone: Boolean,
    separateAudio: Boolean = false
  ) {
    Log.d(
      TAG,
      "🎬 startRecording called: resultCode=$resultCode, enableMic=$enableMicrophone, separateAudio=$separateAudio"
    )

    if (isRecording) {
      Log.w(TAG, "⚠️ Already recording")
      return
    }
    
    // If there's an existing MediaProjection (e.g., from before hot reload), clean it up first
    if (mediaProjection != null) {
      Log.w(TAG, "🧹 Cleaning up stale MediaProjection before starting new recording")
      cleanup()
    }

    try {
      this.enableMic = enableMicrophone
      this.separateAudioFile = separateAudio
      
      // Reset chunking state
      isCapturing = false
      chunkStartedAt = 0.0
      
      // On Android 14+, we default to ENTIRESCREEN.
      // If user selected single-app mode and navigates away, onCapturedContentVisibilityChanged(false)
      // will fire and we'll update to SINGLEAPP.
      // On older Android versions, capture mode is always UNKNOWN (no user choice).
      captureMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        CaptureMode.ENTIRESCREEN
      } else {
        CaptureMode.UNKNOWN
      }
      isSingleAppMode = false

      // Note: startForeground is now called in onStartCommand before this method
      // to satisfy Android's timing requirements

      val mediaProjectionManager =
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
      mediaProjection =
        mediaProjectionManager.getMediaProjection(resultCode, resultData)
      isSessionActive = true

      // Register the callback BEFORE creating VirtualDisplay
      mediaProjection?.registerCallback(mediaProjectionCallback, mainHandler)

      // write into the app-specific external cache (no runtime READ_EXTERNAL_STORAGE needed)
      val base = applicationContext.externalCacheDir
        ?: applicationContext.filesDir
      val recordingsDir = File(base, "recordings")
      currentRecordingFile =
        RecorderUtils.createOutputFile(recordingsDir, "global_recording")

      // Record video with audio embedded normally
      // If separateAudioFile is requested, we'll extract it after recording stops
      mediaRecorder = RecorderUtils.setupMediaRecorder(
        this,
        enableMicrophone,
        currentRecordingFile!!,
        recordingProfile.width,
        recordingProfile.height,
        recordingProfile.videoBitrate,
        recordingProfile.frameRate
      )
      mediaRecorder?.prepare()

      virtualDisplay = mediaProjection?.createVirtualDisplay(
        "GlobalScreenRecording",
        recordingProfile.width,
        recordingProfile.height,
        screenDensity,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        mediaRecorder?.surface?.let { recordingSurface(it) },
        null,
        null
      )

      mediaRecorder?.start()
      isRecording = true
      recordingStartedAt = System.currentTimeMillis() / 1000.0

      val notificationManager = getSystemService(NotificationManager::class.java)
      notificationManager.notify(NOTIFICATION_ID, createForegroundNotification(true))

      val event = ScreenRecordingEvent(
        type = RecordingEventType.GLOBAL,
        reason = RecordingEventReason.BEGAN
      )
      NitroScreenRecorder.notifyGlobalRecordingEvent(event)

      Log.d(TAG, "🎉 Global screen recording started successfully")
      Log.d(TAG, "📺 Capture mode: $captureMode (will update to SINGLEAPP if user navigates away)")

    } catch (e: Exception) {
      Log.e(TAG, "❌ Error starting global recording: ${e.message}")
      e.printStackTrace()
      val error = RecordingError(
        name = "RecordingStartError",
        message = e.message ?: "Failed to start recording"
      )
      NitroScreenRecorder.notifyGlobalRecordingError(error)
      cleanup()
      stopSelf(this.startId)
    }
  }

  private fun recordingSurface(surface: android.view.Surface, shouldObserve: Boolean = false): android.view.Surface {
    if (!shouldObserve) {
      val previousRouter = observationRouter
      observationRouter = null
      observationRouterGeneration = null
      runCatching { previousRouter?.close() }
      return surface
    }
    return try {
      if (observationRouter == null) {
        val generation = Any()
        observationRouterGeneration = generation
        observationRouter = observationRouterFactory?.invoke {
          mainHandler.post { restoreDirectRecording(generation) }
        }
      }
      observationRouter?.attach(surface, recordingProfile.width, recordingProfile.height) ?: surface
    } catch (_: Exception) {
      Log.w(TAG, "Observation unavailable; keeping direct recording")
      runCatching { observationRouter?.close() }
      observationRouter = null
      observationRouterGeneration = null
      surface
    }
  }

  @Synchronized
  private fun restoreDirectRecording(generation: Any) {
    if (observationRouterGeneration !== generation) return
    val failedRouter = observationRouter ?: return
    observationRouter = null
    observationRouterGeneration = null
    runCatching { virtualDisplay?.setSurface(null) }
    runCatching { failedRouter?.close() }
    runCatching { virtualDisplay?.setSurface(if (isRecording) mediaRecorder?.surface else null) }
      .onFailure {
        Log.e(TAG, "Failed to restore direct recording after observation failure", it)
        stopRecording()
      }
  }

  @Synchronized
  fun stopRecording(): File? {
    Log.d(TAG, "🛑 stopRecording called")

    // Handle case where we're paused between chunks (no active recorder but session exists)
    if (!isRecording && mediaProjection != null) {
      Log.d(TAG, "📍 Stopping paused session (no active recorder)")
      val event = ScreenRecordingEvent(
        type = RecordingEventType.GLOBAL,
        reason = RecordingEventReason.ENDED
      )
      cleanup()
      stopForeground(true)
      stopSelf(this.startId)
      NitroScreenRecorder.notifyGlobalRecordingEvent(event)
      return null
    }

    if (!isRecording) {
      Log.w(TAG, "⚠️ Not recording and no session")
      return null
    }

    var recordingFile: File? = null
    var failure: RecordingError? = null

    try {
      mediaRecorder?.stop()
      recordingFile = currentRecordingFile
      Log.d(TAG, "🎉 Global screen recording stopped successfully")
    } catch (e: Exception) {
      runCatching { currentRecordingFile?.delete() }.onFailure { e.addSuppressed(it) }
      Log.e(TAG, "❌ Error stopping global recording: ${e.message}")
      e.printStackTrace()
      failure = RecordingError(
        name = "RecordingStopError",
        message = e.message ?: "Failed to stop recording"
      )
    } finally {
      isRecording = false
      currentRecordingFile = null

      val event = ScreenRecordingEvent(
        type = RecordingEventType.GLOBAL,
        reason = RecordingEventReason.ENDED
      )
      cleanup()
      stopForeground(true)
      stopSelf(this.startId)
      failure?.let { NitroScreenRecorder.notifyGlobalRecordingError(it) }
      if (recordingFile != null) {
        NitroScreenRecorder.notifyGlobalRecordingFinished(recordingFile, null, event, enableMic)
      } else {
        NitroScreenRecorder.notifyGlobalRecordingEvent(event)
      }

    }

    return recordingFile
  }

  /**
   * Marks the start of a new chunk using VirtualDisplay.setSurface() for seamless swap.
   * 
   * On Android 14+ (API 34+), you cannot create multiple VirtualDisplays from the same
   * MediaProjection token. However, you CAN swap the surface on an existing VirtualDisplay
   * using setSurface(). This allows seamless chunking:
   * 
   * Release disposable pre-roll before reserving the first chunk's encoder.
   * Preserve an active chunk until the replacement surface is attached.
   * 
   * Can be called:
   * - After startGlobalRecording() to begin first chunk (discards pre-chunk content)
   * - After finalizeChunk() to begin next chunk (VirtualDisplay still exists, no active recorder)
   */
  @JvmOverloads
  @Synchronized
  fun markChunkStart(chunkId: String? = null) {
    Log.d(TAG, "📍 markChunkStart called")
    val requestedChunkId = observationChunkId.get()
    val hasMatchingObservation = chunkId != null && chunkId == requestedChunkId
    val shouldObserve = hasMatchingObservation && observationChunkId.compareAndSet(requestedChunkId, null)
    val display = virtualDisplay ?: run {
      Log.w(TAG, "⚠️ markChunkStart: No VirtualDisplay - call startGlobalRecording first")
      throw IllegalStateException("CHUNK_START_FAILED:no-virtual-display")
    }
    discardPreRoll(display)
    val oldRecorder = mediaRecorder
    val oldFile = currentRecordingFile
    val oldSurface = display.surface
    val wasObserving = observationRouter != null
    var didStartRecorder = false
    var didAttemptSurfaceSwap = false
    var newRecorder: MediaRecorder? = null
    var newFile: File? = null
    var stage = "create-file"

    try {
      val base = applicationContext.externalCacheDir ?: applicationContext.filesDir
      val recordingsDir = File(base, "recordings")
      recordingsDir.mkdirs()
      // Each attempt owns its file, including starts within the same second.
      val outputFile = File.createTempFile("chunk_", ".mp4", recordingsDir)
      newFile = outputFile
      Log.d(TAG, "📁 Created output file: ${outputFile.absolutePath}")
      stage = "configure"
      val recorder = RecorderUtils.setupMediaRecorder(
        this,
        enableMic,
        outputFile,
        recordingProfile.width,
        recordingProfile.height,
        recordingProfile.videoBitrate,
        recordingProfile.frameRate
      )
      newRecorder = recorder
      stage = "prepare"
      recorder.prepare()
      stage = "start"
      // Attach only after start so the display receives a ready surface.
      recorder.start()
      didStartRecorder = true
      Log.d(TAG, "📍 New chunk recorder started")
      stage = "attach-surface"
      val newSurface = recorder.surface
      didAttemptSurfaceSwap = true
      try {
        display.setSurface(recordingSurface(newSurface, shouldObserve))
      } catch (routingFailure: Exception) {
        if (observationRouter == null) throw routingFailure
        Log.w(TAG, "Observation surface rejected; keeping direct recording", routingFailure)
        runCatching { display.setSurface(null) }
        val directSurface = recordingSurface(newSurface)
        try {
          display.setSurface(directSurface)
        } catch (directFailure: Exception) {
          directFailure.addSuppressed(routingFailure)
          throw directFailure
        }
      }
      Log.d(TAG, "📍 VirtualDisplay surface swapped to new recorder")

      mediaRecorder = recorder
      currentRecordingFile = outputFile
      isRecording = true
      isCapturing = true
      chunkStartedAt = System.currentTimeMillis() / 1000.0
    } catch (e: Exception) {
      if (didAttemptSurfaceSwap) {
        runCatching { display.setSurface(oldRecorder?.surface?.let { recordingSurface(it, wasObserving) } ?: oldSurface) }.onFailure {
          e.addSuppressed(it)
          // An unconfirmed surface cannot remain advertised as active capture.
          runCatching { oldRecorder?.stop() }.onFailure { e.addSuppressed(it) }
          endFailedChunkSession(e)
        }
      }
      if (didStartRecorder) {
        runCatching { newRecorder?.stop() }
          .onFailure { e.addSuppressed(it) }
      }
      runCatching { newRecorder?.release() }
        .onFailure { Log.w(TAG, "Failed to release rejected chunk recorder", it) }
      runCatching { newFile?.delete() }
        .onFailure { Log.w(TAG, "Failed to delete rejected chunk file", it) }
      Log.e(TAG, "❌ Error in markChunkStart at $stage: ${e.message}", e)
      // The caller owns recovery; a global error callback would stop its retry.
      throw IllegalStateException("CHUNK_START_FAILED:$stage: $e", e)
    }

    if (oldRecorder != null) {
      runCatching { oldRecorder.stop() }
        .onSuccess { Log.d(TAG, "📍 Old recorder stopped") }
        .onFailure { Log.w(TAG, "Failed to stop previous chunk recorder", it) }
      runCatching { oldRecorder.release() }
        .onFailure { Log.w(TAG, "Failed to release previous chunk recorder", it) }
      runCatching { oldFile?.delete() }
        .onSuccess { didDelete ->
          if (didDelete == true) Log.d(TAG, "📍 Pre-chunk content discarded")
        }
        .onFailure { Log.w(TAG, "Failed to delete previous chunk file", it) }
    } else {
      Log.d(TAG, "📍 No old recorder (starting fresh chunk after finalize)")
    }
    Log.d(TAG, "📍 Chunk started at $chunkStartedAt (seamless surface swap)")
  }

  private fun discardPreRoll(display: VirtualDisplay) {
    if (isCapturing) return
    val recorder = mediaRecorder ?: return
    val file = currentRecordingFile
    var stage = "detach-pre-roll"
    try {
      display.setSurface(null)
      // A pre-roll with no frames can reject stop but still release its encoder.
      runCatching { recorder.stop() }
        .onFailure { Log.w(TAG, "Failed to stop disposable pre-roll", it) }
      stage = "release-pre-roll"
      recorder.release()
    } catch (e: Exception) {
      Log.e(TAG, "Error in markChunkStart at $stage", e)
      endFailedChunkSession(e)
      throw IllegalStateException("CHUNK_START_FAILED:$stage: $e", e)
    } finally {
      mediaRecorder = null
      currentRecordingFile = null
      isRecording = false
      runCatching { file?.delete() }
        .onFailure { Log.w(TAG, "Failed to delete disposable pre-roll", it) }
    }
  }

  private fun endFailedChunkSession(cause: Exception) {
    cleanup()
    runCatching { stopForeground(true) }.onFailure { cause.addSuppressed(it) }
    runCatching { stopSelf(startId) }.onFailure { cause.addSuppressed(it) }
    runCatching {
      NitroScreenRecorder.notifyGlobalRecordingEvent(ScreenRecordingEvent(
        type = RecordingEventType.GLOBAL,
        reason = RecordingEventReason.ENDED
      ))
    }.onFailure { cause.addSuppressed(it) }
  }

  /**
   * Finalizes the current chunk by stopping the recorder and returning the file.
   * 
   * The MediaProjection and VirtualDisplay remain active, allowing you to call
   * markChunkStart() again to begin recording a new chunk without re-prompting
   * the user for permission.
   * 
   * Flow: startGlobalRecording -> markChunkStart -> finalizeChunk -> markChunkStart -> finalizeChunk -> ... -> stopGlobalRecording
   */
  @Synchronized
  fun finalizeChunk(): File? {
    Log.d(TAG, "📦 finalizeChunk called")

    if (!isCapturing) {
      Log.w(TAG, "⚠️ finalizeChunk: Not currently capturing a chunk (markChunkStart not called)")
      return null
    }

    if (mediaRecorder == null) {
      Log.w(TAG, "⚠️ finalizeChunk: No active recorder")
      return null
    }

    val recorder = mediaRecorder ?: return null
    val chunkFile = currentRecordingFile
    var stage = "detach-surface"
    var didDetachSurface = false
    var failure: Exception? = null

    try {
      val chunkEndedAt = System.currentTimeMillis() / 1000.0
      val chunkDuration = chunkEndedAt - chunkStartedAt
      Log.d(TAG, "📦 Chunk duration: ${chunkDuration}s (from $chunkStartedAt to $chunkEndedAt)")
      virtualDisplay?.setSurface(null)
      didDetachSurface = true
      runCatching { observationRouter?.detach() }
      stage = "stop"
      recorder.stop()
    } catch (e: Exception) {
      failure = e
    } finally {
      mediaRecorder = null
      currentRecordingFile = null
      isCapturing = false
      isRecording = false
      chunkStartedAt = 0.0

      var didReleaseRecorder = false
      try {
        recorder.release()
        didReleaseRecorder = true
      } catch (e: Exception) {
        val originalFailure = failure
        if (originalFailure == null) {
          stage = "release"
          failure = e
        } else {
          originalFailure.addSuppressed(e)
        }
      }

      if (!didDetachSurface || !didReleaseRecorder) {
        cleanup()
        runCatching { stopForeground(true) }.onFailure { Log.w(TAG, "Failed to stop foreground recording", it) }
        runCatching { stopSelf(this.startId) }.onFailure { Log.w(TAG, "Failed to stop recording service", it) }
        runCatching {
          NitroScreenRecorder.notifyGlobalRecordingEvent(ScreenRecordingEvent(
            type = RecordingEventType.GLOBAL,
            reason = RecordingEventReason.ENDED
          ))
        }.onFailure { failure?.addSuppressed(it) }
      }
    }

    failure?.let { cause ->
      runCatching { chunkFile?.delete() }.onFailure { cause.addSuppressed(it) }
      Log.e(TAG, "❌ Error in finalizeChunk at $stage: ${cause.message}", cause)
      // The caller owns chunk recovery; the global callback would stop its retry.
      throw IllegalStateException("CHUNK_FINALIZE_FAILED:$stage: $cause", cause)
    }

    Log.d(TAG, "📦 Chunk finalized: ${chunkFile?.absolutePath}")
    return chunkFile
  }

  // Status getters for NitroScreenRecorder
  fun isCapturingChunk(): Boolean = isCapturing
  fun getChunkStartedAt(): Double = chunkStartedAt
  fun getCaptureMode(): CaptureMode = captureMode
  fun isMicrophoneEnabled(): Boolean = enableMic
  fun isSeparateAudioEnabled(): Boolean = separateAudioFile
  fun getLastAudioFile(): File? = currentAudioFile
  
  /** Returns true if we have an active MediaProjection session (even if paused between chunks) */
  fun hasActiveSession(): Boolean = mediaProjection != null

  @Synchronized
  private fun cleanup() {
    observationChunkId.set(null)
    Log.d(TAG, "🧹 cleanup() called")

    isSessionActive = false
    isRecording = false
    isCapturing = false
    chunkStartedAt = 0.0
    recordingStartedAt = 0.0
    currentAudioFile = null
    separateAudioFile = false
    captureMode = CaptureMode.UNKNOWN
    isSingleAppMode = false

    try {
      virtualDisplay?.release()
    } catch (e: Exception) {
      Log.e(TAG, "❌ Error releasing VirtualDisplay: ${e.message}")
    }
    virtualDisplay = null
    runCatching { observationRouter?.close() }
    observationRouter = null
    observationRouterGeneration = null

    try {
      mediaRecorder?.release()
    } catch (e: Exception) {
      Log.e(TAG, "❌ Error releasing MediaRecorder: ${e.message}")
    }
    mediaRecorder = null

    try {
      mediaProjection?.unregisterCallback(mediaProjectionCallback)
      mediaProjection?.stop()
    } catch (e: Exception) {
      Log.e(TAG, "❌ Error stopping MediaProjection: ${e.message}")
    }
    mediaProjection = null

    Log.d(TAG, "✅ Cleanup completed")
  }

  fun isCurrentlyRecording(): Boolean = isRecording

  override fun onDestroy() {
    Log.d(TAG, "💀 onDestroy called")
    val hadActiveSession = mediaProjection != null
    cleanup()
    if (hadActiveSession) {
      Log.d(TAG, "💀 Service destroyed with active session, firing ENDED event")
      val event = ScreenRecordingEvent(
        type = RecordingEventType.GLOBAL,
        reason = RecordingEventReason.ENDED
      )
      NitroScreenRecorder.notifyGlobalRecordingEvent(event)
    }
    super.onDestroy()
  }
  
  override fun onTaskRemoved(rootIntent: Intent?) {
    Log.d(TAG, "🚨 onTaskRemoved called - app swiped away from recents")
    // Don't cleanup here - keep recording even if app is swiped away
    // Global recording needs to capture content outside the app
    super.onTaskRemoved(rootIntent)
  }
  
  override fun onTrimMemory(level: Int) {
    Log.d(TAG, "💾 onTrimMemory called with level: $level")
    super.onTrimMemory(level)
  }
}
