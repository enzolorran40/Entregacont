package com.enzo.entregacont

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

  private val screenCaptureLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
  ) { result ->
    if (result.resultCode == Activity.RESULT_OK && result.data != null) {
      val serviceIntent = Intent(this, DeliveryOverlayService::class.java).apply {
        putExtra(DeliveryOverlayService.EXTRA_RESULT_CODE, result.resultCode)
        putExtra(DeliveryOverlayService.EXTRA_RESULT_DATA, result.data)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        startForegroundService(serviceIntent)
      } else {
        startService(serviceIntent)
      }
      Toast.makeText(this, "Monitoramento iniciado!", Toast.LENGTH_SHORT).show()
    } else {
      Toast.makeText(this, "Permissão de captura negada.", Toast.LENGTH_SHORT).show()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val layout = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
      setPadding(48, 48, 48, 48)
      setBackgroundColor(0xFF0B0F0C.toInt())
    }

    val title = TextView(this).apply {
      text = "Entrega.CONT"
      textSize = 24f
      setTextColor(0xFFA3E635.toInt())
      gravity = Gravity.CENTER
    }

    val startButton = Button(this).apply {
      text = "INICIAR MONITORAMENTO"
      setOnClickListener { checkPermissionsAndStart() }
    }

    val stopButton = Button(this).apply {
      text = "PARAR MONITORAMENTO"
      setOnClickListener {
        stopService(Intent(this@MainActivity, DeliveryOverlayService::class.java))
        Toast.makeText(this@MainActivity, "Monitoramento encerrado.", Toast.LENGTH_SHORT).show()
      }
    }

    layout.addView(title)
    layout.addView(startButton)
    layout.addView(stopButton)
    setContentView(layout)
  }

  private fun checkPermissionsAndStart() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        return
      }
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
      val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
      startActivity(intent)
      Toast.makeText(this, "Ative 'Sobrepor a outros apps' e tente novamente.", Toast.LENGTH_LONG).show()
      return
    }

    val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
  }
}
