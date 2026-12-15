package app.dirty.launcher

import android.app.Activity
import android.app.ActivityOptions
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.text.TextUtils
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

class App(val label: String, val pkg: String, val cls: String)

/** dirty: one launcher for any Android 5.0+ device. Phone, tablet, foldable, portrait, landscape, split-screen. */
class MainActivity : Activity(), SensorEventListener {
    private lateinit var root: FrameLayout
    private lateinit var clock: DotClockView
    private lateinit var dock: LinearLayout
    private lateinit var drawer: RecyclerView
    private lateinit var detector: GestureDetector
    private var sm: SensorManager? = null
    private var adapter = AppAdapter()
    private var apps = listOf<App>()
    private var drawerOpen = false
    private var intro = true

    // layout, recomputed on every configuration change
    private var iconDp = 64
    private var dockN = 4

    // sensors
    private var sgx = 0f; private var sgz = 0f; private var bgx = 0f; private var bgz = 0f
    private var seeded = false
    private var spikeT = 0L; private var shakeT = 0L

    private val pkgRx = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { reload() } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        else window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.setOnApplyWindowInsetsListener { v, ins ->   // status bar, nav bar, notch, side cutouts
            @Suppress("DEPRECATION")
            v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            ins
        }

        clock = DotClockView(this)
        dock = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        drawer = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 4)
            setBackgroundColor(0xF2050505.toInt())
            clipToPadding = false
            setPadding(dp(8), dp(28), dp(8), dp(40))
            visibility = View.INVISIBLE
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        root.addView(clock); root.addView(dock)
        root.addView(drawer, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (!drawerOpen && !IconView3D.grabbing && vy < -1200f && abs(vy) > abs(vx)) openDrawer()
                return false
            }
        })
        val drawerDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (drawerOpen && !IconView3D.grabbing && vy > 1500f && !drawer.canScrollVertically(-1)) closeDrawer()
                return false
            }
        })
        drawer.setOnTouchListener { _, ev -> drawerDetector.onTouchEvent(ev); false }

        Eggs.say = { clock.say(it) }
        sm = getSystemService(SENSOR_SERVICE) as? SensorManager
        registerReceiver(pkgRx, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package")
        })
        apps = loadApps()
        relayout()
    }

    override fun onConfigurationChanged(c: Configuration) { super.onConfigurationChanged(c); relayout() }

    /** Adapts to any screen: size class, orientation, density. */
    private fun relayout() {
        val dm = resources.displayMetrics
        val w = dm.widthPixels; val h = dm.heightPixels
        val wDp = w / dm.density; val hDp = h / dm.density
        val land = w > h
        val tablet = min(wDp, hDp) >= 600f
        iconDp = if (tablet) 76 else 64
        dockN = if (tablet) 6 else 4
        val cell = iconDp * 1.4f + 10f
        (drawer.layoutManager as GridLayoutManager).spanCount = (wDp / cell).toInt().coerceIn(4, 10)

        val dockH = dp((iconDp * 1.4f).toInt() + 16)
        if (land) {
            clock.layoutParams = FrameLayout.LayoutParams((w * .45f).toInt(), -1, Gravity.START)
            dock.layoutParams = FrameLayout.LayoutParams((w * .50f).toInt(), dockH, Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { rightMargin = dp(16) }
        } else {
            clock.layoutParams = FrameLayout.LayoutParams(-1, min(h * .40f, w * 1.2f).toInt()).apply { topMargin = dp(24) }
            dock.layoutParams = FrameLayout.LayoutParams(-1, dockH, Gravity.BOTTOM)
                .apply { bottomMargin = dp(20); leftMargin = dp(12); rightMargin = dp(12) }
        }
        if (!drawerOpen) drawer.translationY = h.toFloat()
        adapter = AppAdapter(); drawer.adapter = adapter
        buildDock()
        root.requestApplyInsets()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean { detector.onTouchEvent(ev); return super.dispatchTouchEvent(ev) }

    override fun onResume() {
        super.onResume()
        sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        if (intro) { intro = false; icons().forEachIndexed { i, v -> v.roll(150L * i + 200) } }
    }
    override fun onPause() { sm?.unregisterListener(this); super.onPause() }
    override fun onDestroy() { unregisterReceiver(pkgRx); super.onDestroy() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasCategory(Intent.CATEGORY_HOME)) { if (drawerOpen) closeDrawer() else drawer.scrollToPosition(0) }
    }
    @Deprecated("launcher: never exit")
    override fun onBackPressed() { if (drawerOpen) closeDrawer() }

    // ---------- apps ----------
    private fun loadApps(): List<App> {
        val pm = packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(i, 0)
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.activityInfo.name) }
            .filter { it.pkg != packageName }
            .sortedBy { it.label.lowercase() }
    }

    /** Phone, messages, camera, browser: whatever this device (any maker) has set as default. */
    private fun dockApps(): List<App> {
        val pm = packageManager
        val probes = listOf(
            Intent(Intent.ACTION_DIAL),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING),
            Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
        )
        val picked = probes.mapNotNull { pm.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName }
            .filter { it != "android" }.distinct()
            .mapNotNull { p -> apps.firstOrNull { it.pkg == p } }
        return (picked + apps).distinctBy { it.pkg }.take(dockN)
    }

    private fun icon(a: App): Drawable = packageManager.getActivityIcon(ComponentName(a.pkg, a.cls))

    private fun buildDock() {
        dock.removeAllViews()
        for (a in dockApps()) {
            val v = IconView3D(this, true, iconDp)
            v.bind(a.pkg, a.label) { icon(a) }
            v.setOnClickListener { launch(a, v) }
            dock.addView(v, LinearLayout.LayoutParams(0, -1, 1f))
        }
    }

    private fun reload() { apps = loadApps(); adapter.notifyDataSetChanged(); buildDock() }

    private fun launch(a: App, from: View) {
        try {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(a.pkg, a.cls))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            val o = ActivityOptions.makeScaleUpAnimation(from, 0, 0, from.width, from.height)
            startActivity(i, o.toBundle())
        } catch (_: Exception) { clock.say("CANT OPEN") }
    }

    // ---------- drawer ----------
    private fun openDrawer() {
        drawerOpen = true; drawer.visibility = View.VISIBLE
        drawer.animate().translationY(0f).setDuration(320).setInterpolator(DecelerateInterpolator(2f)).start()
        clock.animate().alpha(0f).scaleX(.92f).scaleY(.92f).setDuration(250).start()
        dock.animate().alpha(0f).setDuration(200).start()
    }
    private fun closeDrawer() {
        drawerOpen = false
        drawer.animate().translationY(resources.displayMetrics.heightPixels.toFloat()).setDuration(260)
            .setInterpolator(DecelerateInterpolator(1.5f)).withEndAction { drawer.visibility = View.INVISIBLE }.start()
        clock.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(300).start()
        dock.animate().alpha(1f).setDuration(300).start()
    }

    private fun icons(): List<IconView3D> {
        val l = ArrayList<IconView3D>()
        for (i in 0 until dock.childCount) (dock.getChildAt(i) as? IconView3D)?.let { l += it }
        for (i in 0 until drawer.childCount) ((drawer.getChildAt(i) as? ViewGroup)?.getChildAt(0) as? IconView3D)?.let { l += it }
        return l
    }

    inner class VH(v: View, val icon: IconView3D, val tv: TextView) : RecyclerView.ViewHolder(v)

    inner class AppAdapter : RecyclerView.Adapter<VH>() {
        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val col = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(-1, -2); setPadding(0, dp(8), 0, dp(8))
            }
            val ic = IconView3D(this@MainActivity, false, iconDp)
            val tv = TextView(this@MainActivity).apply {
                typeface = Typeface.MONOSPACE; textSize = 9.5f; setTextColor(0xFF8A8A8A.toInt())
                gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; letterSpacing = .08f
                setPadding(dp(4), 0, dp(4), 0)
            }
            col.addView(ic, LinearLayout.LayoutParams(-2, -2))
            col.addView(tv, LinearLayout.LayoutParams(-1, -2))
            return VH(col, ic, tv)
        }
        override fun getItemCount() = apps.size
        override fun onBindViewHolder(h: VH, pos: Int) {
            val a = apps[pos]
            h.icon.bind(a.pkg, a.label) { icon(a) }
            h.icon.setOnClickListener { launch(a, h.icon) }
            h.tv.text = a.label.uppercase()
        }
    }

    // ---------- sensors: parallax tilt + shake (silently skipped if the device has no accelerometer) ----------
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
        val g = sqrt(x * x + y * y + z * z) / 9.81f
        val now = SystemClock.uptimeMillis()
        if (g > 2.4f && now - shakeT > 1500) {
            if (now - spikeT in 150..700) { shakeT = now; spikeT = 0; onShake() } else spikeT = now
        }
        if (!seeded) { sgx = x; sgz = z; bgx = x; bgz = z; seeded = true }
        sgx += (x - sgx) * .12f; sgz += (z - sgz) * .12f
        bgx += (x - bgx) * .004f; bgz += (z - bgz) * .004f
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val tx = if (land) (sgz - bgz) else (sgx - bgx)   // sensor axes rotate with the screen
        val tz = if (land) (sgx - bgx) else (sgz - bgz)
        val ry = (tx * -2.2f).coerceIn(-9f, 9f)
        val rx = (tz * 2.2f).coerceIn(-9f, 9f)
        if (abs(ry - Tilt.ry) + abs(rx - Tilt.rx) > .15f) {
            Tilt.rx = rx; Tilt.ry = ry
            icons().forEach { it.invalidate() }
        }
    }

    private fun onShake() {
        Look.mono = !Look.mono
        clock.say(if (Look.mono) "MONO" else "COLOR")
        window.decorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        icons().forEachIndexed { i, v -> v.refresh(); v.roll(i * 70L) }
    }
}
