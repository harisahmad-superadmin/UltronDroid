package com.ultrondroid.assistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ultrondroid.assistant.data.DatabaseHelper

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == "android.intent.action.QUICKBOOT_POWERON") {
            val db = DatabaseHelper(context)
            val now = System.currentTimeMillis()
            val activeReminders = db.getActiveReminders()
            activeReminders.forEach { reminder ->
                if (reminder.triggerTimeMillis > now) {
                    ReminderScheduler.schedule(
                        context = context,
                        reminderId = reminder.id,
                        title = reminder.title,
                        triggerTimeMillis = reminder.triggerTimeMillis
                    )
                } else {
                    // Trigger overdue reminder shortly after boot
                    ReminderScheduler.schedule(
                        context = context,
                        reminderId = reminder.id,
                        title = reminder.title,
                        triggerTimeMillis = now + 3000L
                    )
                }
            }
        }
    }
}
