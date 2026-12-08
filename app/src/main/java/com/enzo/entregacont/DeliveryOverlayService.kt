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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.regex.Pattern

class DeliveryOverlayService : Service() {
  companion object {
    const val EXTRA_RESULT_CODE = "result_code"
    const val EXTRA_RESULT_DATA = "result_data"
    private const val CHANNEL_ID = "entregacont-monitor"
    private const val NOTIFICATION_ID = 7321
    private const val REWARD_COOLDOWN_MS = 4500L
  }

  private val mainHandler = Handler(Looper.getMainLooper())
  private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
  private var projection: MediaProjection? = null
  private var virtualDisplay: VirtualDisplay? = null
  private var imageReader: ImageReader? = null
  private var overlay: LinearLayout? = null
  private var countText: TextView? = null
  private var moneyText: TextView? = null
  private var processing = false
  private var carryingBag = false
  private var pickupVisible = false
  private var bagCount = 0
  private var moneyTotal = 0
  private var lastRewardValue = -1
  private var lastRewardAt = 0L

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
    val metrics = resources.displayMetrics
    val width = metrics.widthPixels
    val height = metrics.heightPixels
    val density = metrics.densityDpi
    imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    imageReader?.setOnImageAvailableListener({ reader -> analyzeLatestFrame(reader) }, mainHandler)
    val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    projection = manager.getMediaProjection(resultCode, data)
    virtualDisplay = projection?.createVirtualDisplay(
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

  private fun analyzeLatestFrame(reader: ImageReader) {
    if (processing) return
    val image = reader.acquireLatestImage() ?: return
    processing = true
    try {
      val plane = image.planes.firstOrNull()
      if (plane == null) {
        image.close()
        processing = false
        return
      }
      val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
      bitmap.copyPixelsFromBuffer(plane.buffer)
      image.close()
      recognizer.process(InputImage.fromBitmap(bitmap, 0))
        .addOnSuccessListener { result -> processText(result.text) }
        .addOnCompleteListener {
          bitmap.recycle()
          processing = false
        }
    } catch (_: Throwable) {
      image.close()
      processing = false
    }
  }

  private fun processText(rawText: String) {
    val text = rawText.lowercase(Locale.ROOT).replace("á", "a").replace("ã", "a").replace("ç", "c")
    val storageVisible = text.contains("ponto de armazenamento") || text.contains("ponto de armazen")
    val pickupNow = text.contains("ponto de coleta") || text.contains("ponto de colet")
    if (storageVisible && !carryingBag && (pickupVisible || !pickupNow)) {
      bagCount += 1
      carryingBag = true
    }
    if (!storageVisible && pickupNow) carryingBag = false
    pickupVisible = pickupNow

    val reward = parseReward(text)
    val now = System.currentTimeMillis()
    if (reward != null && reward != lastRewardValue || reward != null && now - lastRewardAt >= REWARD_COOLDOWN_MS) {
      moneyTotal += reward
      lastRewardValue = reward
      lastRewardAt = now
    }
    updateOverlay()
  }

  private fun parseReward(text: String): Int? {
    val match = Pattern.compile("(?:r\\$\\s*\\+?|\\+\\s*r\\$\\s*)([0-9][0-9. ]*(?:,[0-9]{1,2})?)").matcher(text)
    if (!match.find()) return null
    val value = match.group(1).replace(".", "").replace(" ", "").replace(",", ".").toDoubleOrNull() ?: return null
    return value.toInt().takeIf { it > 0 }
  }

  private fun showOverlay() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return
    val manager = getSystemService(WINDOW_SERVICE) as WindowManager
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(14, 10, 14, 10)
      setBackgroundColor(0xEE0B0F0C.toInt())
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
      textSize = 11f
      setTextColor(0xFFA3E635.toInt())
    }
    root.addView(header)
    root.addView(countText)
    root.addView(moneyText)
    overlay = root
    val params = WindowManager.LayoutParams(
      235,
      105,
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      x = 20
      y = 150
    }
    try { manager.addView(root, params) } catch (_: Throwable) { overlay = null }
  }

  private fun updateOverlay() {
    mainHandler.post {
      countText?.text = "SACOS  $bagCount"
      moneyText?.text = "R$ $moneyTotal"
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
    try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(overlay) } catch (_: Throwable) {}
    virtualDisplay?.release()
    projection?.stop()
    imageReader?.close()
    recognizer.close()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null
}
