package echo.music.iad1tya.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import echo.music.iad1tya.LocalPlayerAwareWindowInsets
import echo.music.iad1tya.R
import echo.music.iad1tya.constants.CrossfadeDurationKey
import echo.music.iad1tya.constants.CrossfadeEnabledKey
import echo.music.iad1tya.constants.CrossfadeGaplessKey
import echo.music.iad1tya.ui.component.DefaultDialog
import echo.music.iad1tya.ui.component.IconButton
import echo.music.iad1tya.ui.component.Material3SettingsGroup
import echo.music.iad1tya.ui.component.Material3SettingsItem
import echo.music.iad1tya.ui.utils.backToMain
import echo.music.iad1tya.utils.rememberPreference

/** Crossfade settings. Smart Crossmix/Automix was removed in KD Music v1.0.4. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TransitionsSettings(navController: NavController, scrollBehavior: TopAppBarScrollBehavior) {
  val scrollState = rememberScrollState()

  val (crossfadeEnabled, onCrossfadeEnabledChange) =
    rememberPreference(CrossfadeEnabledKey, defaultValue = false)
  val (crossfadeDuration, onCrossfadeDurationChange) =
    rememberPreference(CrossfadeDurationKey, defaultValue = 5f)
  val (crossfadeGapless, onCrossfadeGaplessChange) =
    rememberPreference(CrossfadeGaplessKey, defaultValue = true)
  val (crossfadeManualSkip, onCrossfadeManualSkipChange) =
    rememberPreference(echo.music.iad1tya.constants.CrossfadeManualSkipKey, defaultValue = false)
  var showBetaDialog by remember { mutableStateOf(false) }

  if (showBetaDialog) {
    DefaultDialog(
      onDismiss = { showBetaDialog = false },
      title = { Text(stringResource(R.string.crossfade_beta_title)) },
      buttons = {
        TextButton(onClick = { showBetaDialog = false }) { Text(stringResource(R.string.cancel)) }
        TextButton(
          onClick = {
            showBetaDialog = false
            onCrossfadeEnabledChange(true)
          }
        ) {
          Text(stringResource(R.string.enable))
        }
      },
    ) {
      Text(stringResource(R.string.crossfade_beta_message))
    }
  }

  Column(
    Modifier.windowInsetsPadding(
        LocalPlayerAwareWindowInsets.current.only(WindowInsetsSides.Horizontal)
      )
      .verticalScroll(scrollState)
      .padding(horizontal = 16.dp)
  ) {
    Spacer(
      Modifier.windowInsetsPadding(LocalPlayerAwareWindowInsets.current.only(WindowInsetsSides.Top))
    )
    Spacer(Modifier.height(16.dp))

    Material3SettingsGroup(
      scrollState = scrollState,
      title = stringResource(R.string.transitions_crossfade_group),
      items =
        buildList {
          add(
            Material3SettingsItem(
              icon = painterResource(R.drawable.linear_scale),
              title = { Text(stringResource(R.string.crossfade)) },
              description = { Text(stringResource(R.string.crossfade_desc)) },
              showBadge = true,
              trailingContent = {
                Switch(
                  checked = crossfadeEnabled,
                  onCheckedChange = {
                    if (!crossfadeEnabled) showBetaDialog = true else onCrossfadeEnabledChange(false)
                  },
                )
              },
              onClick = {
                if (!crossfadeEnabled) showBetaDialog = true else onCrossfadeEnabledChange(false)
              },
            )
          )
          if (crossfadeEnabled) {
            add(
              Material3SettingsItem(
                icon = painterResource(R.drawable.timer),
                title = { Text(stringResource(R.string.crossfade_duration)) },
                description = {
                  Column {
                    Text(
                      pluralStringResource(
                        R.plurals.seconds,
                        crossfadeDuration.toInt(),
                        crossfadeDuration.toInt(),
                      )
                    )
                    Slider(
                      value = crossfadeDuration,
                      onValueChange = onCrossfadeDurationChange,
                      valueRange = 1f..15f,
                      steps = 13,
                    )
                  }
                },
              )
            )
            add(
              Material3SettingsItem(
                icon = painterResource(R.drawable.album),
                title = { Text(stringResource(R.string.crossfade_gapless)) },
                description = { Text(stringResource(R.string.crossfade_gapless_desc)) },
                trailingContent = {
                  Switch(checked = crossfadeGapless, onCheckedChange = onCrossfadeGaplessChange)
                },
                onClick = { onCrossfadeGaplessChange(!crossfadeGapless) },
              )
            )
            add(
              Material3SettingsItem(
                icon = painterResource(R.drawable.skip_next),
                title = { Text(stringResource(R.string.crossfade_manual_skip)) },
                description = { Text(stringResource(R.string.crossfade_manual_skip_desc)) },
                trailingContent = {
                  Switch(checked = crossfadeManualSkip, onCheckedChange = onCrossfadeManualSkipChange)
                },
                onClick = { onCrossfadeManualSkipChange(!crossfadeManualSkip) },
              )
            )
          }
        },
    )

    Spacer(Modifier.height(16.dp))
    Spacer(
      Modifier.windowInsetsPadding(
        LocalPlayerAwareWindowInsets.current.only(WindowInsetsSides.Bottom)
      )
    )
  }

  TopAppBar(
    title = { Text(stringResource(R.string.transitions)) },
    navigationIcon = {
      IconButton(onClick = navController::navigateUp, onLongClick = navController::backToMain) {
        Icon(painterResource(R.drawable.arrow_back), contentDescription = null)
      }
    },
  )
}

