package io.github.cqusurvive.app.data.official

import io.github.cqusurvive.app.domain.CourseMeeting
import io.github.cqusurvive.app.domain.CourseTimeSchedule
import java.time.DayOfWeek
import java.time.LocalDate

internal object UcSupplement {
    const val COLLEGE = "重庆大学-辛辛那提大学联合学院"
    const val RECORD = "/api/shunt/student/management/enrollment/student"

    fun appliesTo(termName: String, today: LocalDate): Boolean =
        termName == "2026 年秋季学期" && today < LocalDate.of(2027, 3, 1)

    fun classCode(department: String, grade: String, name: String): String? {
        if (department != COLLEGE || grade != "2024") return null
        val match = Regex("24(机械设计制造及其自动化|电气工程及其自动化)[（(]中外合作办学[）)](01|02)")
            .matchEntire(name.trim()) ?: return null
        val major = if (match.groupValues[1].startsWith("机械")) "ME" else "EE"
        return major + match.groupValues[2]
    }

    fun merge(official: List<CourseMeeting>, group: String): List<CourseMeeting> {
        val additions = buildList {
            fun slot(name: String, day: Int, first: Int, last: Int, room: String = "地点待定", endWeek: Int = 20) {
                val weekday = DayOfWeek.of(day)
                val start = requireNotNull(CourseTimeSchedule.start(first))
                val end = requireNotNull(CourseTimeSchedule.end(last))
                val weeks = (18..endWeek).filterTo(mutableSetOf()) { week ->
                    official.none { it.day == weekday && week in it.weeks && start < it.end && it.start < end }
                }
                if (weeks.isNotEmpty()) add(CourseMeeting("", name, "", room, weekday, start, end, weeks, first, last))
            }
            if (group !in setOf("ME01", "ME02", "EE01", "EE02")) return@buildList
            slot("工程概率与统计", 2, 10, 11, endWeek = 18)
            slot("工程概率与统计", 3, 8, 9)
            if (group.startsWith("ME")) {
                slot("信号、系统与控制", 2, 3, 4, "DZ216")
                slot("信号、系统与控制", 5, 8, 9, "DZ216")
                slot("流体力学", 3, 6, 7, "DZ212")
                slot("流体力学", 4, 1, 2, "DZ212", 18)
                if (group == "ME01") {
                    slot("电工电子学", 1, 5, 7, "DS1326", 18)
                    slot("电工电子学", 2, 5, 7, "DS1326", 18)
                }
            } else {
                slot("工程电磁场", 1, 1, 2, "DZ214")
                slot("工程电磁场", 3, 1, 2, "DZ214")
                slot("工程电磁场", 5, 6, 7, "DZ214", 19)
                slot("电机学", 1, 8, 9, "DZ210")
                slot("电机学", 4, 10, 11, "DZ310")
                if (group == "EE02") {
                    slot("电子技术（II）", 1, 3, 4, "DZ223")
                    slot("电子技术（II）", 4, 3, 4, "DZ221")
                }
            }
        }
        return if (additions.isEmpty()) official else official + additions
    }
}
