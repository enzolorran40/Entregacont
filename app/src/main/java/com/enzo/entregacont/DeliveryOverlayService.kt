package com.enzo.entregacont

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class DeliveryOverlayService : Service() {
  companion object {
    const val EXTRA_RESULT_CODE = "result_code"
    const val EXTRA_RESULT_DATA = "result_data"
    private const val CHANNEL_ID = "entregacont-monitor"
    private const val NOTIFICATION_ID = 7321
    private const val MIN_FRAME_INTERVAL_MS = 400L
    private const val FULL_FRAME_EVERY = 5
    private const val CROP_SCALE = 3
  }

  private val mainHandler = Handler(Looper.getMainLooper())
  private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
  private val tracker = DeliveryTracker()

  private var projection: MediaProjection? = null
  private var virtualDisplay: VirtualDisplay? = null
  private var imageReader: ImageReader? = null
  private var overlay: LinearLayout? = null
  private var countText: TextView? = null
  private var moneyText: TextView? = null
  private var lastText: TextView? = null
  private var processing = false
  private var lastFrameAt = 0L
  private var frameCounter = 0
  private var pixelBuf: IntArray? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    } else {
      startForeground(NOTIFICATION_ID, notification())
    }
    showOverlay()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
    val data = if (Build.VERSION.SDK_INT >= 33) {
      intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
    } else {
      @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_RESULT_DATA)
    }
    if (resultCode >= 0 && data != null && projection == null) {
      startCapture(resultCode, data)
    }
    return START_STICKY
  }

  private fun startCapture(resultCode: Int, data: Intent) {
    val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    val metrics = DisplayMetrics()
    @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(metrics)
    val width = metrics.widthPixels
    val height = metrics.heightPixels
    val density = metrics.densityDpi

    imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    imageReader?.setOnImageAvailableListener({ reader -> onFrame(reader) }, mainHandler)

    val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    val p = manager.getMediaProjection(resultCode, data)
    projection = p
    p.registerCallback(object : MediaProjection.Callback() {
      override fun onStop() {
        mainHandler.post { stopSelf() }
      }
    }, mainHandler)

    virtualDisplay = p.createVirtualDisplay(
      "EntregaContScreenCapture",
      width,
      height,
      density,
      DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
      imageReader?.surface,
      null,
      mainHandler,
    )
  }

  private fun onFrame(reader: ImageReader) {
    val image: Image? = try { reader.acquireLatestImage() } catch (_: Throwable) { null }
    if (image == null) return
    val now = SystemClock.elapsedRealtime()
    if (processing || now - lastFrameAt < MIN_FRAME_INTERVAL_MS) {
      image.close()
      return
    }

    val bitmap: Bitmap = try {
      val plane = image.planes[0]
      val pixelStride = plane.pixelStride
      val rowPadding = plane.rowStride - pixelStride * image.width
      val full = Bitmap.createBitmap(image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888)
      full.copyPixelsFromBuffer(plane.buffer)
      if (rowPadding == 0) full else {
        val cropped = Bitmap.createBitmap(full, 0, 0, image.width, image.height)
        full.recycle()
        cropped
      }
    } catch (_: Throwable) {
      image.close()
      return
    }
    image.close()

    processing = true
    lastFrameAt = now
    frameCounter += 1

    try {
      analyze(bitmap, now)
    } catch (_: Throwable) {
      bitmap.recycle()
      processing = false
    }
  }
  private fun analyze(bitmap: Bitmap, now: Long) {
    val w = bitmap.width
    val h = bitmap.height
    var pixels = pixelBuf
    if (pixels == null || pixels.size != w * h) {
      pixels = IntArray(w * h)
      pixelBuf = pixels
    }
    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
    val detection = ColorDetector.detect(pixels, w, h)

    val toRecycle = ArrayList<Bitmap>()
    val jobs = ArrayList<Pair<Int, Bitmap>>()
    detection.pill?.let { jobs.add(Pair(0, scaledCrop(bitmap, it, toRecycle))) }
    for (b in detection.labels) jobs.add(Pair(1, scaledCrop(bitmap, b, toRecycle)))
    if (frameCounter % FULL_FRAME_EVERY == 0) {
      val s = if (w <= 1700) 2f else if (w <= 2100) 1.5f else 1f
      val full = if (s == 1f) bitmap else Bitmap.createScaledBitmap(bitmap, (w * s).toInt(), (h * s).toInt(), true)
      if (full !== bitmap) toRecycle.add(full)
      jobs.add(Pair(2, full))
    }

    val pillTexts = ArrayList<String>()
    val labelTexts = ArrayList<String>()
    val frameLines = ArrayList<String>()
    var pending = jobs.size

    fun finish() {
      val obs = FrameObservation(detection.pill != null, pillTexts, labelTexts, frameLines)
      if (tracker.onFrame(obs, now)) updateOverlay()
      for (b in toRecycle) b.recycle()
      bitmap.recycle()
      processing = false
    }

    if (jobs.isEmpty()) {
      finish()
      return
    }

    for ((kind, img) in jobs) {
      recognizer.process(InputImage.fromBitmap(img, 0))
        .addOnSuccessListener { result ->
          collect(kind, result, pillTexts, labelTexts, frameLines)
        }
        .addOnCompleteListener {
          pending -= 1
          if (pending == 0) finish()
        }
    }
  }

  private fun collect(
    kind: Int,
    result: com.google.mlkit.vision.text.Text,
    pillTexts: MutableList<String>,
    labelTexts: MutableList<String>,
    frameLines: MutableList<String>,
  ) {
    if (kind == 1) {
      labelTexts.add(result.text.replace('\n', ' '))
      return
    }
    val target = if (kind == 0) pillTexts else frameLines
    for (block in result.textBlocks) {
      for (line in block.lines) target.add(line.text)
    }
  }

  private fun scaledCrop(src: Bitmap, b: Box, keep: MutableList<Bitmap>): Bitmap {
    val x = b.x0.coerceIn(0, src.width - 1)
    val y = b.y0.coerceIn(0, src.height - 1)
    val cw = (b.x1 - x).coerceIn(1, src.width - x)
    val ch = (b.y1 - y).coerceIn(1, src.height - y)
    val crop = Bitmap.createBitmap(src, x, y, cw, ch)
    val scaled = Bitmap.createScaledBitmap(crop, cw * CROP_SCALE, ch * CROP_SCALE, true)
    if (scaled !== crop) crop.recycle()
    keep.add(scaled)
    return scaled
  }

  private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

  private fun showOverlay() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return
    val manager = getSystemService(WINDOW_SERVICE) as WindowManager
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(8), dp(5), dp(8), dp(5))
      setBackgroundColor(0xEE0B0F0C.toInt())
      minimumWidth = dp(118)
    }
    val header = TextView(this).apply {
      text = "● MONITORANDO"
      textSize = 9f
      setTextColor(0xFFA3E635.toInt())
    }
    countText = TextView(this).apply {
      text = "SACOS  0"
      textSize = 16f
      setTextColor(0xFFF0F7EF.toInt())
    }
    moneyText = TextView(this).apply {
      text = "R$ 0"
      textSize = 15f
      typeface = Typeface.DEFAULT_BOLD
      setTextColor(0xFFA3E635.toInt())
    }
    lastText = TextView(this).apply {
      text = ""
      textSize = 9f
      setTextColor(0xFF9CA89A.toInt())
    }
    root.addView(header)
    root.addView(countText)
    root.addView(moneyText)
    root.addView(lastText)
    overlay = root
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.WRAP_CONTENT,
      WindowManager.LayoutParams.WRAP_CONTENT,
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      x = dp(8)
      y = dp(60)
    }
    try { manager.addView(root, params) } catch (_: Throwable) { overlay = null }
  }

  private fun updateOverlay() {
    mainHandler.post {
      countText?.text = "SACOS  ${tracker.bagCount}"
      moneyText?.text = tracker.moneyText()
      lastText?.text = tracker.lastRewardText()
    }
  }

  private fun notification(): Notification {
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.ic_menu_view)
      .setContentTitle("Entrega.CONT ativo")
      .setContentText("Lendo coleta, armazenamento e recompensa")
      .setOngoing(true)
      .build()
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(CHANNEL_ID, "Monitoramento de entregas", NotificationManager.IMPORTANCE_LOW)
      getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
  }

  override fun onDestroy() {
    try { overlay?.let { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } } catch (_: Throwable) {}
    virtualDisplay?.release()
    projection?.stop()
    imageReader?.close()
    recognizer.close()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null
}

