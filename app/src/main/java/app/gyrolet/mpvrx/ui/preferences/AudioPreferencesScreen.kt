/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.ui.preferences

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.preferences.AudioChannels
import app.gyrolet.mpvrx.preferences.AudioOutput
import app.gyrolet.mpvrx.preferences.AudioPassthrough
import app.gyrolet.mpvrx.preferences.AudioPreferences
import app.gyrolet.mpvrx.preferences.preference.collectAsState
import app.gyrolet.mpvrx.ui.preferences.components.SwitchPreference
import app.gyrolet.mpvrx.ui.utils.LocalBackStack
import app.gyrolet.mpvrx.ui.utils.currentMpvConfigOverrideOptions
import app.gyrolet.mpvrx.ui.utils.popSafely
import kotlinx.serialization.Serializable
import org.koin.compose.koinInject
import app.gyrolet.mpvrx.presentation.components.AppTextField as TextField
import app.gyrolet.mpvrx.ui.preferences.components.AppListPreference as ListPreference
import app.gyrolet.mpvrx.ui.preferences.components.AppSliderPreference as SliderPreference
import app.gyrolet.mpvrx.ui.preferences.components.AppTextFieldPreference as TextFieldPreference

@Serializable
object AudioPreferencesScreen : ScrollableSettingsScreen {
  @OptIn(ExperimentalMaterial3Api::class)
  @Composable
  override fun Content() {
    val resources = LocalResources.current
    val backstack = LocalBackStack.current
    val preferences = koinInject<AudioPreferences>()
    val configOwnedOptions = currentMpvConfigOverrideOptions()

    Scaffold(
      contentWindowInsets = settingsContentWindowInsets(),
      topBar = {
        SettingsTopAppBar(
          title = stringResource(R.string.pref_audio),
          onBack = { backstack.popSafely() },
        )
      },
    ) { padding ->
      ProvideExpressivePreferenceLocals {
        val (settingsListState, settingsHighlight) =
          rememberSettingsSearchList(AudioPreferencesScreen, MaterialTheme.colorScheme.primary)
        LazyColumn(
          state = settingsListState,
          contentPadding = settingsContentPadding(),
          modifier =
            Modifier
              .fillMaxSize()
              .settingsScaffoldPadding(padding)
              .then(settingsHighlight),
        ) {
          item {
            PreferenceSectionHeader(
              position = PreferenceSectionPosition.First,
              title = stringResource(R.string.pref_section_playback),
              modifier = Modifier.settingsSearchTarget(R.string.pref_audio),
            )
          }

          item {
            PreferenceCard {
              val preferredLanguages by preferences.preferredLanguages.collectAsState()
              ExpressivePreferenceItem {
                TextFieldPreference(
                  modifier = Modifier.settingsSearchTarget(R.string.pref_preferred_languages),
                  value = preferredLanguages,
                  enabled = "alang" !in configOwnedOptions,
                  onValueChange = { preferences.preferredLanguages.set(it) },
                  textToValue = { input ->
                    input
                      .split(",")
                      .map { it.trim().lowercase() }
                      .filter { it.isNotEmpty() }
                      .joinToString(",")
                  },
                  title = { Text(stringResource(R.string.pref_preferred_languages)) },
                  summary = {
                    if (preferredLanguages.isNotBlank()) {
                      Text(
                        preferredLanguages,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                      )
                    } else {
                      Text(
                        stringResource(R.string.not_set_video_default),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                      )
                    }
                  },
                  textField = { value, onValueChange, _ ->
                    Column {
                      Text(stringResource(R.string.pref_audio_preferred_language))
                      TextField(
                        value,
                        onValueChange,
                        modifier = Modifier.fillMaxWidth(),
                      )
                    }
                  },
                )
              }

              PreferenceDivider()
              val audioPitchCorrection by preferences.audioPitchCorrection.collectAsState()
              SwitchPreference(
                modifier = Modifier.settingsSearchTarget(R.string.pref_audio_pitch_correction_title),
                value = audioPitchCorrection,
                enabled = "audio-pitch-correction" !in configOwnedOptions,
                onValueChange = { preferences.audioPitchCorrection.set(it) },
                title = { Text(stringResource(R.string.pref_audio_pitch_correction_title)) },
                summary = {
                  Text(
                    stringResource(R.string.pref_audio_pitch_correction_summary),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                },
              )

              PreferenceDivider()
              val volumeNormalization by preferences.volumeNormalization.collectAsState()
              SwitchPreference(
                modifier = Modifier.settingsSearchTarget(R.string.pref_audio_volume_normalization_title),
                value = volumeNormalization,
                enabled = "af" !in configOwnedOptions,
                onValueChange = { preferences.volumeNormalization.set(it) },
                title = { Text(stringResource(R.string.pref_audio_volume_normalization_title)) },
                summary = {
                  Text(
                    stringResource(R.string.pref_audio_volume_normalization_summary),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                },
              )

              PreferenceDivider()
              val drcEnabled by preferences.drcEnabled.collectAsState()
              SwitchPreference(
                modifier = Modifier.settingsSearchTarget(R.string.pref_audio_drc_title),
                value = drcEnabled,
                enabled = "af" !in configOwnedOptions,
                onValueChange = { preferences.drcEnabled.set(it) },
                title = { Text(stringResource(R.string.pref_audio_drc_title)) },
                summary = {
                  Text(
                    stringResource(R.string.pref_audio_drc_summary),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                },
              )

              PreferenceDivider()
              val ignoreAudioFocus by preferences.ignoreAudioFocus.collectAsState()
              SwitchPreference(
                modifier = Modifier.settingsSearchTarget(R.string.pref_ignore_audio_focus_title),
                value = ignoreAudioFocus,
                onValueChange = preferences.ignoreAudioFocus::set,
                title = { Text(stringResource(R.string.pref_ignore_audio_focus_title)) },
                summary = {
                  Text(
                    stringResource(R.string.pref_ignore_audio_focus_summary),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                },
              )

              PreferenceDivider()
              val audioChannel by preferences.audioChannels.collectAsState()
              ExpressivePreferenceItem {
                ListPreference(
                  modifier = Modifier.settingsSearchTarget(R.string.pref_audio_channels),
                  value = audioChannel,
                  onValueChange = { preferences.audioChannels.set(it) },
                  values = AudioChannels.entries,
                  enabled = setOf("audio-channels", "af").none(configOwnedOptions::contains),
                  valueToText = { AnnotatedString(resources.getString(it.title)) },
                  title = { Text(text = stringResource(id = R.string.pref_audio_channels)) },
                  summary = {
                    Text(
                      text = stringResource(audioChannel.title),
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  },
                )
              }

              PreferenceDivider()
              val volumeBoostCap by preferences.volumeBoostCap.collectAsState()
              ExpressivePreferenceItem {
                SliderPreference(
                  modifier = Modifier.settingsSearchTarget(R.string.pref_audio_volume_boost_cap),
                  value = volumeBoostCap.toFloat(),
                  enabled = "volume-max" !in configOwnedOptions,
                  onValueChange = { preferences.volumeBoostCap.set(it.toInt()) },
                  title = { Text(stringResource(R.string.pref_audio_volume_boost_cap)) },
                  valueRange = 0f..200f,
                  summary = {
                    Text(
                      if (volumeBoostCap == 0) {
                        stringResource(R.string.generic_disabled)
                      } else {
                        volumeBoostCap.toString()
                      },
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  },
                  onSliderValueChange = { preferences.volumeBoostCap.set(it.toInt()) },
                  sliderValue = volumeBoostCap.toFloat(),
                )
              }

              PreferenceDivider()
              val fastVolumeButtons by preferences.fastVolumeButtons.collectAsState()
              SwitchPreference(
                modifier = Modifier.settingsSearchTarget(R.string.pref_audio_fast_volume_buttons_title),
                value = fastVolumeButtons,
                onValueChange = preferences.fastVolumeButtons::set,
                title = { Text(stringResource(R.string.pref_audio_fast_volume_buttons_title)) },
                summary = {
                  Text(
                    stringResource(R.string.pref_audio_fast_volume_buttons_summary),
                    color = MaterialTheme.colorScheme.outline,
                  )
                },
              )

              PreferenceDivider()
              val audioOutput by preferences.audioOutput.collectAsState()
              val audioPassthrough by preferences.audioPassthrough.collectAsState()
              // Passthrough needs AudioTrack, so it overrides this choice while it's on.
              val passthroughOwnsOutput =
                audioPassthrough != AudioPassthrough.Off &&
                  "audio-spdif" !in configOwnedOptions
              ExpressivePreferenceItem {
                ListPreference(
                  modifier = Modifier.settingsSearchTarget(R.string.pref_audio_output_title),
                  value = audioOutput,
                  onValueChange = { preferences.audioOutput.set(it) },
                  values = AudioOutput.entries,
                  enabled = "ao" !in configOwnedOptions && !passthroughOwnsOutput,
                  valueToText = { AnnotatedString(resources.getString(it.titleRes)) },
                  title = { Text(stringResource(R.string.pref_audio_output_title)) },
                  summary = {
                    Text(
                      text =
                        stringResource(
                          if (passthroughOwnsOutput && "ao" !in configOwnedOptions) {
                            R.string.pref_audio_output_passthrough
                          } else {
                            audioOutput.titleRes
                          },
                        ),
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  },
                )
              }

              PreferenceDivider()
              ExpressivePreferenceItem {
                ListPreference(
                  modifier = Modifier.settingsSearchTarget(R.string.pref_audio_passthrough_title),
                  value = audioPassthrough,
                  onValueChange = { preferences.audioPassthrough.set(it) },
                  values = AudioPassthrough.entries,
                  enabled = "audio-spdif" !in configOwnedOptions,
                  valueToText = { AnnotatedString(resources.getString(it.titleRes)) },
                  title = { Text(stringResource(R.string.pref_audio_passthrough_title)) },
                  summary = {
                    Column {
                      Text(
                        text = stringResource(audioPassthrough.titleRes),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                      )
                      Text(
                        text = stringResource(R.string.pref_audio_passthrough_summary),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                      )
                    }
                  },
                )
              }
            }
          }
        }
      }
    }
  }
}
