package app.dirty.launcher

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.*

object Look { var mono = true }                 // shake the phone to flip
object Tilt { var rx = 0f; var ry = 0f }        // gyro parallax, set by MainActivity
object Eggs { var say: (String) -> Unit = {} }  // message line under the clock

internal class Faces(val front: Bitmap, val edge: Bitmap, val back: Bitmap, val gloss: Bitmap)

/**
 * A real extruded 3D icon: 10 stacked slices drawn through android.graphics.Camera,
 * z-sorted by facing. Hold + drag to spin (dock icons spin instantly). Flings keep spinning,
 * then a detent spring snaps it back to face-front. The back face shows the app name in dots.
 */
class IconView3D(ctx: Context, private val spinNow: Boolean = false, sizeDp: Int = 64) : View(ctx) {
    companion object {
        const val SPIN_DIR = 1f            // flip to -1f if icons spin against your finger
        @Volatile var grabbing = false
        private val cache = HashMap<String, Faces>()
    }

    private val d = resources.displayMetrics.density
    private val s = (sizeDp * d).toInt()
    private val box = (s * 1.4f).toInt()
    private val layers = if ((ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice) 5 else 9
    private val step = s * .24f / layers   // same total thickness whatever the layer count
    private val cam = Camera().apply { setLocation(0f, 0f, -10f) }
    private val mx = Matrix()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shade = Array(layers + 1) { val b = 255 - it * 90 / layers; LightingColorFilter(Color.rgb(b, b, b), 0) }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, s * .5f, 0x30FFFFFF, 0, Shader.TileMode.CLAMP)
    }

    private var key = ""
    private var label = ""
    private var provider: (() -> Drawable)? = null
    private var faces: Faces? = null

    private var ax = 0f; private var ay = 0f
    private var vx = 0f; private var vy = 0f
    private var grabbed = false
    private var running = false
    private var moved = false
    private var lastT = 0L
    private var spun = 0f
    private var lastIdx = 0
    private var downX = 0f; private var downY = 0f; private var lastX = 0f; private var lastY = 0f
    private var downT = 0L
    private var vt: VelocityTracker? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    fun bind(key: String, label: String, provider: () -> Drawable) {
        this.key = key; this.label = label; this.provider = provider
        faces = null; ax = 0f; ay = 0f; vx = 0f; vy = 0f; spun = 0f
        invalidate()
    }

    fun refresh() { faces = null; invalidate() }

    fun roll(delayMs: Long = 0) {
        postDelayed({ vy = 900f; vx = 0f; kick() }, delayMs)
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(resolveSize(box, w), resolveSize(box, h))

    private fun faces(): Faces {
        faces?.let { return it }
        val f = cache.getOrPut("$key|${Look.mono}|$s") { make() }
        faces = f
        return f
    }

    private fun make(): Faces {
        val sf = s.toFloat(); val rad = s * .3f
        val rr = RectF(0f, 0f, sf, sf)
        val clip = Path().apply { addRoundRect(rr, rad, rad, Path.Direction.CW) }

        val src = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        Canvas(src).also { c ->
            c.clipPath(clip)
            provider?.invoke()?.let { it.setBounds(0, 0, s, s); it.draw(c) }
        }
        val front = if (Look.mono) Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888).also {
            val cm = ColorMatrix().apply { setSaturation(0f) }
            cm.postConcat(ColorMatrix(floatArrayOf(
                1.25f, 0f, 0f, 0f, -18f, 0f, 1.25f, 0f, 0f, -18f,
                0f, 0f, 1.25f, 0f, -18f, 0f, 0f, 0f, 1f, 0f)))
            Canvas(it).drawBitmap(src, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(cm) })
        } else src

        val edgeColor = if (Look.mono) 0xFFB4B4B4.toInt() else {
            val px = Bitmap.createScaledBitmap(src, 1, 1, true).getPixel(0, 0)
            val hsv = FloatArray(3); Color.colorToHSV(px, hsv)
            hsv[2] = (hsv[2] * .8f).coerceAtMost(.85f)
            Color.HSVToColor(hsv)
        }
        val edge = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        Canvas(edge).drawRoundRect(rr, rad, rad, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = edgeColor })

        // back face: dot grid + app name, pre-mirrored so it reads correctly when flipped
        val back = edge.copy(Bitmap.Config.ARGB_8888, true)
        val bc = Canvas(back)
        bc.scale(-1f, 1f, sf / 2, sf / 2)
        val ink = if ((.299f * Color.red(edgeColor) + .587f * Color.green(edgeColor) + .114f * Color.blue(edgeColor)) / 255f > .5f) 0xFF111111.toInt() else 0xFFF2F2F2.toInt()
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (ink and 0x00FFFFFF) or 0x30000000 }
        for (i in 1..7) for (j in 1..7) bc.drawCircle(i * sf / 8, j * sf / 8, sf * .014f, dot)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink; typeface = Typeface.MONOSPACE; textSize = sf * .14f
            textAlign = Paint.Align.CENTER; letterSpacing = .1f
        }
        bc.drawText(label.uppercase().take(8), sf / 2, sf / 2 + tp.textSize / 3, tp)
        bc.drawCircle(sf * .2f, sf * .2f, sf * .04f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF2D2D.toInt() })

        val gloss = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        Canvas(gloss).also { c ->
            c.clipPath(clip)
            c.drawRect(0f, 0f, sf, sf, Paint().apply {
                shader = LinearGradient(0f, 0f, sf * .9f, sf * .9f,
                    intArrayOf(0x66FFFFFF, 0x00FFFFFF, 0x14FFFFFF), floatArrayOf(0f, .5f, 1f), Shader.TileMode.CLAMP)
            })
        }
        return Faces(front, edge, back, gloss)
    }

    override fun onDraw(canvas: Canvas) {
        val f = faces()
        val cx = width / 2f; val cy = height / 2f; val h = s / 2f
        val rx = ax + if (grabbed) 0f else Tilt.rx
        val ry = ay + if (grabbed) 0f else Tilt.ry
        val facing = cos(Math.toRadians(rx.toDouble())) * cos(Math.toRadians(ry.toDouble()))

        // floor glow
        canvas.save()
        canvas.translate(cx, cy + s * .62f); canvas.scale(1f, .22f)
        glow.alpha = (255 * (.5 + .5 * abs(facing))).toInt()
        canvas.drawCircle(0f, 0f, s * .5f, glow)
        canvas.restore()

        val order = if (facing >= 0) (layers downTo 0) else (0..layers)
        for (k in order) {
            cam.save(); cam.rotateX(rx); cam.rotateY(ry); cam.translate(0f, 0f, k * step)
            cam.getMatrix(mx); cam.restore()
            mx.preTranslate(-h, -h); mx.postTranslate(cx, cy)
            val bmp = when (k) { 0 -> f.front; layers -> f.back; else -> f.edge }
            paint.colorFilter = if (k == 0) null else shade[k]
            canvas.drawBitmap(bmp, mx, paint)
            if (k == 0 && facing >= 0) { paint.colorFilter = null; canvas.drawBitmap(f.gloss, mx, paint) }
        }
        paint.colorFilter = null
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val dt = ((now - lastT) / 1e9f).coerceIn(0.001f, 0.033f); lastT = now
            val sp = hypot(vx, vy)
            val k = if (sp > 300f) 0f else 160f     // free spin when fast, detent spring when slow
            val c = if (sp > 300f) 1.5f else 14f
            vx += (-k * (ax - round(ax / 360f) * 360f) - c * vx) * dt
            vy += (-k * (ay - round(ay / 360f) * 360f) - c * vy) * dt
            val pay = ay
            ax += vx * dt; ay += vy * dt
            spun += abs(ay - pay) + abs(vx * dt)
            val idx = floor((ay + 90f) / 180f).toInt()
            if (idx != lastIdx) { lastIdx = idx; if (sp > 250f) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
            if (spun > 4000f) { spun = 0f; Eggs.say("DIZZY") }
            val tx = round(ax / 360f) * 360f; val ty = round(ay / 360f) * 360f
            if (sp < 3f && abs(ax - tx) < .15f && abs(ay - ty) < .15f) {
                ax = 0f; ay = 0f; vx = 0f; vy = 0f; running = false; invalidate()
            } else { invalidate(); postOnAnimation(this) }
        }
    }

    private fun kick() {
        if (grabbed || running) return
        running = true; lastT = System.nanoTime(); postOnAnimation(tick)
    }

    private val grabRun = Runnable { if (!moved) grab() }

    private fun grab() {
        if (grabbed) return
        grabbed = true; grabbing = true; running = false
        removeCallbacks(tick)
        parent?.requestDisallowInterceptTouchEvent(true)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        animate().scaleX(1.14f).scaleY(1.14f).setDuration(120).start()
        invalidate()
    }

    private fun release() {
        if (!grabbed) return
        grabbed = false; grabbing = false
        animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        if (hypot(vx, vy) > 2200f) Eggs.say("WHEEE")
        kick()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downT = e.eventTime; moved = false
                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(e) }
                // catching a spinning icon mid-flight
                if (running || hypot(vx, vy) > 3f) { removeCallbacks(tick); running = false; grab() }
                else postDelayed(grabRun, 170)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(e)
                if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
                    moved = true
                    if (spinNow) grab() else removeCallbacks(grabRun)
                }
                if (grabbed) {
                    ay += (e.x - lastX) * .7f * SPIN_DIR
                    ax -= (e.y - lastY) * .7f * SPIN_DIR
                    vx = 0f; vy = 0f
                    invalidate()
                }
                lastX = e.x; lastY = e.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(grabRun)
                if (grabbed) {
                    vt?.computeCurrentVelocity(1000)
                    vy = (vt?.xVelocity ?: 0f) * .7f * SPIN_DIR
                    vx = -(vt?.yVelocity ?: 0f) * .7f * SPIN_DIR
                    release()
                } else if (!moved && e.eventTime - downT < 400) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    performClick()
                }
                vt?.recycle(); vt = null
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(grabRun)
                if (grabbed) { vx = 0f; vy = 0f; release() }
                vt?.recycle(); vt = null
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick); removeCallbacks(grabRun)
        running = false
        if (grabbed) { grabbed = false; grabbing = false }
        super.onDetachedFromWindow()
    }
}
