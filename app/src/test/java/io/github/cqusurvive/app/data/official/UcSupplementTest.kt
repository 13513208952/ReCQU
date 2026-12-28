package io.github.cqusurvive.app.data.official

import java.time.DayOfWeek
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class UcSupplementTest {
    @Test fun excludesOtherTermsAndDatesAfterFebruary2027() {
        val lastDay = LocalDate.of(2027, 2, 28)
        assertTrue(UcSupplement.appliesTo("2026 年秋季学期", lastDay))
        assertFalse(UcSupplement.appliesTo("2026 年秋季学期", lastDay.plusDays(1)))
        assertFalse(UcSupplement.appliesTo("2027 年春季学期", lastDay))
    }

    @Test fun scopesByCollegeYearAndExactClass() {
        val college = UcSupplement.COLLEGE
        val me = "24机械设计制造及其自动化（中外合作办学）01"
        assertEquals("ME01", UcSupplement.classCode(college, "2024", me))
        assertEquals("EE02", UcSupplement.classCode(college, "2024", "24电气工程及其自动化（中外合作办学）02"))
        assertNull(UcSupplement.classCode(college, "2025", me))
        assertNull(UcSupplement.classCode("其他学院", "2024", me))
        assertNull(UcSupplement.classCode(college, "2024", me.dropLast(2) + "03"))
    }

    @Test fun retainsOfficialMeetingAndOnlyAddsUnoccupiedWeeks() {
        val standard = UcSupplement.merge(emptyList(), "ME01")
        val signal = standard.single { it.day == DayOfWeek.TUESDAY && it.startPeriod == 3 }
        val official = signal.copy(courseName = "教务课程", location = "正式教室", weeks = setOf(19))
        val result = UcSupplement.merge(listOf(official), "ME01")
        assertEquals(official, result.first())
        assertEquals(setOf(18, 20), result.single { it.courseName == signal.courseName && it.day == signal.day }.weeks)
        assertEquals(2, standard.count { it.location == "DS1326" && it.weeks == setOf(18) })
        assertFalse(UcSupplement.merge(emptyList(), "ME02").any { it.location == "DS1326" })
        assertEquals(listOf(official), UcSupplement.merge(listOf(official), "ME03"))
    }

    @Test fun excludesUnreliableSupplementalPolicyCourse() {
        for (group in listOf("EE01", "EE02", "ME01", "ME02")) {
            assertFalse(UcSupplement.merge(emptyList(), group).any { it.courseName == "形势与政策5" })
        }
    }
}
