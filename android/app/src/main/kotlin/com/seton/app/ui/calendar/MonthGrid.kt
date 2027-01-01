package com.seton.app.ui.calendar

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

/** How strongly a day is shaded. The steps are those of `density` in seton-core. */
internal enum class Density {
    None, Low, Medium, High, Max;

    companion object {
        fun of(count: Int): Density = when {
            count <= 0 -> None
            count == 1 -> Low
            count <= 3 -> Medium
            count <= 7 -> High
            else -> Max
        }
    }
}

/** The weeks [month] touches, each seven long. Days of other months are null. */
internal fun weeksOf(month: YearMonth, firstDayOfWeek: DayOfWeek): List<List<LocalDate?>> {
    val before = (month.atDay(1).dayOfWeek.value - firstDayOfWeek.value).mod(7)
    val cells = List(before) { null } + List(month.lengthOfMonth()) { month.atDay(it + 1) }
    return cells.chunked(7) { week -> List(7) { week.getOrNull(it) } }
}
