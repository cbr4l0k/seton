package com.seton.app.ui.calendar

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.seton.app.R
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.WeekFields

private val DayShape = RoundedCornerShape(10.dp)

/** [month] as a grid of days, each shaded by its number of notes. [counts] is null until they are known. */
@Composable
internal fun MonthDensity(
    month: YearMonth,
    counts: Map<LocalDate, Int>?,
    selected: LocalDate,
    today: LocalDate,
    onSelect: (LocalDate) -> Unit,
) {
    val firstDayOfWeek = WeekFields.of(currentLocale()).firstDayOfWeek
    // On a wide screen, stretched days would push the notes out of sight.
    Column(Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = 560.dp)) {
        WeekdayNames(firstDayOfWeek)
        weeksOf(month, firstDayOfWeek).forEach { week ->
            Row {
                week.forEach { date ->
                    Box(Modifier.weight(1f).height(48.dp)) {
                        if (date != null) {
                            // Keyed, so that a new month doesn't fade from the old one's colors.
                            key(date) {
                                Day(
                                    date,
                                    counts?.let { it[date] ?: 0 },
                                    isSelected = date == selected,
                                    isToday = date == today,
                                    onSelect = { onSelect(date) },
                                )
                            }
                        }
                    }
                }
            }
        }
        MonthSummary(counts?.values?.sum())
    }
}

@Composable
private fun WeekdayNames(firstDayOfWeek: DayOfWeek) {
    val locale = currentLocale()
    // Each day's own description already names its weekday.
    Row(Modifier.padding(bottom = 4.dp).clearAndSetSemantics {}) {
        repeat(7) {
            Text(
                firstDayOfWeek.plus(it.toLong()).getDisplayName(TextStyle.SHORT_STANDALONE, locale),
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun Day(date: LocalDate, count: Int?, isSelected: Boolean, isToday: Boolean, onSelect: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val density = Density.of(count ?: 0)
    val shade by animateColorAsState(density.color)
    val ink = when (density) {
        Density.None -> if (isSelected || isToday) colors.onSurface else colors.onSurfaceVariant
        Density.Max -> colors.onPrimary
        else -> colors.onSurface
    }
    val day = fullDate(date)
    val description = when (count) {
        null -> day
        0 -> stringResource(R.string.calendar_day, day, stringResource(R.string.calendar_no_notes))
        else -> stringResource(R.string.calendar_day, day, pluralStringResource(R.plurals.note_count, count, count))
    }
    val todayLabel = stringResource(R.string.calendar_today)
    Box(
        Modifier
            .fillMaxSize()
            .selectable(isSelected, role = Role.Button, onClick = onSelect)
            .semantics {
                contentDescription = description
                if (isToday) stateDescription = todayLabel
            }
            .padding(2.dp)
            // The gap inside the ring keeps it visible around the strongest shade.
            .then(if (isSelected) Modifier.border(2.dp, colors.onSurface, DayShape).padding(4.dp) else Modifier)
            .clip(if (isSelected) RoundedCornerShape(6.dp) else DayShape)
            .background(shade),
        Alignment.Center,
    ) {
        Text(
            "%d".format(currentLocale(), date.dayOfMonth),
            Modifier.clearAndSetSemantics {},
            color = ink,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (isToday) FontWeight.Bold else null,
        )
        if (isToday) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 4.dp)
                    .size(12.dp, 2.dp)
                    .background(ink, CircleShape)
            )
        }
    }
}

/** The month's [total] and what the shades mean. */
@Composable
private fun MonthSummary(total: Int?) {
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            when (total) {
                null -> ""
                0 -> stringResource(R.string.calendar_no_notes)
                else -> pluralStringResource(R.plurals.note_count, total, total)
            },
            style = style,
            color = color,
        )
        Spacer(Modifier.weight(1f))
        // Each day's description gives its count, which the shades only hint at.
        Row(
            Modifier.clearAndSetSemantics {},
            Arrangement.spacedBy(4.dp),
            Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.calendar_fewer), Modifier.padding(end = 4.dp), color, style = style)
            Density.entries.forEach { Box(Modifier.size(12.dp).background(it.color, RoundedCornerShape(3.dp))) }
            Text(stringResource(R.string.calendar_more), Modifier.padding(start = 4.dp), color, style = style)
        }
    }
}

private val Density.color: Color
    @Composable get() {
        val colors = MaterialTheme.colorScheme
        // Up to High, onSurface stays readable on these in both themes.
        return when (this) {
            Density.None -> colors.surfaceContainer
            Density.Low -> lerp(colors.background, colors.primary, 0.16f)
            Density.Medium -> lerp(colors.background, colors.primary, 0.32f)
            Density.High -> lerp(colors.background, colors.primary, 0.48f)
            Density.Max -> colors.primary
        }
    }
