package com.seton.app.ui

import androidx.compose.runtime.Composable
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.seton.app.AppContainer
import com.seton.app.SetonApplication

private const val NOTES = "notes"
private const val EDITOR = "editor"

/** Editor argument. Absent for a new note. */
internal const val NOTE_ID = "noteId"

@Composable
fun SetonApp() {
    val navController = rememberNavController()
    NavHost(navController, startDestination = NOTES) {
        composable(NOTES) {
            NotesScreen(
                onNewNote = dropUnlessResumed { navController.navigate(EDITOR) },
                onOpenNote = { navController.navigate("$EDITOR?$NOTE_ID=$it") { launchSingleTop = true } },
            )
        }
        composable(
            "$EDITOR?$NOTE_ID={$NOTE_ID}",
            arguments = listOf(navArgument(NOTE_ID) {
                type = NavType.StringType
                nullable = true
            }),
        ) {
            EditorScreen(onClose = { navController.popBackStack(NOTES, inclusive = false) })
        }
    }
}

internal val CreationExtras.container: AppContainer
    get() = (this[APPLICATION_KEY] as SetonApplication).container
