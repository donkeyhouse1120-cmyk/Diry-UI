package app.dirty.launcher

import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

/** Dot-matrix clock. Dots are beads: they spring away from your finger and pop up toward you. */
class DotClockView(ctx: Context) : View(ctx) {
    private val cols = 11
    private val rows = 15
    private val n = cols * rows
    private val ox = FloatArray(n); private val oy = FloatArray(n)
    private val vx = FloatArray(n); private val vy = FloatArray(n)
    private val lift = FloatArray(n)
    private val on = BooleanArray(n)
    private val d = resources.displayMetrics.density

    private val font = listOf(
        "01110,10001,10011,10101,11001,10001,01110",
        "00100,01100,00100,00100,00100,00100,01110",
        "01110,10001,00001,00010,00100,01000,11111",
        "11110,00001,00001,01110,00001,00001,11110",
        "00010,00110,01010,10010,11111,00010,00010",
        "11111,10000,11110,00001,00001,10001,01110",
        "00110,01000,10000,11110,10001,10001,01110",
        "11111,00001,00010,00100,01000,01000,01000",
        "01110,10001,10001,01110,10001,10001,01110",
        "01110,10001,10001,01111,00001,00010,01100"
    ).map { it.split(",") }

    private val dotP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hiP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val offP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2AFFFFFF }
    private val ledP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF2D2D.toInt() }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8A8A8A.toInt(); typeface = Typeface.MONOSPACE; textSize = 12 * d * 1.0f
        textAlign = Paint.Align.CENTER; letterSpacing = .25f
    }
    private val dateFmt = SimpleDateFormat("EEE d MMM", Locale.getDefault())

    private var pitch = 0f; private var left = 0f; private var top = 0f
    private var ledX = 0f; private var ledY = 0f; private var ledOn = true
    private var red = false
    private var curMin = -1
    private var msg: String? = null; private var msgUntil = 0L
    private var looseUntil = 0L
    private var lastDraw = 0L
    private var touching = false; private var tx = 0f; private var ty = 0f
    private var dx0 = 0f; private var dy0 = 0f; private var t0 = 0L
    private var taps = 0; private var lastTap = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val secondTick = object : Runnable {
        override fun run() {
            ledOn = !ledOn
            val cal = Calendar.getInstance()
            if (cal.get(Calendar.MINUTE) != curMin) {
                fill()
                val h = cal.get(Calendar.HOUR_OF_DAY)
                if (h % 12 == cal.get(Calendar.MINUTE) % 12 && h == cal.get(Calendar.MINUTE)) say("MAKE A WISH", 6000)
            }
            invalidate()
            handler.postDelayed(this, 1000)
        }
    }

    fun say(text: String, ms: Long = 2800) { msg = text; msgUntil = SystemClock.uptimeMillis() + ms; invalidate() }

    private fun fill() {
        val cal = Calendar.getInstance()
        var h = cal.get(Calendar.HOUR_OF_DAY); val m = cal.get(Calendar.MINUTE)
        if (!DateFormat.is24HourFormat(context)) { h %= 12; if (h == 0) h = 12 }
        curMin = m
        on.fill(false)
        stamp(h / 10, 0, 0); stamp(h % 10, 6, 0); stamp(m / 10, 0, 8); stamp(m % 10, 6, 8)
    }

    private fun stamp(dig: Int, c0: Int, r0: Int) {
        val g = font[dig]
        for (r in 0..6) for (c in 0..4) if (g[r][c] == '1') on[(r0 + r) * cols + c0 + c] = true
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); fill(); handler.postDelayed(secondTick, 1000) }
    override fun onDetachedFromWindow() { handler.removeCallbacks(secondTick); super.onDetachedFromWindow() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        pitch = min(w * .78f / (cols - 1), h * .80f / (rows - 1))
        left = (w - pitch * (cols - 1)) / 2f
        top = max(h * .03f, (h * .92f - pitch * (rows - 1)) / 2f)   // centered in any shape of view
        ledX = left + (cols - 1) * pitch + pitch * .95f
        ledY = top
        txt.textSize = max(11f * d, pitch * .26f)
    }

    override fun onDraw(cv: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastDraw) / 1000f).coerceIn(.001f, .033f); lastDraw = now
        val loose = now < looseUntil
        val k = if (loose) 22f else 120f; val c = if (loose) 3.5f else 9f
        val reach = pitch * 2.6f
        val r = pitch * .36f
        dotP.color = if (red) 0xFFC81E1E.toInt() else 0xFFCACACA.toInt()
        hiP.color = if (red) 0xCCFF9A90.toInt() else 0xCCFFFFFF.toInt()
        var energy = 0f
        for (i in 0 until n) {
            val col = i % cols; val row = i / cols
            val px = left + col * pitch + ox[i]; val py = top + row * pitch + oy[i]
            var fx = -k * ox[i] - c * vx[i]; var fy = -k * oy[i] - c * vy[i]; var tl = 0f
            if (touching) {
                val ddx = px - tx; val ddy = py - ty; val dist = hypot(ddx, ddy)
                if (dist < reach && dist > .01f) {
                    val f = 1f - dist / reach
                    fx += ddx / dist * f * pitch * 420f; fy += ddy / dist * f * pitch * 420f; tl = f
                }
            }
            vx[i] += fx * dt; vy[i] += fy * dt
            ox[i] += vx[i] * dt; oy[i] += vy[i] * dt
            lift[i] += (tl - lift[i]) * .25f
            energy += abs(ox[i]) + abs(oy[i]) + abs(vx[i]) * .02f + abs(vy[i]) * .02f + lift[i]
            if (on[i]) {
                val lr = r * (1f + lift[i] * .4f)
                cv.drawCircle(px, py, lr, dotP)
                cv.drawCircle(px - lr * .25f, py - lr * .28f, lr * .42f, hiP)
            } else cv.drawCircle(px, py, r * .5f, offP)
        }
        if (ledOn) cv.drawCircle(ledX, ledY, r * .8f, ledP)
        val text = if (msg != null && now < msgUntil) msg!! else dateFmt.format(Date()).uppercase()
        cv.drawText(text, width / 2f, height * .97f, txt)
        if (touching || energy > .5f || loose) postInvalidateOnAnimation()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { touching = true; tx = e.x; ty = e.y; dx0 = e.x; dy0 = e.y; t0 = e.eventTime; invalidate() }
            MotionEvent.ACTION_MOVE -> { tx = e.x; ty = e.y; invalidate() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                if (e.actionMasked == MotionEvent.ACTION_UP && hypot(e.x - dx0, e.y - dy0) < 20 * d && e.eventTime - t0 < 300) tap(e.x, e.y)
                invalidate()
            }
        }
        return true
    }

    private fun tap(x: Float, y: Float) {
        if (hypot(x - ledX, y - ledY) < pitch * 2.2f) { red = !red; say(if (red) "RED ALERT" else "ALL CLEAR"); return }
        val now = SystemClock.uptimeMillis()
        taps = if (now - lastTap < 1500) taps + 1 else 1
        lastTap = now
        if (taps >= 5) { taps = 0; boom() }
    }

    private fun boom() {
        looseUntil = SystemClock.uptimeMillis() + 2200
        val rnd = Random()
        for (i in 0 until n) { vx[i] = (rnd.nextFloat() - .5f) * pitch * 60f; vy[i] = (rnd.nextFloat() - .5f) * pitch * 60f }
        say("BOOM"); invalidate()
    }
}
