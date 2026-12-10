package org.roachplus

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

internal fun Context.mediaGranted(): Boolean {
    val permissions = if (Build.VERSION.SDK_INT >= 33) {
        listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    } else {
        listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    return permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
}

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var connect: Button
    private var checkingSettings = false
    private val refresh = Runnable { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        checkingSettings = savedInstanceState?.getBoolean("checkingSettings") ?: false
        status = TextView(this).apply {
            textSize = 27f
            gravity = Gravity.CENTER
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        connect = Button(this).apply {
            text = "Lay Egg"
            isAllCaps = false
            setOnClickListener { requestAccess() }
        }
        val markSize = (104 * resources.displayMetrics.density).toInt()
        val mark = ImageView(this).apply {
            setImageResource(R.drawable.roaches_mark)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(getColor(R.color.roaches_canvas))
            addView(mark, LinearLayout.LayoutParams(markSize, markSize))
            addView(status)
            addView(connect)
        })
        render()
    }

    override fun onStart() {
        super.onStart()
        Burner.observer = refresh
        render()
    }

    override fun onResume() {
        super.onResume()
        if (checkingSettings) {
            checkingSettings = false
            if (notificationAccess() && mediaGranted()) Burner.connect(applicationContext)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("checkingSettings", checkingSettings)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (Burner.observer === refresh) Burner.observer = null
        super.onStop()
    }

    private fun render() {
        status.text = if (Burner.connected) "Connected" else "Disconnected"
        status.setTextColor(getColor(if (Burner.connected) R.color.roaches_crawl else R.color.roaches_ink))
        connect.isEnabled = !Burner.active
        connect.visibility = if (Burner.connected) Button.GONE else Button.VISIBLE
    }

    private fun requestAccess() {
        if (mediaGranted()) {
            requestNotifications()
            return
        }
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        requestPermissions(permissions, 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && mediaGranted()) requestNotifications()
    }

    private fun notificationAccess(): Boolean =
        getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(ComponentName(this, RoachNotifications::class.java))

    private fun requestNotifications() {
        if (notificationAccess()) {
            Burner.connect(applicationContext)
        } else {
            checkingSettings = true
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }
}
