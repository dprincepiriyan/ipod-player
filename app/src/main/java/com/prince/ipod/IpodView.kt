package com.prince.ipod

import android.content.Context
import android.graphics.*
import android.media.AudioManager
import android.text.TextPaint
import android.text.TextUtils
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.Player
import kotlin.math.*

enum class Btn { MENU, PREV, NEXT, PLAY, SELECT }
class Row(val label: String, val sub: Boolean = false, val right: () -> String? = { null }, val action: () -> Unit = {})
/** rows == null means the Now Playing screen. */
class Page(val title: String, val rows: List<Row>?) { var sel = 0; var top = 0 }

/** Draws the whole iPod (screen + click wheel) and turns wheel touches into ticks and button presses. */
class IpodView(ctx: Context) : View(ctx) {
    var page = Page("iPod", emptyList())
    var player: Player? = null
    var art: Bitmap? = null
    var mode = 0 // Now Playing bottom bar: 0 progress, 1 volume, 2 scrubbing
    var battery = 100
    var onTick: (Int) -> Unit = {}
    var onButton: (Btn) -> Unit = {}

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val scr = RectF()
    private val bezel = RectF()
    private var insetTop = 0f
    private var insetBottom = 0f
    private var cx = 0f; private var cy = 0f; private var rr = 0f; private var rc = 0f
    private var rowH = 1f
    private var pressed: Btn? = null

