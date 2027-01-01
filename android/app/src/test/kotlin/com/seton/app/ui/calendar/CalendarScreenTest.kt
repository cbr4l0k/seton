package com.seton.app.ui.calendar

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.drawToBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.MainActivity
import com.seton.app.SetonApplication
import com.seton.app.core.ContextContent
import com.seton.app.core.LocalCoreBridge
import com.seton.app.core.SaveNoteInput
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-420dpi")
class CalendarScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication
    private val notes get() = app.container.notes
    private val today = LocalDate.now()
    private val lastMonth = YearMonth.from(today).minusMonths(1)

    @Test
    fun aNoteOpensAndBackReturnsToItsDay() {
        val day = lastMonth.atDay(12)
        add("Written that day", day.atTime(9, 0))
        add("Also that day", day.atTime(23, 59))
        add("The day after", day.plusDays(1).atStartOfDay())
        openCalendar()
        waitFor("No notes on this day")

        compose.onNodeWithContentDescription("Previous month").performClick()
        compose.waitUntilExactlyOneExists(day(day, "2 notes"), TIMEOUT)
        compose.onNode(day(day.plusDays(1), "1 note")).assertExists()
        compose.onNode(day(day.minusDays(1), "No notes")).assertExists()

        compose.onNode(day(day, "2 notes")).performClick()
        waitFor("Written that day")
        compose.onNodeWithText("Also that day").assertExists()
        compose.onNodeWithText("The day after").assertDoesNotExist()

        compose.onNodeWithText("Written that day").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Edit"), TIMEOUT)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(day(day, "2 notes") and isSelected(), TIMEOUT)
        waitFor("Written that day")
        compose.onNodeWithText(title(lastMonth)).assertExists()
    }

    @Test
    fun monthsGoBackForwardAndToToday() {
        add("Just now", LocalDateTime.now())
        openCalendar()
        waitFor("Just now")
        waitFor(title(YearMonth.from(today)))

        compose.onNodeWithContentDescription("Next month").performClick()
        waitFor(title(YearMonth.from(today).plusMonths(1)))
        repeat(2) { compose.onNodeWithContentDescription("Previous month").performClick() }
        waitFor(title(lastMonth))

        compose.waitUntilExactlyOneExists(day(lastMonth.atDay(1), "No notes"), TIMEOUT)
        compose.onNode(day(lastMonth.atDay(1), "No notes")).performClick()
        waitFor("No notes on this day")

        compose.onNodeWithText("Today").performClick()
        waitFor(title(YearMonth.from(today)))
        compose.waitUntilExactlyOneExists(day(today, "1 note") and isSelected(), TIMEOUT)
        waitFor("Just now")
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-night-420dpi")
    fun darkScreenshots() = screenshots("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-notnight-420dpi")
    fun lightScreenshots() = screenshots("light")

    /** Writes the images behind `android/docs/calendar.png`. */
    private fun screenshots(theme: String) {
        val month = YearMonth.of(2026, 12)
        val counts = listOf(
            1, 0, 2, 5, 3, 0, 0, 1, 4, 9, 2, 1, 0, 3, 6, 2, 0, 3, 1, 0, 5, 8, 4, 1, 0, 0, 2, 1, 3, 7, 1,
        )
        counts.forEachIndexed { index, count ->
            val day = month.atDay(index + 1)
            if (day != SHOWN) repeat(count) { add("Note", day.atTime(10, it)) }
        }
        add(
            "Ask the café on the corner whether they still roast on Tuesdays ☕", SHOWN.atTime(8, 12),
            ContextContent.Tag("coffee"), ContextContent.Tag("errands"),
        )
        add(
            "The choosing, not the woods.", SHOWN.atTime(13, 40),
            ContextContent.Tag("reading"),
            ContextContent.Url("https://example.org/essay", "On paths", "Two roads diverged in a yellow wood."),
        )
        add(
            "Ferry times: last boat back is 18:40 on Sundays", SHOWN.atTime(19, 5),
            ContextContent.Tag("travel"), ContextContent.Tag("lisbon"),
        )
        openCalendar()
        while (compose.onAllNodes(hasText(title(month))).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithContentDescription("Previous month").performClick()
            compose.waitForIdle()
        }
        compose.waitUntilExactlyOneExists(day(SHOWN, "3 notes"), TIMEOUT)
        compose.onNode(day(SHOWN, "3 notes")).performClick()
        waitFor("The choosing, not the woods.")
        write("day-$theme")
        compose.onNode(day(month.atDay(20), "No notes")).performClick()
        waitFor("No notes on this day")
        write("empty-$theme")
    }

    private fun add(body: String, createdAt: LocalDateTime, vararg contexts: ContextContent) = runBlocking {
        val id = notes.saveNote(SaveNoteInput(body = body, contexts = contexts.toList())).id
        SQLiteDatabase.openDatabase(
            File(app.filesDir, LocalCoreBridge.FILE_NAME).path, null, SQLiteDatabase.OPEN_READWRITE,
        ).use {
            it.execSQL(
                "UPDATE notes SET created_at = ? WHERE id = ?",
                arrayOf<Any>(createdAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), id),
            )
        }
    }

    private fun openCalendar() = compose.onNode(hasText("Calendar") and isSelectable()).performClick()

    private fun day(date: LocalDate, notes: String) =
        hasContentDescription("${date.format(FULL)}, $notes") and isSelectable()

    private fun title(month: YearMonth) = month.format(MONTH)

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text), TIMEOUT)

    private fun write(name: String) {
        val file = File("build/outputs/screenshots/calendar-$name.png")
        file.parentFile!!.mkdirs()
        compose.waitForIdle()
        val image = compose.activity.window.decorView.drawToBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        val SHOWN: LocalDate = LocalDate.of(2026, 12, 18)
        val FULL: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US)
        val MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)
    }
}
