package com.seton.app.ui.calendar

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MonthGridTest {
    @Test
    fun densityStepsMatchSetonCore() {
        assertEquals(
            "None Low Medium Medium High High High High Max Max",
            (0..9).joinToString(" ") { Density.of(it).name },
        )
        assertEquals(Density.Max, Density.of(Int.MAX_VALUE))
    }

    @Test
    fun everyDayIsInItsWeekdayColumnOnce() {
        // 2000 and 2024 are leap years, 1900 and 2100 are not.
        for (year in listOf(1900, 2000, 2024, 2026, 2100)) for (month in 1..12) for (first in DayOfWeek.entries) {
            val shown = YearMonth.of(year, month)
            val weeks = weeksOf(shown, first)
            assertEquals((1..shown.lengthOfMonth()).map(shown::atDay), weeks.flatten().filterNotNull())
            weeks.forEach { week ->
                assertEquals(7, week.size)
                assertTrue(week.any { it != null })
                week.forEachIndexed { column, date ->
                    if (date != null) assertEquals(first.plus(column.toLong()), date.dayOfWeek)
                }
            }
        }
    }

    @Test
    fun februaryFollowsLeapYears() {
        fun last(year: Int) = weeksOf(YearMonth.of(year, 2), DayOfWeek.MONDAY).flatten().filterNotNull().last()
        assertEquals(LocalDate.of(2024, 2, 29), last(2024))
        assertEquals(LocalDate.of(2100, 2, 28), last(2100))
        // February 2027 starts on a Monday and fills exactly four weeks.
        assertEquals(4, weeksOf(YearMonth.of(2027, 2), DayOfWeek.MONDAY).size)
        assertEquals(5, weeksOf(YearMonth.of(2027, 2), DayOfWeek.SUNDAY).size)
    }
}
