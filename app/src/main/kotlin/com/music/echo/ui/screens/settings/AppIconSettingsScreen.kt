package echo.music.iad1tya.ui.screens.settings

import android.app.Activity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.navigation.NavController

/**
 * KD Music ships with a single launcher icon, so the upstream icon picker was removed.
 * This stub remains only because the connector cannot delete files; nothing navigates here.
 */
@Composable
fun AppIconSettingsScreen(
  navController: NavController,
  activity: Activity,
  snackbarHostState: SnackbarHostState,
) {
  // Intentionally empty: single KD Music icon, no picker.
}