    init {
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars())
            insetTop = b.top.toFloat(); insetBottom = b.bottom.toFloat(); invalidate(); ins
        }
    }

    private val visibleRows get() = ((scr.height() - rowH) / rowH).toInt()

    // ---------- drawing ----------

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val m = w * 0.07f
        scr.set(m, insetTop + m * 1.3f, w - m, insetTop + m * 1.3f + (w - 2 * m) * 0.78f)
        bezel.set(scr); bezel.inset(-w * 0.025f, -w * 0.025f)
        rowH = scr.height() / 8.2f
        cx = w / 2; cy = (bezel.bottom + h - insetBottom) / 2
        rr = min(w * 0.40f, (h - insetBottom - bezel.bottom) / 2 - m * 0.6f); rc = rr * 0.37f

        grad(0f, h, 0xFFFFFFFF, 0xFFE2E3E6); c.drawRect(0f, 0f, w, h, p); p.shader = null
        p.color = 0xFF151515.toInt(); c.drawRoundRect(bezel, w * 0.03f, w * 0.03f, p)
        c.save(); c.clipRect(scr)
        p.color = Color.WHITE; c.drawRect(scr, p)
        page.rows?.let { drawList(c, it) } ?: drawNowPlaying(c)
        drawTitleBar(c)
        c.restore()
        drawWheel(c)
    }

    private fun grad(top: Float, bottom: Float, a: Long, b: Long) {
        p.shader = LinearGradient(0f, top, 0f, bottom, a.toInt(), b.toInt(), Shader.TileMode.CLAMP)
    }

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, align: Paint.Align, maxW: Float = 1e6f) {
        tp.textSize = size; tp.color = color; tp.textAlign = align
        tp.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        c.drawText(TextUtils.ellipsize(s, tp, maxW, TextUtils.TruncateAt.END).toString(), x, y, tp)
    }

    /** Right-pointing (dir=1) or left-pointing (dir=-1) triangle with its flat side at x. */
    private fun tri(x: Float, y: Float, s: Float, dir: Int) {
        path.moveTo(x, y - s); path.lineTo(x + dir * 1.3f * s, y); path.lineTo(x, y + s); path.close()
    }

    private fun drawTitleBar(c: Canvas) {
        val b = scr.top + rowH
        grad(scr.top, b, 0xFFFDFDFD, 0xFFC6CBD1); c.drawRect(scr.left, scr.top, scr.right, b, p); p.shader = null
        p.color = 0xFF7D848B.toInt(); c.drawRect(scr.left, b - 1.5f, scr.right, b, p)
        text(c, page.title, scr.centerX(), scr.top + rowH * 0.68f, rowH * 0.5f, Color.BLACK, true, Paint.Align.CENTER, scr.width() * 0.6f)

        val s = rowH * 0.2f; val x = scr.left + rowH * 0.35f; val y = scr.top + rowH / 2
        p.color = 0xFF3C3F43.toInt(); path.reset()
        when {
            player?.isPlaying == true -> { tri(x, y, s, 1); c.drawPath(path, p) }
            player?.currentMediaItem != null -> { c.drawRect(x, y - s, x + s * 0.6f, y + s, p); c.drawRect(x + s, y - s, x + s * 1.6f, y + s, p) }
        }

        val bw = rowH * 0.85f; val bh = rowH * 0.42f; val br = scr.right - rowH * 0.45f
        val box = RectF(br - bw, y - bh / 2, br, y + bh / 2)
        p.color = 0xFF55595E.toInt(); c.drawRect(br, y - bh / 4, br + bh * 0.18f, y + bh / 4, p)
        c.drawRoundRect(box, 3f, 3f, p)
        box.inset(2.5f, 2.5f); p.color = Color.WHITE; c.drawRect(box, p)
        box.right = box.left + box.width() * battery / 100f
        if (battery <= 20) p.color = 0xFFE0352B.toInt() else grad(box.top, box.bottom, 0xFFA6EB7C, 0xFF3D9E1F)
        c.drawRect(box, p); p.shader = null
    }

    private fun drawList(c: Canvas, rows: List<Row>) {
        val vis = max(1, visibleRows)
        if (page.sel < page.top) page.top = page.sel
        if (page.sel >= page.top + vis) page.top = page.sel - vis + 1
        val scroll = rows.size > vis
        val right = if (scroll) scr.right - rowH * 0.38f else scr.right
        val pad = rowH * 0.3f
        for (i in page.top until min(rows.size, page.top + vis)) {
            val y = scr.top + rowH + (i - page.top) * rowH
            val sel = i == page.sel
            val col = if (sel) Color.WHITE else Color.BLACK
            if (sel) { grad(y, y + rowH, 0xFF78B8F5, 0xFF1A68D0); c.drawRect(scr.left, y, right, y + rowH, p); p.shader = null }
            val r = rows[i]
            var end = right - pad
            if (r.sub) {
                p.color = col; p.style = Paint.Style.STROKE; p.strokeWidth = rowH * 0.08f; path.reset()
                path.moveTo(end - rowH * 0.18f, y + rowH * 0.3f); path.lineTo(end, y + rowH / 2); path.lineTo(end - rowH * 0.18f, y + rowH * 0.7f)
                c.drawPath(path, p); p.style = Paint.Style.FILL
                end -= rowH * 0.5f
            }
            r.right()?.let { text(c, it, end, y + rowH * 0.68f, rowH * 0.46f, col, false, Paint.Align.RIGHT); end -= tp.measureText(it) + pad }
            text(c, r.label, scr.left + pad, y + rowH * 0.68f, rowH * 0.5f, col, true, Paint.Align.LEFT, end - scr.left - pad)
        }
        if (scroll) {
            val t = scr.top + rowH; val th = scr.bottom - t
            grad(t, scr.bottom, 0xFFE9ECEF, 0xFFCDD1D6); c.drawRect(right, t, scr.right, scr.bottom, p)
            grad(t, scr.bottom, 0xFF78B8F5, 0xFF1A68D0)
            c.drawRect(right + 2, t + th * page.top / rows.size, scr.right - 2, t + th * (page.top + vis) / rows.size, p); p.shader = null
        }
    }

    private fun fmt(ms: Long) = (ms / 1000).let { "%d:%02d".format(it / 60, it % 60) }

    private fun drawNowPlaying(c: Canvas) {
        val pl = player
        val top = scr.top + rowH
        if (pl?.currentMediaItem == null) {
            text(c, "Nothing Playing", scr.centerX(), scr.centerY(), rowH * 0.5f, Color.GRAY, true, Paint.Align.CENTER); return
        }
        val md = pl.mediaMetadata
        val pad = rowH * 0.4f
        text(c, "${pl.currentMediaItemIndex + 1} of ${pl.mediaItemCount}", scr.left + pad, top + rowH * 0.62f, rowH * 0.4f, Color.DKGRAY, false, Paint.Align.LEFT)

        val a = scr.height() * 0.46f
        val ar = RectF(scr.left + pad, top + rowH * 0.9f, scr.left + pad + a, top + rowH * 0.9f + a)
        art?.let { c.drawBitmap(it, null, ar, p) } ?: run {
            grad(ar.top, ar.bottom, 0xFFB9BEC4, 0xFF7E858D); c.drawRect(ar, p); p.shader = null
            text(c, "♪", ar.centerX(), ar.centerY() + a * 0.18f, a * 0.5f, Color.WHITE, false, Paint.Align.CENTER)
        }
        val tx = ar.right + pad; val tw = scr.right - pad - tx; val ls = rowH * 0.78f
        text(c, md.title?.toString() ?: "Unknown", tx, ar.top + rowH * 0.6f, rowH * 0.52f, Color.BLACK, true, Paint.Align.LEFT, tw)
        text(c, md.artist?.toString() ?: "", tx, ar.top + rowH * 0.6f + ls, rowH * 0.46f, Color.DKGRAY, false, Paint.Align.LEFT, tw)
        text(c, md.albumTitle?.toString() ?: "", tx, ar.top + rowH * 0.6f + 2 * ls, rowH * 0.46f, Color.DKGRAY, false, Paint.Align.LEFT, tw)

        val bar = RectF(scr.left + pad, scr.bottom - rowH * 1.4f, scr.right - pad, scr.bottom - rowH * 1.08f)
        val dur = pl.duration.coerceAtLeast(0); val pos = pl.currentPosition.coerceIn(0, max(dur, 0))
        val frac: Float
        if (mode == 1) {
            val s = bar.height() * 0.5f; val y = bar.centerY()
            p.color = Color.DKGRAY; path.reset()
            tri(bar.left + s * 1.8f, y, s * 0.7f, -1); tri(bar.right - s * 0.2f, y, s, -1)
            c.drawPath(path, p); c.drawRect(bar.left + s * 1.6f, y - s * 0.35f, bar.left + s * 2.2f, y + s * 0.35f, p)
            c.drawRect(bar.right, y - s * 0.5f, bar.right + s * 0.6f, y + s * 0.5f, p)
            bar.inset(s * 3f, 0f); bar.offset(-s * 0.4f, 0f)
            frac = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        } else {
            frac = if (dur > 0) pos.toFloat() / dur else 0f
            val ty = bar.bottom + rowH * 0.6f
            text(c, fmt(pos), bar.left, ty, rowH * 0.42f, Color.BLACK, true, Paint.Align.LEFT)
            text(c, "-" + fmt(dur - pos), bar.right, ty, rowH * 0.42f, Color.BLACK, true, Paint.Align.RIGHT)
        }
        grad(bar.top, bar.bottom, 0xFFF4F5F7, 0xFFC9CDD2); c.drawRect(bar, p)
        grad(bar.top, bar.bottom, 0xFF8CC4F8, 0xFF1A68D0); c.drawRect(bar.left, bar.top, bar.left + bar.width() * frac, bar.bottom, p); p.shader = null
        p.color = 0xFF6E757C.toInt(); p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f; c.drawRect(bar, p); p.style = Paint.Style.FILL
        if (mode == 2) { // scrub diamond
            val x = bar.left + bar.width() * frac; val d = bar.height() * 0.9f
            path.reset(); path.moveTo(x, bar.centerY() - d); path.lineTo(x + d * 0.7f, bar.centerY()); path.lineTo(x, bar.centerY() + d); path.lineTo(x - d * 0.7f, bar.centerY()); path.close()
            p.color = Color.WHITE; c.drawPath(path, p); p.color = Color.DKGRAY; p.style = Paint.Style.STROKE; c.drawPath(path, p); p.style = Paint.Style.FILL
        }
    }

    private fun drawWheel(c: Canvas) {
        p.color = 0x22000000; c.drawCircle(cx, cy + rr * 0.015f, rr * 1.012f, p)
        grad(cy - rr, cy + rr, 0xFFF9F9F9, 0xFFD9DADD); c.drawCircle(cx, cy, rr, p); p.shader = null
        pressed?.takeIf { it != Btn.SELECT }?.let {
            val mid = when (it) { Btn.NEXT -> 0f; Btn.PLAY -> 90f; Btn.PREV -> 180f; else -> 270f }
            p.color = 0x16000000; c.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, mid - 45, 90f, true, p)
        }
        val lc = 0xFFA3A6AA.toInt(); val s = rr * 0.085f; val off = rr * 0.69f
        text(c, "MENU", cx, cy - off + rr * 0.06f, rr * 0.15f, lc, true, Paint.Align.CENTER)
        p.color = lc; path.reset()
        var x = cx + off - 1.5f * s // ▶▶|
        tri(x, cy, s, 1); tri(x + 1.3f * s, cy, s, 1); c.drawRect(x + 2.6f * s, cy - s, x + 2.95f * s, cy + s, p)
        x = cx - off + 1.5f * s // |◀◀
        tri(x, cy, s, -1); tri(x - 1.3f * s, cy, s, -1); c.drawRect(x - 2.95f * s, cy - s, x - 2.6f * s, cy + s, p)
        val y = cy + off // ▶‖
        tri(cx - 1.3f * s, y, s, 1); c.drawRect(cx + 0.3f * s, y - s, cx + 0.65f * s, y + s, p); c.drawRect(cx + 0.9f * s, y - s, cx + 1.25f * s, y + s, p)
        c.drawPath(path, p)

        p.color = 0x1F000000; c.drawCircle(cx, cy + 2, rc + 1.5f, p)
        if (pressed == Btn.SELECT) grad(cy - rc, cy + rc, 0xFFD5D6D9, 0xFFE9EAEC) else grad(cy - rc, cy + rc, 0xFFFFFFFF, 0xFFE6E7E9)
        c.drawCircle(cx, cy, rc, p); p.shader = null
    }

    // ---------- touch ----------

    private var lastA = 0.0; private var acc = 0.0; private var moved = false
    private var onScreen = false; private var lastY = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val dx = e.x - cx; val dy = e.y - cy; val r = hypot(dx, dy); val a = atan2(dy.toDouble(), dx.toDouble())
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                onScreen = scr.contains(e.x, e.y); lastY = e.y; moved = false
                if (onScreen) { pressed = null; return true }
                if (r > rr) return false
                lastA = a; acc = 0.0; moved = false
                pressed = when { r < rc -> Btn.SELECT; abs(dx) > abs(dy) -> if (dx > 0) Btn.NEXT else Btn.PREV; dy < 0 -> Btn.MENU; else -> Btn.PLAY }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (onScreen) { // phone-style swipe on the screen: finger up = down the list
                while (lastY - e.y > rowH) { lastY -= rowH; tick(1) }
                while (e.y - lastY > rowH) { lastY += rowH; tick(-1) }
            } else if (r < rc * 0.5f) lastA = a // angle is jumpy near the center, so only start counting on the wheel
            else {
                var d = a - lastA
                if (d > PI) d -= 2 * PI; if (d < -PI) d += 2 * PI
                lastA = a; acc += d
                while (acc > STEP) { acc -= STEP; tick(1) } // clockwise = down / louder / forward
                while (acc < -STEP) { acc += STEP; tick(-1) }
            }
            MotionEvent.ACTION_UP -> { val b = pressed; pressed = null; invalidate(); if (!moved && b != null) onButton(b) }
            MotionEvent.ACTION_CANCEL -> { pressed = null; invalidate() }
        }
        return true
    }

    private fun tick(d: Int) {
        if (!moved) { moved = true; pressed = null }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onTick(d)
    }

    companion object { const val STEP = PI / 10 } // 20 ticks per full turn
}
