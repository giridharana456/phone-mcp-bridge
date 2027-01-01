package com.example.phonemcp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Guards risky taps and typing (ported from MuseDive's ActionGuard): a remote tap on "Pay" or text with
 * "delete" waits for the owner's Allow on the phone. The owner can allow everything for the rest of this task.
 */
object ActionGuard {
    private val WORDS = listOf(
        "pay", "buy", "purchase", "checkout", "order", "subscribe", "transfer", "send money", "delete",
        "remove account", "uninstall", "format", "erase", "wipe",
        "支払", "購入", "注文", "削除", "送金", "解約", "退会",
        "支付", "付款", "购买", "删除", "转账", "订阅", "下单", "注销",
        "भुगतान", "खरीदें", "हटाएं", "हटाओ", "ऑर्डर", "ट्रांसफर"
    )

    @Volatile
    private var trusted = false

    val isTrusted: Boolean get() = trusted

    /** Forgets a task-wide Allow. Called on lock, disconnect, Stop and a new task. */
    fun reset() {
        trusted = false
    }

    fun trust() {
        trusted = true
    }

    fun matchedWord(text: String): String? {
        if (text.isBlank()) return null
        val lower = text.lowercase(Locale.ROOT)
        return WORDS.firstOrNull { word ->
            if (word.all { it.code < 128 }) {
                Regex("(^|[^a-z])" + Regex.escape(word) + "([^a-z]|$)").containsMatchIn(lower)
            } else {
                lower.contains(word)
            }
        }
    }

    /**
     * Returns a short human summary when this command must be confirmed by the owner, or null when it is safe.
     * Only the tapped label / typed text and the matched word are used; nothing else is shown.
     */
    fun reasonFor(action: String, rawParams: JSONObject): String? {
        return when (action) {
            "tap_element" -> {
                val label = rawParams.optString("text", "").trim()
                if (label.isEmpty()) null else matchedWord(label)?.let { "Tap \"${label.take(40)}\" ($it)" }
            }
            "type_text" -> {
                val text = rawParams.optString("text", "").trim()
                if (text.isEmpty()) null else matchedWord(text)?.let { "Type text containing \"$it\"" }
            }
            else -> null
        }
    }
}

/** Last commands run on the phone: action, outcome, duration and time only — never screen or typed text. */
object CommandTrace {
    data class Entry(val action: String, val ok: Boolean, val error: String?, val durationMs: Long, val at: String)

    private const val LIMIT = 20
    private val entries = ArrayDeque<Entry>()

    @Synchronized
    fun record(action: String, ok: Boolean, error: String?, durationMs: Long) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getDefault() }.format(Date())
        entries.addFirst(Entry(action, ok, error?.take(80), durationMs, stamp))
        while (entries.size > LIMIT) entries.removeLast()
    }

    @Synchronized
    fun recent(): List<Entry> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun stats(): JSONObject {
        val list = entries.toList()
        if (list.isEmpty()) return JSONObject().put("count", 0)
        val ok = list.count { it.ok }
        val avg = list.sumOf { it.durationMs } / list.size
        val top = list.groupingBy { it.action }.eachCount().maxByOrNull { it.value }
        return JSONObject()
            .put("count", list.size)
            .put("ok", ok)
            .put("failed", list.size - ok)
            .put("averageMs", avg)
            .put("mostUsed", top?.key ?: JSONObject.NULL)
            .put("mostUsedCount", top?.value ?: 0)
    }

    @Synchronized
    fun asJson(): JSONArray {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("action", e.action)
                    .put("ok", e.ok)
                    .put("error", e.error ?: JSONObject.NULL)
                    .put("durationMs", e.durationMs)
                    .put("at", e.at)
            )
        }
        return arr
    }
}

/** Asks the owner on the phone before a guarded action (ported from MuseDive's ApprovalGate). */
object ApprovalGate {
    const val WAIT_MS = 45_000L
    private const val CHANNEL = "approvals"
    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var nextId = 1L
    private var pending: Pending? = null

