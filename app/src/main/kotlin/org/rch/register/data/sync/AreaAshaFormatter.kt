package org.rch.register.data.sync

import org.rch.register.domain.InputValidators

data class AreaAshaDisplay(
    val text: String,
    val isTemporary: Boolean,
)

/**
 * Maps each area UUID to all allotted active ASHA names (up to 5 ASHAs per Area),
 * supports temporary (non-app) ASHA names stored inside `AreaEntity.subCentreNotes`
 * with zero schema changes, automatically prioritizes/replaces temporary ASHAs once
 * an invited ASHA joins the Area, and provides pure-JVM capacity counters.
 */
object AreaAshaFormatter {
    private val LEADING_ASHA_PREFIX = Regex("""^(?i)asha\s+""")
    private const val TEMP_ASHA_PREFIX = "[MAATRINI_TEMP_ASHA:"
    private const val TEMP_ASHA_SUFFIX = "]"

    private fun esc(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '%' -> sb.append("%25")
                '[' -> sb.append("%5B")
                ']' -> sb.append("%5D")
                '\n' -> sb.append(' ')
                '\r' -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun unesc(raw: String): String {
        if ('%' !in raw) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                val code = raw.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    sb.append(code.toChar())
                    i += 3
                    continue
                }
            }
            sb.append(raw[i])
            i++
        }
        return sb.toString()
    }

    /**
     * Normalizes one or more comma-separated temporary ASHA names, stripping redundant
     * "ASHA " prefixes, digits, duplicates, and capping at [InputValidators.MAX_ASHAS_PER_AREA].
     */
    fun cleanTempAshaNames(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = raw.split(',')
            .mapNotNull { part ->
                val noDigits = InputValidators.filterPersonName(part.trim(), 60).trim()
                val stripped = noDigits.replace(LEADING_ASHA_PREFIX, "").trim()
                if (stripped.isEmpty() || stripped.equals("asha", ignoreCase = true)) null else stripped
            }
            .distinctBy { it.lowercase() }
            .take(InputValidators.MAX_ASHAS_PER_AREA)
        return cleaned.joinToString(", ")
    }

    /** Extracts the temporary ASHA name(s) from `AreaEntity.subCentreNotes`, or "" if none. */
    fun extractTempAsha(subCentreNotes: String?): String {
        if (subCentreNotes.isNullOrEmpty()) return ""
        val start = subCentreNotes.indexOf(TEMP_ASHA_PREFIX)
        if (start < 0) return ""
        val end = subCentreNotes.indexOf(TEMP_ASHA_SUFFIX, start + TEMP_ASHA_PREFIX.length)
        if (end <= start) return ""
        val raw = unesc(subCentreNotes.substring(start + TEMP_ASHA_PREFIX.length, end))
        return cleanTempAshaNames(raw)
    }

    /** Strips only the temporary ASHA marker while keeping any other notes intact. */
    fun stripTempAsha(subCentreNotes: String): String {
        val start = subCentreNotes.indexOf(TEMP_ASHA_PREFIX)
        if (start < 0) return subCentreNotes.trim()
        val end = subCentreNotes.indexOf(TEMP_ASHA_SUFFIX, start + TEMP_ASHA_PREFIX.length)
        return if (end > start) {
            (subCentreNotes.substring(0, start) + subCentreNotes.substring(end + 1)).trim()
        } else {
            subCentreNotes.substring(0, start).trim()
        }
    }

    /** Stores or clears a temporary ASHA name inside `AreaEntity.subCentreNotes`. */
    fun withTempAsha(subCentreNotes: String, tempAshaName: String?): String {
        val baseNotes = stripTempAsha(subCentreNotes)
        val cleaned = cleanTempAshaNames(tempAshaName)
        if (cleaned.isEmpty()) return baseNotes
        val marker = "$TEMP_ASHA_PREFIX${esc(cleaned)}$TEMP_ASHA_SUFFIX"
        return if (baseNotes.isEmpty()) marker else "$baseNotes\n$marker"
    }

    /** Formats a temporary ASHA display label (e.g. "ASHA Sunita (Temp)"). */
    fun formatTempAshaLabel(tempAshaName: String): String {
        val cleaned = cleanTempAshaNames(tempAshaName)
        return if (cleaned.isEmpty()) "" else "ASHA $cleaned (Temp)"
    }

    /**
     * Resolves which ASHA label to display for an Area:
     * 1. Invited ASHA account(s) (via invite code) ALWAYS take priority and replace temporary names.
     * 2. Otherwise, falls back to the temporary ASHA name stored on the Area (if set).
     * 3. Otherwise, returns null (caller displays "No ASHA allotted" where appropriate).
     */
    fun resolveAreaAsha(
        invitedLabel: String?,
        subCentreNotes: String?,
    ): AreaAshaDisplay? {
        val invited = invitedLabel?.trim().orEmpty()
        if (invited.isNotEmpty()) {
            return AreaAshaDisplay(text = invited, isTemporary = false)
        }
        val temp = extractTempAsha(subCentreNotes)
        if (temp.isNotEmpty()) {
            return AreaAshaDisplay(text = formatTempAshaLabel(temp), isTemporary = true)
        }
        return null
    }

    fun buildAreaAshaMap(staff: List<StaffProfile>): Map<String, String> {
        val grouped = LinkedHashMap<String, MutableList<String>>()
        for (member in staff) {
            if (member.role != StaffRole.ASHA || !member.isActive) continue
            val areaUuid = member.assignedAreaUuid?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val rawName = member.fullName.trim()
            val cleaned = when {
                rawName.equals("asha", ignoreCase = true) -> ""
                else -> rawName.replace(LEADING_ASHA_PREFIX, "").trim()
            }.ifEmpty {
                member.email.substringBefore("@").trim()
            }
            if (cleaned.isNotEmpty()) {
                grouped.getOrPut(areaUuid) { mutableListOf() }.add(cleaned)
            }
        }
        return grouped.mapValues { (_, names) ->
            "ASHA " + names
                .distinctBy { it.lowercase() }
                .take(InputValidators.MAX_ASHAS_PER_AREA)
                .joinToString(", ")
        }
    }

    fun countActiveAnms(staff: List<StaffProfile>, excludeUserId: String? = null): Int =
        staff.count {
            it.role == StaffRole.ANM &&
                it.isActive &&
                (excludeUserId == null || it.userId != excludeUserId)
        }

    fun countActiveAshasPerArea(
        staff: List<StaffProfile>,
        excludeUserId: String? = null,
    ): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        for (member in staff) {
            if (member.role != StaffRole.ASHA || !member.isActive) continue
            if (excludeUserId != null && member.userId == excludeUserId) continue
            val areaUuid = member.assignedAreaUuid?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            counts[areaUuid] = (counts[areaUuid] ?: 0) + 1
        }
        return counts
    }
}
