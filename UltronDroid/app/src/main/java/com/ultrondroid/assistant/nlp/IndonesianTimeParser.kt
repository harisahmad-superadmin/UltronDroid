package com.ultrondroid.assistant.nlp

import java.util.Calendar
import java.util.Locale
import java.util.regex.Pattern

data class ParsedReminder(
    val title: String,
    val triggerTimeMillis: Long
)

object IndonesianTimeParser {

    private val relativeMinutesPattern = Pattern.compile(
        "(?:dalam\\s+)?(\\d+)\\s+(?:menit|mnt|minutes?|mins?)(?:\\s+lagi)?",
        Pattern.CASE_INSENSITIVE
    )

    private val relativeHoursPattern = Pattern.compile(
        "(?:dalam\\s+)?(\\d+)\\s+(?:jam|hours?|hrs?)(?:\\s+lagi)?",
        Pattern.CASE_INSENSITIVE
    )

    private val absoluteTimePattern = Pattern.compile(
        "(?:(besok|tomorrow|hari\\s+ini|today)\\s+)?(?:(?:jam|pukul|at)\\s+)?(\\d{1,2})(?:[:.](\\d{2}))?(?:\\s*(pagi|siang|sore|malam|am|pm))?",
        Pattern.CASE_INSENSITIVE
    )

    fun parse(input: String, nowMillis: Long = System.currentTimeMillis()): ParsedReminder? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        var matchedFragment: String? = null
        var triggerMillis: Long? = null

        val minMatcher = relativeMinutesPattern.matcher(trimmed)
        if (minMatcher.find()) {
            val minutes = minMatcher.group(1)?.toIntOrNull() ?: 0
            if (minutes > 0) {
                cal.add(Calendar.MINUTE, minutes)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                triggerMillis = cal.timeInMillis
                matchedFragment = minMatcher.group(0)
            }
        }

        if (triggerMillis == null) {
            val hourMatcher = relativeHoursPattern.matcher(trimmed)
            if (hourMatcher.find()) {
                val hours = hourMatcher.group(1)?.toIntOrNull() ?: 0
                if (hours > 0) {
                    cal.add(Calendar.HOUR_OF_DAY, hours)
                    cal.set(Calendar.SECOND, 0)
                    cal.set(Calendar.MILLISECOND, 0)
                    triggerMillis = cal.timeInMillis
                    matchedFragment = hourMatcher.group(0)
                }
            }
        }

        if (triggerMillis == null) {
            val absMatcher = absoluteTimePattern.matcher(trimmed)
            while (absMatcher.find()) {
                val fullMatch = absMatcher.group(0).orEmpty()
                val dayToken = absMatcher.group(1)?.lowercase(Locale.ROOT)
                val rawHour = absMatcher.group(2)?.toIntOrNull() ?: continue
                val rawMinute = absMatcher.group(3)?.toIntOrNull() ?: 0
                val meridiem = absMatcher.group(4)?.lowercase(Locale.ROOT)

                val hasTimeCue = fullMatch.contains("jam", ignoreCase = true) ||
                    fullMatch.contains("pukul", ignoreCase = true) ||
                    fullMatch.contains("at", ignoreCase = true) ||
                    fullMatch.contains(":") ||
                    fullMatch.contains(".") ||
                    meridiem != null

                if (!hasTimeCue || rawHour > 23 || rawMinute > 59) continue

                var hour24 = rawHour
                when (meridiem) {
                    "pm", "sore", "malam" -> {
                        if (hour24 in 1..11) hour24 += 12
                    }
                    "siang" -> {
                        if (hour24 in 1..10) hour24 += 12
                    }
                    "am", "pagi" -> {
                        if (hour24 == 12) hour24 = 0
                    }
                }

                cal.timeInMillis = nowMillis
                if (dayToken == "besok" || dayToken == "tomorrow") {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }
                cal.set(Calendar.HOUR_OF_DAY, hour24)
                cal.set(Calendar.MINUTE, rawMinute)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)

                if (dayToken == null && cal.timeInMillis <= nowMillis) {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }

                triggerMillis = cal.timeInMillis
                matchedFragment = fullMatch
                break
            }
        }

        val finalTrigger = triggerMillis ?: return null
        val cleanedTitle = cleanTitle(trimmed, matchedFragment)
        return ParsedReminder(
            title = cleanedTitle.ifBlank { "Pengingat UltronDroid" },
            triggerTimeMillis = finalTrigger
        )
    }

    private fun cleanTitle(original: String, timeFragment: String?): String {
        var title = original
        if (!timeFragment.isNullOrBlank()) {
            title = title.replace(timeFragment, " ", ignoreCase = true)
        }
        val leadPatterns = listOf(
            "^(?:tolong\\s+)?ingatkan\\s+(?:saya|aku|gue)\\s+(?:untuk\\s+)?",
            "^(?:please\\s+)?remind\\s+me\\s+(?:to\\s+)?",
            "^(?:buat|set|pasang)\\s+(?:pengingat|alarm|reminder)\\s+(?:untuk\\s+)?",
            "^(?:untuk|to|buat|pada|di)\\s+"
        )
        leadPatterns.forEach { regex ->
            title = title.replace(Regex(regex, RegexOption.IGNORE_CASE), "")
        }
        title = title.replace(Regex("\\s+(?:besok|tomorrow|hari ini|today|nanti)\\s*$", RegexOption.IGNORE_CASE), "")
        return title.replace(Regex("\\s+"), " ").trim().trimEnd(',', '.', ';')
    }
}
