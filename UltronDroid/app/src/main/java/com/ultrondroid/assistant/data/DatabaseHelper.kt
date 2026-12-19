package com.ultrondroid.assistant.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar

data class ChatLogEntry(
    val id: Long,
    val role: String,
    val message: String,
    val timestampMillis: Long
)

data class ReminderItem(
    val id: Long,
    val title: String,
    val triggerTimeMillis: Long,
    val isDone: Boolean
)

class DatabaseHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_CHAT_LOGS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_ROLE TEXT NOT NULL,
                $COL_MESSAGE TEXT NOT NULL,
                $COL_TIMESTAMP INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_REMINDERS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TITLE TEXT NOT NULL,
                $COL_TRIGGER_TIME INTEGER NOT NULL,
                $COL_IS_DONE INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE_CHAT_LOGS")
        db.execSQL("DROP TABLE IF EXISTS $TABLE_REMINDERS")
        onCreate(db)
    }

    fun insertChatLog(role: String, message: String?, timestampMillis: Long = System.currentTimeMillis()): Long {
        val cleaned = message?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned.equals("null", ignoreCase = true)) {
            if (role.equals("ULTRON", ignoreCase = true)) {
                return insertChatLog(
                    role = role,
                    message = "Maaf, respons AI kosong. Periksa koneksi atau API Key.",
                    timestampMillis = timestampMillis
                )
            }
            return -1L
        }
        val values = ContentValues().apply {
            put(COL_ROLE, role)
            put(COL_MESSAGE, cleaned)
            put(COL_TIMESTAMP, timestampMillis)
        }
        return writableDatabase.insert(TABLE_CHAT_LOGS, null, values)
    }

    fun getRecentChatLogs(limit: Int = 30): List<ChatLogEntry> {
        val list = mutableListOf<ChatLogEntry>()
        readableDatabase.query(
            TABLE_CHAT_LOGS,
            arrayOf(COL_ID, COL_ROLE, COL_MESSAGE, COL_TIMESTAMP),
            null,
            null,
            null,
            null,
            "$COL_TIMESTAMP DESC",
            limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    ChatLogEntry(
                        id = cursor.getLong(0),
                        role = cursor.getString(1),
                        message = cursor.getString(2),
                        timestampMillis = cursor.getLong(3)
                    )
                )
            }
        }
        return list
    }

    fun clearChatLogs() {
        writableDatabase.delete(TABLE_CHAT_LOGS, null, null)
    }

    fun insertReminder(title: String, triggerTimeMillis: Long): Long {
        val values = ContentValues().apply {
            put(COL_TITLE, title)
            put(COL_TRIGGER_TIME, triggerTimeMillis)
            put(COL_IS_DONE, 0)
        }
        return writableDatabase.insert(TABLE_REMINDERS, null, values)
    }

    fun getAllReminders(includeDone: Boolean = true): List<ReminderItem> {
        val list = mutableListOf<ReminderItem>()
        val selection = if (includeDone) null else "$COL_IS_DONE = 0"
        readableDatabase.query(
            TABLE_REMINDERS,
            arrayOf(COL_ID, COL_TITLE, COL_TRIGGER_TIME, COL_IS_DONE),
            selection,
            null,
            null,
            null,
            "$COL_IS_DONE ASC, $COL_TRIGGER_TIME ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    ReminderItem(
                        id = cursor.getLong(0),
                        title = cursor.getString(1),
                        triggerTimeMillis = cursor.getLong(2),
                        isDone = cursor.getInt(3) == 1
                    )
                )
            }
        }
        return list
    }

    fun getActiveReminders(): List<ReminderItem> = getAllReminders(includeDone = false)

    fun getTodayActiveReminders(): List<ReminderItem> {
        val startCal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val endCal = Calendar.getInstance().apply {
            timeInMillis = startCal.timeInMillis
            add(Calendar.DAY_OF_YEAR, 1)
        }
        val list = mutableListOf<ReminderItem>()
        readableDatabase.query(
            TABLE_REMINDERS,
            arrayOf(COL_ID, COL_TITLE, COL_TRIGGER_TIME, COL_IS_DONE),
            "$COL_IS_DONE = 0 AND $COL_TRIGGER_TIME >= ? AND $COL_TRIGGER_TIME < ?",
            arrayOf(startCal.timeInMillis.toString(), endCal.timeInMillis.toString()),
            null,
            null,
            "$COL_TRIGGER_TIME ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    ReminderItem(
                        id = cursor.getLong(0),
                        title = cursor.getString(1),
                        triggerTimeMillis = cursor.getLong(2),
                        isDone = cursor.getInt(3) == 1
                    )
                )
            }
        }
        return list
    }

    fun getReminderById(id: Long): ReminderItem? {
        readableDatabase.query(
            TABLE_REMINDERS,
            arrayOf(COL_ID, COL_TITLE, COL_TRIGGER_TIME, COL_IS_DONE),
            "$COL_ID = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return ReminderItem(
                    id = cursor.getLong(0),
                    title = cursor.getString(1),
                    triggerTimeMillis = cursor.getLong(2),
                    isDone = cursor.getInt(3) == 1
                )
            }
        }
        return null
    }

    fun markReminderDone(id: Long, done: Boolean = true): Int {
        val values = ContentValues().apply {
            put(COL_IS_DONE, if (done) 1 else 0)
        }
        return writableDatabase.update(TABLE_REMINDERS, values, "$COL_ID = ?", arrayOf(id.toString()))
    }

    fun deleteReminder(id: Long): Int {
        return writableDatabase.delete(TABLE_REMINDERS, "$COL_ID = ?", arrayOf(id.toString()))
    }

    companion object {
        private const val DATABASE_NAME = "ultrondroid.db"
        private const val DATABASE_VERSION = 1

        private const val TABLE_CHAT_LOGS = "chat_logs"
        private const val TABLE_REMINDERS = "reminders"

        private const val COL_ID = "id"
        private const val COL_ROLE = "role"
        private const val COL_MESSAGE = "message"
        private const val COL_TIMESTAMP = "timestamp"

        private const val COL_TITLE = "title"
        private const val COL_TRIGGER_TIME = "triggerTimeMillis"
        private const val COL_IS_DONE = "isDone"
    }
}
