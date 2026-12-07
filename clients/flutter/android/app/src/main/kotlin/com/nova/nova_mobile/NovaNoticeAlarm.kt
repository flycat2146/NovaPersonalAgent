package com.nova.nova_mobile

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject

/**
 * Reminders owned by the OS alarm clock instead of this process. Firing posts
 * the notice itself, so a reminder still arrives when Android killed the app:
 * no Flutter engine, no scheduler ownership, no network.
 *
 * Dart owns the rule arithmetic and hands over absolute occurrences; nothing
 * here re-derives a calendar. The armed set is mirrored into SharedPreferences
 * so a reboot, an app update, a clock or time-zone change, or a later
 * exact-alarm grant can be repaired without Dart being awake.
 */
object NovaNoticeAlarm {
    const val EXTRA_ID = "nova_notice_id"
    private const val PREFS = "nova-notice-alarms"
    private const val KEY_ALARMS = "alarms"
    /** A rolling window never legitimately reaches this: the next wake rebuilds it. */
    private const val CEILING = 500

    private fun pending(app: Context, id: String): PendingIntent = PendingIntent.getBroadcast(
        app, id.hashCode(),
        Intent(app, NovaNoticeReceiver::class.java).setAction(id).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Android 12+ gates every exact alarm behind a user-granted permission. */
    fun exactAllowed(app: Context): Boolean = Build.VERSION.SDK_INT < 31 ||
        (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()

    /** [notif] is the schedule id used as the notification tag, so a later result replaces it. */
    fun arm(app: Context, id: String, notif: String, title: String, body: String, at: Long) {
        require(id.isNotEmpty() && notif.isNotEmpty())
        if (at <= System.currentTimeMillis()) { disarm(app, id); return }
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = pending(app, id)
        if (exactAllowed(app)) {
            // An alarm clock is exempt from Doze and shows a status-bar icon the user can see.
            alarm.setAlarmClock(AlarmManager.AlarmClockInfo(at, null), intent)
        } else {
            // Denied: still remind, just not to the minute while the device idles.
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        }
        remember(app, id, JSONObject().put("notif", notif).put("title", title).put("body", body).put("at", at))
    }

    fun disarm(app: Context, id: String) {
        (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(app, id))
        val alarms = read(app)
        alarms.remove(id)
        write(app, alarms)
    }

    /** Keeps exactly [keep], the occurrences Dart just computed: everything else is stale. */
    fun prune(app: Context, keep: List<String>) {
        val alarms = read(app)
        var removed = false
        for (id in alarms.keys().asSequence().toList()) {
            if (keep.contains(id)) continue
            (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(app, id))
            alarms.remove(id); removed = true
        }
        if (removed) write(app, alarms)
    }

    /** Boot, app update, clock or time-zone change, and a later exact-alarm grant. */
    fun rearmAll(app: Context) {
        val alarms = read(app)
        val now = System.currentTimeMillis()
        var changed = false
        for (id in alarms.keys().asSequence().toList()) {
            val entry = alarms.optJSONObject(id)
            if (entry == null || entry.optLong("at") <= now) { alarms.remove(id); changed = true; continue }
            arm(app, id, entry.optString("notif"), entry.optString("title"), entry.optString("body"), entry.optLong("at"))
        }
        if (changed) write(app, alarms)
    }

    fun entry(app: Context, id: String): JSONObject? = read(app).optJSONObject(id)

    private fun remember(app: Context, id: String, entry: JSONObject) {
        val alarms = read(app)
        if (alarms.length() >= CEILING) { write(app, JSONObject().put(id, entry)); return }
        write(app, alarms.put(id, entry))
    }

    private fun read(app: Context): JSONObject = try {
        JSONObject(app.getSharedPreferences(PREFS, 0).getString(KEY_ALARMS, "{}") ?: "{}")
    } catch (_: Exception) { JSONObject() }

    private fun write(app: Context, value: JSONObject) {
        app.getSharedPreferences(PREFS, 0).edit().putString(KEY_ALARMS, value.toString()).apply()
    }
}

/** Runs with the app dead. Posts one notice and returns; it never starts Dart. */
class NovaNoticeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(NovaNoticeAlarm.EXTRA_ID) ?: return
        val app = context.applicationContext
        val entry = NovaNoticeAlarm.entry(app, id)
        if (entry == null) {
            // An occurrence armed by an older build whose mirror is already gone.
            NovaScheduleBridge.postNotice(app, id, "Nova", "")
            return
        }
        NovaScheduleBridge.postNotice(app, id, entry.optString("title"), entry.optString("body"))
        // One shot: a delivered occurrence must not fire again after a reboot.
        NovaNoticeAlarm.disarm(app, id)
    }
}

/** The OS clears alarms on boot, app update and clock change; Dart is not awake to notice. */
class NovaBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED ->
                NovaNoticeAlarm.rearmAll(context.applicationContext)
        }
    }
}
