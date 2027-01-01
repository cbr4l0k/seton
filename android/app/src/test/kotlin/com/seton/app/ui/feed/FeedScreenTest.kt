package com.seton.app.ui.feed

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.core.view.drawToBitmap
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.MainActivity
import com.seton.app.SetonApplication
import com.seton.app.core.ContextContent
import com.seton.app.core.LocalCoreBridge
import com.seton.app.core.SaveNoteInput
import java.io.File
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-420dpi")
class FeedScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication
    private val notes get() = app.container.notes

    @Before
    fun dismissAssistantCard() {
        compose.waitUntilExactlyOneExists(hasText("Not now"), TIMEOUT)
        compose.onNodeWithText("Not now").performClick()
    }

    @Test
    fun reviewingMovesANoteOutOfUnreviewed() {
        add("First")
        add("Second")
        waitForCount(2)

        openUnreviewed()
        compose.onNodeWithText("Second").performTouchInput { swipeRight() }
        waitForCount(1)
        compose.waitUntilDoesNotExist(hasText("Second"), TIMEOUT)

        compose.onNodeWithText("Undo").performClick()
        compose.waitUntilExactlyOneExists(hasText("Second"), TIMEOUT)
        waitForCount(2)

        compose.onAllNodesWithContentDescription("Mark reviewed")[0].performClick()
        waitForCount(1)
        compose.onAllNodesWithContentDescription("Mark reviewed")[0].performClick()
        compose.waitUntilExactlyOneExists(hasText("Nothing to review"), TIMEOUT)

        compose.onNodeWithText("Recent").performClick()
        compose.waitUntilExactlyOneExists(hasText("First"), TIMEOUT)
        compose.onNodeWithText("Second").assertExists()
        compose.onAllNodesWithContentDescription("Mark reviewed").assertCountEquals(0)
    }

    @Test
    fun aDeleteCanBeUndoneUntilTheScreenIsLeft() {
        add("Keep")
        compose.waitUntilExactlyOneExists(hasText("Keep"), TIMEOUT)

        compose.onNodeWithText("Keep").performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hasText("No notes yet"), TIMEOUT)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntilExactlyOneExists(hasText("Keep"), TIMEOUT)

        compose.onNodeWithText("Keep").performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hasText("Undo"), TIMEOUT)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.waitUntil(TIMEOUT) { runBlocking { notes.listRecentNotes(10) }.isEmpty() }
    }

    @Test
    fun scrollingLoadsEveryPage() {
        val total = FeedViewModel.PAGE_SIZE * 2 + 5
        repeat(total) { add("Note $it") }
        waitForCount(total)
        val list = hasScrollToNodeAction()
        for (page in 1..2) {
            compose.onNode(list).performScrollToIndex(FeedViewModel.PAGE_SIZE * page - 1)
            compose.waitUntil(TIMEOUT) {
                runCatching {
                    compose.onNode(list).performScrollToIndex(FeedViewModel.PAGE_SIZE * page)
                }.isSuccess
            }
        }
        compose.onNode(list).performScrollToNode(hasText("Note 0"))
    }

    @Test
    fun screenshots() {
        compose.waitUntilExactlyOneExists(hasText("No notes yet"), TIMEOUT)
        screenshot("feed-recent-empty")
        seed()
        compose.waitUntilExactlyOneExists(hasText("Ferry times", substring = true), TIMEOUT)
        waitForCount(3)
        screenshot("feed-recent")
        openUnreviewed()
        compose.waitUntilDoesNotExist(hasText("Ferry times", substring = true), TIMEOUT)
        screenshot("feed-unreviewed")
        repeat(3) { left ->
            compose.onAllNodesWithContentDescription("Mark reviewed")[0].performClick()
            if (left < 2) waitForCount(2 - left)
        }
        compose.waitUntilExactlyOneExists(hasText("Nothing to review"), TIMEOUT)
        compose.waitUntilExactlyOneExists(hasText("Marked reviewed"), TIMEOUT)
        screenshot("feed-unreviewed-empty")
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-night-420dpi")
    fun darkScreenshot() {
        seed()
        waitForCount(3)
        screenshot("feed-recent-dark")
    }

    private fun seed() {
        add(
            "The light in the reading room comes from the north, so nothing on the desks casts a hard shadow.",
            Duration.ofDays(20), reviewed = true, ContextContent.Image("images/room.jpg"),
        )
        add(
            "“The unit of maintenance is the habit, not the repair.”",
            Duration.ofDays(3), reviewed = true,
            ContextContent.Tag("maintenance"), ContextContent.Tag("books"),
            ContextContent.Source(quote = "The unit of maintenance", label = "Reader"),
        )
        add(
            "Bridge at 2:14, where the bass drops out and only the brushes are left",
            Duration.ofHours(26), reviewed = false,
            ContextContent.Tag("music"),
            ContextContent.Source(label = "Track", mediaArtist = "Artist", mediaPositionMs = 134_000),
        )
        add(
            "Ferry times: last boat back is 18:40 on Sundays",
            Duration.ofHours(5), reviewed = true, ContextContent.Tag("travel"),
        )
        add(
            "Compare how both papers define “forgetting” before writing the review section",
            Duration.ofMinutes(42), reviewed = false,
            ContextContent.Tag("memory"), ContextContent.Tag("spaced repetition"),
            ContextContent.Tag("papers"), ContextContent.Tag("thesis"),
            ContextContent.Url("https://example.org/paper", "Paper", "forgetting is"),
        )
        add("Ask Marta about the film scanner", Duration.ZERO, reviewed = false)
    }

    private fun add(
        body: String,
        age: Duration = Duration.ZERO,
        reviewed: Boolean = false,
        vararg contexts: ContextContent,
    ) = runBlocking {
        val note = notes.saveNote(SaveNoteInput(body = body, contexts = contexts.toList()))
        if (!age.isZero) {
            SQLiteDatabase.openDatabase(
                File(app.filesDir, LocalCoreBridge.FILE_NAME).path,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            ).use {
                it.execSQL(
                    "UPDATE notes SET created_at = created_at - ?1, updated_at = updated_at - ?1 WHERE id = ?2",
                    arrayOf<Any>(age.toMillis(), note.id),
                )
            }
        }
        if (reviewed) notes.setReviewed(note.id, true)
    }

    private fun openUnreviewed() {
        compose.onNodeWithText("Unreviewed").performClick()
    }

    private fun waitForCount(count: Int) = compose.waitUntilExactlyOneExists(
        hasContentDescription(if (count == 1) "1 note to review" else "$count notes to review"),
        TIMEOUT,
    )

    private fun screenshot(name: String) {
        val file = File("build/outputs/screenshots/$name-sdk${Build.VERSION.SDK_INT}.png")
        file.parentFile!!.mkdirs()
        compose.waitForIdle()
        val image = compose.activity.window.decorView.drawToBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
