package app.gyrolet.mpvrx.ui.browser.networkstreaming

import android.util.LruCache
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import app.gyrolet.mpvrx.presentation.components.RemoteImageLoader
import app.gyrolet.mpvrx.ui.theme.CustomThemeDefinition
import app.gyrolet.mpvrx.ui.theme.extractThemeFromWallpaper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.koin.compose.koinInject

private val coverThemes = LruCache<String, CustomThemeDefinition>(64)

@Composable
private fun animateThemeColor(target: Color): Color =
  animateColorAsState(targetValue = target, animationSpec = tween(durationMillis = 360), label = "animeThemeColor").value

@Composable
private fun animateColorScheme(target: ColorScheme): ColorScheme = target.copy(
  primary = animateThemeColor(target.primary),
  onPrimary = animateThemeColor(target.onPrimary),
  primaryContainer = animateThemeColor(target.primaryContainer),
  onPrimaryContainer = animateThemeColor(target.onPrimaryContainer),
  secondary = animateThemeColor(target.secondary),
  onSecondary = animateThemeColor(target.onSecondary),
  secondaryContainer = animateThemeColor(target.secondaryContainer),
  onSecondaryContainer = animateThemeColor(target.onSecondaryContainer),
  tertiary = animateThemeColor(target.tertiary),
  onTertiary = animateThemeColor(target.onTertiary),
  background = animateThemeColor(target.background),
  onBackground = animateThemeColor(target.onBackground),
  surface = animateThemeColor(target.surface),
  onSurface = animateThemeColor(target.onSurface),
  surfaceVariant = animateThemeColor(target.surfaceVariant),
  onSurfaceVariant = animateThemeColor(target.onSurfaceVariant),
  surfaceContainerLowest = animateThemeColor(target.surfaceContainerLowest),
  surfaceContainerLow = animateThemeColor(target.surfaceContainerLow),
  surfaceContainer = animateThemeColor(target.surfaceContainer),
  surfaceContainerHigh = animateThemeColor(target.surfaceContainerHigh),
  surfaceContainerHighest = animateThemeColor(target.surfaceContainerHighest),
  outline = animateThemeColor(target.outline),
  outlineVariant = animateThemeColor(target.outlineVariant),
)

/** Reuse the cover image cache and generate colours off the UI thread. */
@Composable
internal fun AnimeCoverTheme(cover: String?, enabled: Boolean, content: @Composable () -> Unit) {
  val context = LocalContext.current.applicationContext
  val client = koinInject<OkHttpClient>()
  var definition by remember(cover, enabled) { mutableStateOf(if (enabled && cover != null) coverThemes.get(cover) else null) }
  LaunchedEffect(cover, enabled) {
    if (enabled && !cover.isNullOrBlank() && definition == null) {
      definition = withContext(Dispatchers.IO) {
        RemoteImageLoader.load(context, client, cover)?.let { bitmap ->
          extractThemeFromWallpaper(bitmap)?.also { coverThemes.put(cover, it) }
        }
      }
    }
  }
  val base = MaterialTheme.colorScheme
  val dark = base.background.luminance() < .5f
  val targetColors = remember(definition, base, dark) {
    definition?.let { if (dark) it.darkColorScheme() else it.lightColorScheme() } ?: base
  }
  val animatedColors = animateColorScheme(targetColors)
  MaterialTheme(colorScheme = animatedColors, content = content)
}
