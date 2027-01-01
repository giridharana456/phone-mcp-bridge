package com.example.phonemcp

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as Params

/**
 * A floating chat-style bubble over other apps (ported from MuseDive's chat bubble and Nix AI's avatar).
 * Collapsed: a small round handle with a status dot. Tap it for a card with the bridge status, the last commands
 * that ran on this phone, and one-tap controls: Allow / Allow all / Deny when a guarded action waits for you,
 * otherwise Stop (cancel the question and forget Allow all) and Open app. Dragging snaps it to the nearer edge.
 */
internal class CommandBubble(private val service: PhoneControlService) : View(service) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val metrics = resources.displayMetrics
    private val density = metrics.density
    private val scaled = metrics.scaledDensity
    private val position = service.getSharedPreferences("bubble_position", Context.MODE_PRIVATE)
    private var fx = position.getFloat("x", 1f)
    private var fy = position.getFloat("y", .35f)
    private val main = Handler(Looper.getMainLooper())

    private val params = Params(0, 0, Params.TYPE_ACCESSIBILITY_OVERLAY,
        Params.FLAG_NOT_FOCUSABLE or Params.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        title = "Phone MCP Bridge status bubble"
    }
    private val collapsedSize = dp(48)
    private val expandedW = dp(304)

    private var expanded = false
    private var approvalReason: String? = null
    private var contentHeight = 0
    private var blocks: List<Block> = emptyList()
    private var hits: List<Hit> = emptyList()
    private var lastTouch = 0L
    private var dotPhase = 0
    private var tickerOn = false
    private val ticker = object : Runnable {
        override fun run() {
            dotPhase = (dotPhase + 1) % 4
            invalidate()
            if (tickerOn) main.postDelayed(this, 350L)
        }
    }

    private val cSurface = 0xFFF7F7F5.toInt()
    private val cInk = 0xFF111111.toInt()
    private val cInk2 = 0xFF535351.toInt()
    private val cHairline = 0xFFCBCBC6.toInt()
    private val cAccent = 0xFFFF5B14.toInt()
    private val cOk = 0xFF21854D.toInt()
    private val cStop = 0xFFF03A2E.toInt()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG)

    private class Block(val layout: StaticLayout, val box: RectF, val fill: Int, val border: Int, val padX: Float, val padY: Float)
    private class Hit(val label: String, val fillColor: Int, val textColor: Int, val outline: Int, val box: RectF, val onTap: () -> Unit)
    private class Spec(val label: String, val fillColor: Int, val textColor: Int, val outline: Int, val onTap: () -> Unit)

    private val autoCollapse = Runnable {
        if (approvalReason == null) {
            if (SystemClock.uptimeMillis() - lastTouch < AUTO_MS) scheduleCollapse() else collapse()
        }
    }

    fun start() {
        if (parent == null) {
            applySize()
            runCatching { wm.addView(this, params) }
        }
        refresh()
    }

    fun stop() {
        tickerOn = false
        main.removeCallbacks(ticker)
        main.removeCallbacksAndMessages(null)
        if (parent != null) runCatching { wm.removeViewImmediate(this) }
        blocks = emptyList()
        hits = emptyList()
    }

    fun refresh() {
        val pending = ApprovalGate.pendingReason
        if (pending != null && pending != approvalReason) {
            approvalReason = pending
            main.removeCallbacks(autoCollapse)
            expand()
        } else if (pending == null && approvalReason != null) {
            approvalReason = null
            scheduleCollapse()
        }
        if (approvalReason != null && !expanded) expand()
        val busy = service.busy && approvalReason == null
        if (busy != tickerOn) {
            tickerOn = busy
            main.removeCallbacks(ticker)
            if (busy) main.postDelayed(ticker, 350L)
        }
        requestLayout()
        invalidate()
    }

    private fun messages(): String {
        val s = RelayClient.currentStatus
        val lines = mutableListOf<String>()
        lines += when {
            approvalReason != null -> "Needs your OK"
            service.busy -> "Working" + ".".repeat(dotPhase.coerceAtLeast(1))
            service.locked -> "Locked — paused"
            s != "Connected" -> s
            ActionGuard.isTrusted -> "Connected · trusted"
            else -> "Connected"
        }
        val recent = CommandTrace.recent().take(3)
        if (recent.isEmpty()) lines += "No commands yet"
        else for (e in recent) {
            val mark = if (e.ok) "\u2713" else "\u2715"
            lines += "$mark ${e.action} \u00b7 ${e.durationMs} ms \u00b7 ${e.at}"
        }
        return lines.joinToString("\n")
    }

    private fun specs(): List<Spec> {
        if (approvalReason != null) {
            return listOf(
                Spec("Allow", cOk, Color.WHITE, 0) { ApprovalGate.answer(ApprovalGate.pendingId(), true) },
                Spec("Allow all", cSurface, cOk, cOk) { ApprovalGate.answerAll() },
                Spec("Deny", cStop, Color.WHITE, 0) { ApprovalGate.answer(ApprovalGate.pendingId(), false) },
            )
        }
        return listOf(
            Spec("Stop", cSurface, cStop, cStop) {
                ActionGuard.reset()
                ApprovalGate.cancelAll()
                service.refreshBubble()
            },
            Spec("Open app", cAccent, Color.WHITE, 0) { openApp() },
        )
    }

    private fun openApp() {
        runCatching {
            service.startActivity(
                Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    }

    private fun applySize() {
        if (expanded) {
            params.width = expandedW
            params.height = Params.WRAP_CONTENT
        } else {
            params.width = collapsedSize
            params.height = collapsedSize
        }
        if (parent != null) runCatching { wm.updateViewLayout(this, params) }
    }

    private fun expand() {
        if (expanded) { invalidate(); return }
        expanded = true
        lastTouch = SystemClock.uptimeMillis()
        blocks = emptyList()
        hits = emptyList()
        applySize()
        requestLayout()
        invalidate()
    }

    private fun collapse() {
        if (!expanded) return
        expanded = false
        blocks = emptyList()
        hits = emptyList()
        applySize()
        requestLayout()
        invalidate()
    }

    private fun scheduleCollapse() {
        main.removeCallbacks(autoCollapse)
        main.postDelayed(autoCollapse, AUTO_MS)
    }

    private fun fit() {
        val w = if (expanded) expandedW else collapsedSize
        val h = if (expanded) contentHeight.coerceAtLeast(dp(60)) else collapsedSize
        val roomW = (metrics.widthPixels - w - dp(16)).coerceAtLeast(1)
        val roomH = (metrics.heightPixels - h - dp(16)).coerceAtLeast(1)
        val x = dp(8) + (fx * roomW).toInt()
        val y = dp(8) + (fy * roomH).toInt()
        if (x != params.x || y != params.y) {
            params.x = x
            params.y = y
            if (parent != null) runCatching { wm.updateViewLayout(this, params) }
        }
    }

    private fun place(dx: Float = 0f, dy: Float = 0f) {
        val w = if (expanded) expandedW else collapsedSize
        val h = if (expanded) contentHeight.coerceAtLeast(dp(60)) else collapsedSize
        val roomW = (metrics.widthPixels - w - dp(16)).coerceAtLeast(1)
        val roomH = (metrics.heightPixels - h - dp(16)).coerceAtLeast(1)
        if (dx != 0f || dy != 0f) {
            fx = (fx + dx / roomW).coerceIn(0f, 1f)
            fy = (fy + dy / roomH).coerceIn(0f, 1f)
            position.edit().putFloat("x", fx).putFloat("y", fy).apply()
        }
        params.x = dp(8) + (fx * roomW).toInt()
        params.y = dp(8) + (fy * roomH).toInt()
        if (parent != null) runCatching { wm.updateViewLayout(this, params) }
    }

    private var x0 = 0f
    private var y0 = 0f
    private var moving = false
    private val slop = ViewConfiguration.get(service).scaledTouchSlop

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x0 = event.rawX
                y0 = event.rawY
                moving = false
                lastTouch = SystemClock.uptimeMillis()
                main.removeCallbacks(autoCollapse)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - x0
                val dy = event.rawY - y0
                if (!moving && dx * dx + dy * dy > slop * slop) moving = true
                if (moving) {
                    place(dx, dy)
                    x0 = event.rawX
                    y0 = event.rawY
                }
            }
            MotionEvent.ACTION_UP -> {
                lastTouch = SystemClock.uptimeMillis()
                if (moving) {
                    moving = false
                    fx = if (fx < .5f) 0f else 1f
                    position.edit().putFloat("x", fx).apply()
                    place()
                    scheduleCollapse()
                } else tap(event.x, event.y)
            }
            MotionEvent.ACTION_CANCEL -> {
                moving = false
                scheduleCollapse()
            }
        }
        return true
    }

    private fun tap(x: Float, y: Float) {
        if (!expanded) {
            expand()
            scheduleCollapse()
            return
        }
        for (hit in hits) {
            if (hit.box.contains(x, y)) {
                hit.onTap()
                return
            }
        }
        openApp()
    }

    private fun wrap(text: String, sp: Float, color: Int, width: Int, maxLines: Int, bold: Boolean = false): StaticLayout {
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sp * scaled
            this.color = color
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, tp, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.08f)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }

    private fun maxLineWidth(layout: StaticLayout): Float {
        var w = 0f
        for (i in 0 until layout.lineCount) w = maxOf(w, layout.getLineWidth(i))
        return w
    }

    private fun buttonWidth(label: String): Float {
        txt.textSize = 12.5f * scaled
        txt.typeface = Typeface.DEFAULT_BOLD
        return txt.measureText(label) + dpf(26f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (!expanded) {
            blocks = emptyList()
            hits = emptyList()
            contentHeight = collapsedSize
            setMeasuredDimension(collapsedSize, collapsedSize)
            fit()
            return
        }
        val w = expandedW
        val pad = dpf(14f)
        val inner = w - pad * 2
        var y = pad + dpf(18f) + dpf(8f)
        val list = mutableListOf<Block>()
        val reason = approvalReason
        if (reason != null) {
            val lay = wrap("Allow \"${reason.take(80)}\"?", 13f, cInk, (inner - dpf(20f)).toInt(), 3, true)
            val bh = lay.height + dpf(16f)
            list += Block(lay, RectF(pad, y, w - pad, y + bh), tint(cStop, 0x1F), cStop, dpf(10f), dpf(8f))
            y += bh + dpf(8f)
        }
        val body = wrap(messages(), 12.5f, cInk, (inner - dpf(20f)).toInt(), 6)
        val bw = maxLineWidth(body).coerceAtMost(inner - dpf(20f)) + dpf(20f)
        val bh = body.height + dpf(16f)
        list += Block(body, RectF(pad, y, pad + bw, y + bh), 0xFFEFEFEC.toInt(), cHairline, dpf(10f), dpf(8f))
        y += bh + dpf(6f)
        blocks = list

        val hitList = mutableListOf<Hit>()
        val specs = specs()
        if (specs.isNotEmpty()) {
            y += dpf(2f)
            val btnH = dpf(34f)
            val gap = dpf(8f)
            var rx = pad
            var rowY = y
            for (spec in specs) {
                val bW = buttonWidth(spec.label)
                if (rx > pad && rx + bW > pad + inner) {
                    rx = pad
                    rowY += btnH + gap
                }
                hitList += Hit(spec.label, spec.fillColor, spec.textColor, spec.outline,
                    RectF(rx, rowY, rx + bW, rowY + btnH), spec.onTap)
                rx += bW + gap
            }
            y = rowY + btnH
        }
        hits = hitList
        contentHeight = (y + pad).toInt().coerceAtLeast(dp(60))
        setMeasuredDimension(w, contentHeight)
        fit()
    }

    override fun onDraw(canvas: Canvas) {
        if (expanded) drawExpanded(canvas) else drawCollapsed(canvas)
    }

    private fun statusColor(): Int = when {
        approvalReason != null -> cStop
        RelayClient.currentStatus != "Connected" || service.locked -> 0xFFD68A00.toInt()
        else -> cOk
    }

    private fun drawCollapsed(canvas: Canvas) {
        val s = width.toFloat()
        val cx = s / 2f
        val cy = s / 2f
        val r = s / 2f - dpf(2f)
        fill.color = cSurface
        canvas.drawCircle(cx, cy, r, fill)
        stroke.color = cHairline
        stroke.strokeWidth = dpf(1.2f)
        canvas.drawCircle(cx, cy, r, stroke)
        val bw = s * 0.48f
        val bh = s * 0.32f
        val left = cx - bw / 2f
        val top = cy - bh / 2f - s * 0.02f
        fill.color = cAccent
        canvas.drawRoundRect(left, top, left + bw, top + bh, bh * 0.34f, bh * 0.34f, fill)
        val tail = Path().apply {
            moveTo(left + bw * 0.24f, top + bh - dpf(1f))
            lineTo(left + bw * 0.18f, top + bh + s * 0.11f)
            lineTo(left + bw * 0.44f, top + bh - dpf(1f))
            close()
        }
        canvas.drawPath(tail, fill)
        fill.color = Color.WHITE
        for (i in -1..1) canvas.drawCircle(cx + i * s * 0.11f, top + bh / 2f, s * 0.032f, fill)
        fill.color = cSurface
        canvas.drawCircle(s - dpf(10f), dpf(10f), dpf(7f), fill)
        fill.color = statusColor()
        canvas.drawCircle(s - dpf(10f), dpf(10f), dpf(4.6f), fill)
    }

    private fun drawExpanded(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        fill.color = cSurface
        canvas.drawRoundRect(0f, 0f, w, h, dpf(20f), dpf(20f), fill)
        stroke.color = cHairline
        stroke.strokeWidth = dpf(1.2f)
        canvas.drawRoundRect(0f, 0f, w, h, dpf(20f), dpf(20f), stroke)
        val pad = dpf(14f)
        fill.color = statusColor()
        canvas.drawCircle(pad + dpf(5f), pad + dpf(8.5f), dpf(4f), fill)
        txt.textAlign = Paint.Align.LEFT
        txt.typeface = Typeface.DEFAULT_BOLD
        txt.textSize = 11f * scaled
        txt.color = cInk2
        canvas.drawText("PHONE MCP BRIDGE", pad + dpf(14f), pad + dpf(12f), txt)
        val tag = when {
            approvalReason != null -> "Needs your OK"
            ActionGuard.isTrusted -> "Trusted"
            else -> "Remote control"
        }
        txt.textAlign = Paint.Align.RIGHT
        txt.color = if (approvalReason != null) cStop else cInk2
        val busy = service.busy && approvalReason == null
        var tagRight = w - pad
        if (busy) {
            // Animated three-dot "working" indicator (from the MuseDive/Nix bubble status).
            val gap = dpf(4.5f)
            val dotR = dpf(2.2f)
            tagRight = w - pad - (dotR * 2 + gap) * 3 - dpf(6f)
            for (i in 0 until 3) {
                fill.color = if (i < dotPhase) cAccent else tint(cHairline, 0x80)
                canvas.drawCircle(w - pad - (2 - i) * (dotR * 2 + gap) - dotR, pad + dpf(8.2f), dotR, fill)
            }
        }
        canvas.drawText(tag, tagRight, pad + dpf(12f), txt)
        for (b in blocks) {
            fill.color = b.fill
            canvas.drawRoundRect(b.box, dpf(14f), dpf(14f), fill)
            if (b.border != 0) {
                stroke.color = b.border
                stroke.strokeWidth = dpf(1f)
                canvas.drawRoundRect(b.box, dpf(14f), dpf(14f), stroke)
            }
            canvas.save()
            canvas.translate(b.box.left + b.padX, b.box.top + b.padY)
            b.layout.draw(canvas)
            canvas.restore()
        }
        for (hit in hits) {
            val rr = hit.box
            val radius = rr.height() / 2f
            if (hit.outline != 0) {
                fill.color = cSurface
                canvas.drawRoundRect(rr, radius, radius, fill)
                stroke.color = hit.outline
                stroke.strokeWidth = dpf(1.2f)
                canvas.drawRoundRect(rr, radius, radius, stroke)
            } else {
                fill.color = hit.fillColor
                canvas.drawRoundRect(rr, radius, radius, fill)
            }
            txt.textAlign = Paint.Align.CENTER
            txt.typeface = Typeface.DEFAULT_BOLD
            txt.textSize = 12.5f * scaled
            txt.color = hit.textColor
            canvas.drawText(hit.label, rr.centerX(), rr.centerY() - (txt.descent() + txt.ascent()) / 2f, txt)
        }
    }

    private fun tint(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dpf(v: Float): Float = v * density

    private companion object { const val AUTO_MS = 8_000L }
}
