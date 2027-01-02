package com.seton.app.ui

import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.seton.app.AppContainer
import com.seton.app.R
import com.seton.app.SetonApplication
import com.seton.app.ui.calendar.CalendarScreen
import com.seton.app.ui.editor.EditorScreen
import com.seton.app.ui.feed.FeedScreen
import com.seton.app.ui.search.SearchScreen
import com.seton.app.ui.settings.SettingsScreen
import com.seton.app.ui.sync.PairScreen
import com.seton.app.ui.sync.SyncScreen
import com.seton.app.ui.tags.TagsScreen

/**
 * The screens in the navigation bar. To add one, add an entry here and a
 * `composable` for its route in [SetonApp].
 */
internal enum class TopLevel(
    val route: String,
    @param:StringRes val label: Int,
    @param:DrawableRes val icon: Int,
) {
    Notes("notes", R.string.notes_title, R.drawable.ic_notes),
    Search("search", R.string.search_title, R.drawable.ic_search),
    Calendar("calendar", R.string.calendar_title, R.drawable.ic_calendar),
    Tags("tags", R.string.tags_title, R.drawable.ic_tag),
}

private const val SETTINGS = "settings"
private const val SYNC = "sync"
private const val PAIR = "pair"

/** Whether pairing opens on the details of the current server. */
internal const val EDIT_SERVER = "edit"

private const val PAIR_ROUTE = "$PAIR?$EDIT_SERVER={$EDIT_SERVER}"
private const val EDITOR = "editor"

/** Editor argument. Absent for a new note. */
internal const val NOTE_ID = "noteId"

private const val EDITOR_ROUTE = "$EDITOR?$NOTE_ID={$NOTE_ID}"

/** The tag a search opened from Tags starts with. Absent in the Search tab. */
internal const val TAG = "tag"

private const val TAGGED = "tagged"
private const val TAGGED_ROUTE = "$TAGGED?$TAG={$TAG}"

@Composable
fun SetonApp() {
    val navController = rememberNavController()
    val entry by navController.currentBackStackEntryAsState()
    val openNote = { id: String ->
        navController.navigate("$EDITOR?$NOTE_ID=$id") { launchSingleTop = true }
    }
    val current = TopLevel.entries.find { it.route == entry?.destination?.route }

    Scaffold(
        bottomBar = {
            if (current != null) {
                TopLevelBar(current) { selected ->
                    navController.navigate(selected.route) {
                        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            }
        },
        // Each screen handles the insets the bar leaves.
        contentWindowInsets = WindowInsets(0),
    ) { insets ->
        NavHost(
            navController,
            startDestination = TopLevel.Notes.route,
            modifier = Modifier.padding(insets).consumeWindowInsets(insets),
        ) {
            composable(TopLevel.Notes.route) {
                FeedScreen(
                    onNewNote = dropUnlessResumed { navController.navigate(EDITOR) },
                    onOpenNote = openNote,
                    onOpenSettings = dropUnlessResumed { navController.navigate(SETTINGS) },
                )
            }
            composable(TopLevel.Search.route) { SearchScreen(onOpenNote = openNote) }
            composable(TopLevel.Calendar.route) { CalendarScreen(onOpenNote = openNote) }
            composable(TopLevel.Tags.route) {
                TagsScreen(
                    onOpenTag = { label ->
                        navController.navigate("$TAGGED?$TAG=${Uri.encode(label)}") { launchSingleTop = true }
                    },
                )
            }
            // Apart from the Search tab, so that it keeps its own search and Back returns to the tags.
            composable(TAGGED_ROUTE, arguments = listOf(navArgument(TAG) { type = NavType.StringType })) {
                SearchScreen(
                    onOpenNote = openNote,
                    onBack = { navController.popBackStack(TAGGED_ROUTE, inclusive = true) },
                )
            }
            composable(SETTINGS) {
                SettingsScreen(
                    onClose = { navController.popBackStack(SETTINGS, inclusive = true) },
                    onPair = { navController.navigate(PAIR) { launchSingleTop = true } },
                    onOpenSync = { navController.navigate(SYNC) { launchSingleTop = true } },
                )
            }
            composable(SYNC) {
                SyncScreen(
                    onClose = { navController.popBackStack(SYNC, inclusive = true) },
                    onPair = { navController.navigate(PAIR) { launchSingleTop = true } },
                    onEditServer = { navController.navigate("$PAIR?$EDIT_SERVER=true") { launchSingleTop = true } },
                )
            }
            composable(
                PAIR_ROUTE,
                arguments = listOf(navArgument(EDIT_SERVER) {
                    type = NavType.BoolType
                    defaultValue = false
                }),
            ) {
                PairScreen(
                    onClose = { navController.popBackStack(PAIR_ROUTE, inclusive = true) },
                    // The sync screen runs the first sync. Back from it goes to Settings.
                    onPaired = { navController.navigate(SYNC) { popUpTo(SETTINGS) } },
                )
            }
            composable(
                EDITOR_ROUTE,
                arguments = listOf(navArgument(NOTE_ID) {
                    type = NavType.StringType
                    nullable = true
                }),
            ) {
                EditorScreen(
                    // Back to where the note was opened from. Naming the route makes a second call harmless.
                    onClose = { navController.popBackStack(EDITOR_ROUTE, inclusive = true) }
                )
            }
        }
    }
}

@Composable
private fun TopLevelBar(current: TopLevel, onSelect: (TopLevel) -> Unit) {
    NavigationBar {
        TopLevel.entries.forEach { destination ->
            NavigationBarItem(
                selected = destination == current,
                onClick = { onSelect(destination) },
                icon = { Icon(painterResource(destination.icon), contentDescription = null) },
                label = { Text(stringResource(destination.label)) },
            )
        }
    }
}

internal val CreationExtras.container: AppContainer
    get() = (this[APPLICATION_KEY] as SetonApplication).container
