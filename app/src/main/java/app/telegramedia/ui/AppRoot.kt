package app.telegramedia.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import app.telegramedia.feature.auth.AuthScreen
import app.telegramedia.feature.auth.AuthViewModel
import app.telegramedia.feature.auth.Brandmark
import app.telegramedia.feature.downloads.DownloadsScreen
import app.telegramedia.feature.library.LibraryScreen
import app.telegramedia.feature.sources.SourcePickerScreen
import app.telegramedia.player.PlayerScreen
import app.telegramedia.telegram.AuthState
import app.telegramedia.ui.theme.Ink
import app.telegramedia.ui.theme.Violet
import kotlinx.serialization.Serializable
import org.koin.androidx.compose.koinViewModel

@Serializable private object LibraryRoute
@Serializable private object SourcePickerRoute
@Serializable private object DownloadsRoute
@Serializable private data class PlayerRoute(
    val streamId: Int,
    val title: String,
    val resumeKey: Long,
    val sizeBytes: Long,
    /** Non-empty when playing an offline download directly from disk. */
    val localPath: String = "",
)

private enum class Gate { Splash, Auth, Authed }

@Composable
fun AppRoot() {
    val authViewModel: AuthViewModel = koinViewModel()
    val state by authViewModel.authState.collectAsStateWithLifecycle()

    // Three-way gate: `Initializing` is TDLib still starting up / decrypting its DB, NOT
    // "needs login" — routing it to AuthScreen flashed the phone-entry form on every cold
    // start before the authorized state arrived. Show a neutral splash for it instead.
    val gate = when (state) {
        is AuthState.Ready -> Gate.Authed
        is AuthState.Initializing -> Gate.Splash
        else -> Gate.Auth
    }

    Crossfade(
        targetState = gate,
        animationSpec = tween(350),
        modifier = Modifier.fillMaxSize().background(Ink),
        label = "authGate",
    ) { current ->
        when (current) {
            Gate.Authed -> AuthedApp(onLogout = { authViewModel.logOut() })
            Gate.Auth -> AuthScreen(authViewModel)
            Gate.Splash -> SplashScreen()
        }
    }
}

/** Neutral brand splash shown while TDLib initializes, before the auth state is known. */
@Composable
private fun SplashScreen() {
    Box(Modifier.fillMaxSize().background(Ink), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Brandmark()
            Spacer(Modifier.height(28.dp))
            CircularProgressIndicator(color = Violet)
        }
    }
}

@Composable
private fun AuthedApp(onLogout: () -> Unit) {
    val navController = rememberNavController()

    NavHost(navController = navController, startDestination = LibraryRoute) {
        composable<LibraryRoute> {
            LibraryScreen(
                onPlay = { item, localPath ->
                    navController.navigate(PlayerRoute(item.streamId, item.title, item.messageId, item.sizeBytes, localPath))
                },
                onEditSources = { navController.navigate(SourcePickerRoute) },
                onOpenDownloads = { navController.navigate(DownloadsRoute) },
                onLogout = onLogout,
            )
        }
        composable<SourcePickerRoute> {
            SourcePickerScreen(onDone = { navController.popBackStack() })
        }
        composable<DownloadsRoute> {
            DownloadsScreen(
                onPlay = { e ->
                    // streamId is unused for offline playback — localPath drives it.
                    navController.navigate(PlayerRoute(0, e.title, e.messageId, e.sizeBytes, e.localPath))
                },
                onBack = { navController.popBackStack() },
            )
        }
        composable<PlayerRoute> { entry ->
            val route = entry.toRoute<PlayerRoute>()
            PlayerScreen(
                streamId = route.streamId,
                title = route.title,
                resumeKey = route.resumeKey,
                sizeBytes = route.sizeBytes,
                onBack = { navController.popBackStack() },
                localPath = route.localPath,
            )
        }
    }
}