    private class Pending(val id: Long, val reason: String, val callback: (Boolean) -> Unit, val timeout: Runnable)

    val pendingReason: String?
        get() = synchronized(lock) { pending?.reason }

    fun pendingId(): Long = synchronized(lock) { pending?.id ?: -1L }

    fun initChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                val channel = NotificationChannel(CHANNEL, "Action approvals", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Asks before a guarded remote tap or typing"
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    /** Must be called on the main thread. [callback] gets true for Allow / Allow all, false for Deny, Stop, lock or timeout. */
    fun ask(context: Context, reason: String, callback: (Boolean) -> Unit) {
        if (ActionGuard.isTrusted) {
            callback(true)
            return
        }
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) {
            callback(false)
            return
        }
        val id: Long
        synchronized(lock) {
            pending?.let { finishLocked(it, false) }
            id = nextId++
            val timeout = Runnable { answer(id, false) }
            val p = Pending(id, reason, callback, timeout)
            pending = p
            handler.postDelayed(timeout, WAIT_MS)
        }
        showNotification(context, id, reason)
        PhoneControlService.instance?.refreshBubble()
    }

    private fun finishLocked(p: Pending, allow: Boolean) {
        handler.removeCallbacks(p.timeout)
        if (pending === p) pending = null
    }

    fun answer(id: Long, allow: Boolean) {
        val p = synchronized(lock) {
            val current = pending
            if (current == null || current.id != id) null else {
                finishLocked(current, allow)
                current
            }
        } ?: return
        PhoneControlService.instance?.let { ctx ->
            ctx.getSystemService(NotificationManager::class.java).cancel(id.toInt())
        }
        p.callback(allow)
        PhoneControlService.instance?.refreshBubble()
    }

    fun answerAll() {
        val p = synchronized(lock) {
            ActionGuard.trust()
            val current = pending
            if (current != null) finishLocked(current, true)
            current
        }
        if (p != null) {
            PhoneControlService.instance?.let { ctx ->
                ctx.getSystemService(NotificationManager::class.java).cancel(p.id.toInt())
            }
            p.callback(true)
        }
        PhoneControlService.instance?.refreshBubble()
    }

    fun cancelAll() {
        val p = synchronized(lock) {
            val current = pending
            if (current != null) finishLocked(current, false)
            current
        }
        if (p != null) {
            PhoneControlService.instance?.let { ctx ->
                ctx.getSystemService(NotificationManager::class.java).cancel(p.id.toInt())
            }
            p.callback(false)
        }
        PhoneControlService.instance?.refreshBubble()
    }

    private fun showNotification(context: Context, id: Long, reason: String) {
        initChannel(context)
        fun action(code: Int, extra: String, label: String, icon: Int): PendingIntent {
            val intent = Intent(context, ApprovalReceiver::class.java)
                .setAction(ACTION_APPROVAL)
                .putExtra("id", id)
                .putExtra("decision", extra)
            return PendingIntent.getBroadcast(
                context, (id * 10 + code).toInt(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ).let { pi -> pi }
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(context, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Allow remote action?")
            .setContentText(reason)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_edit, "Allow", action(0, "allow", "Allow", 0))
            .addAction(android.R.drawable.ic_menu_manage, "Allow all task", action(1, "all", "Allow all", 0))
            .addAction(android.R.drawable.ic_delete, "Deny", action(2, "deny", "Deny", 0))
            .build()
        context.getSystemService(NotificationManager::class.java).notify(id.toInt(), notification)
    }

    const val ACTION_APPROVAL = "com.example.phonemcp.APPROVAL"
}

class ApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ApprovalGate.ACTION_APPROVAL) return
        val id = intent.getLongExtra("id", -1L)
        when (intent.getStringExtra("decision")) {
            "allow" -> ApprovalGate.answer(id, true)
            "deny" -> ApprovalGate.answer(id, false)
            "all" -> ApprovalGate.answerAll()
        }
    }
}
