package app.gyrolet.mpvrx.ui.browser.networkstreaming

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.database.entities.PlaybackStateEntity
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.thumbnail.ThumbnailRepository
import app.gyrolet.mpvrx.presentation.components.AppDropdownMenu
import app.gyrolet.mpvrx.presentation.components.AppDropdownMenuItem
import app.gyrolet.mpvrx.ui.icons.Icon
import app.gyrolet.mpvrx.ui.icons.Icons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private val videoExtRegex = Regex("(?i)\\.(mkv|mp4|mov|avi|webm|m4v|ts|flv|wmv)$")
private val leadingGroupRegex = Regex("^\\s*\\[[^\\]]+\\]\\s*")
private val bracketSegmentRegex = Regex("\\[([^\\]]+)\\]")
private val parenTechRegex = Regex("(?i)\\((?:[^)]*(?:1080|720|2160|480|HEVC|AVC|x26[45]|FLAC|AAC|DTS|BDRip|BluRay|10bit|Ma10p|Hi10p)[^)]*)\\)")
private val techBracketContentRegex = Regex(
  "(?i)^(?:[0-9a-f]{8}|.*(?:1080p|2160p|720p|480p|Ma10p|Hi10p|x265|x264|HEVC|AVC|FLAC|AAC|DTS|AC3|BDRip|Blu-?Ray|WEB-?DL|WEBRip|10bit|8bit|10-bit|HDR|DV|DoVi|CHS|CHT|JPN|BIG5|GB|Sub|v\\d)$|.*(?:1080p|2160p|720p|Ma10p|Hi10p|x265|x264|HEVC|FLAC|BDRip).*)$",
)
private val standaloneTechRegex = Regex("(?i)\\b(?:BDRip|Blu-?Ray|WEB-?DL|WEBRip|HEVC|AVC|FLAC|AAC|DTS|10bit|8bit|10-bit|x264|x265|Ma10p|Hi10p|\\d{3,4}[pi])\\b")

/** Clean raw release-group/codec noise from unmapped SP/extra filenames for display only. */
internal fun cleanAnimeSpecialTitle(rawName: String, seriesTitles: List<String> = emptyList()): String {
  val base = rawName.replace(videoExtRegex, "").trim()
  if (base.isBlank()) return rawName
  var cleaned = base.replace(leadingGroupRegex, "")
  cleaned = cleaned.replace(parenTechRegex, " ")
  cleaned = bracketSegmentRegex.replace(cleaned) { match ->
    val inner = match.groupValues[1].trim()
    if (inner.isBlank() || techBracketContentRegex.matches(inner)) " " else " $inner "
  }
  cleaned = cleaned.replace(standaloneTechRegex, " ")
    .replace('_', ' ')
    .replace(Regex("\\s+"), " ")
    .trim(' ', '-', '.', '·', '_')

  for (series in seriesTitles) {
    val trimmedSeries = series.trim()
    if (trimmedSeries.length >= 2 && cleaned.startsWith(trimmedSeries, ignoreCase = true)) {
      val rest = cleaned.substring(trimmedSeries.length).trim(' ', '-', '.', '·', '_', ':', '：')
      if (rest.length >= 2) {
        cleaned = rest
        break
      }
    }
  }
  return cleaned.ifBlank { base }
}

private fun formatEpisodeDuration(durationMs: Long): String {
  val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
  val hours = totalSeconds / 3600L
  val minutes = (totalSeconds % 3600L) / 60L
  val seconds = totalSeconds % 60L
  return if (hours > 0L) {
    String.format(java.util.Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
  } else {
    String.format(java.util.Locale.ROOT, "%d:%02d", minutes, seconds)
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AnimeEpisodeCard(
  file: NetworkFile,
  connection: NetworkConnection,
  displayTitle: String,
  episodeTag: String?,
  playback: PlaybackStateEntity?,
  showThumbnail: Boolean,
  showDuration: Boolean,
  watchedThreshold: Int,
  onClick: () -> Unit,
  onToggleWatched: ((Boolean) -> Unit)? = null,
  onMarkUpToHereWatched: (() -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val thumbnailRepository = koinInject<ThumbnailRepository>()
  val density = LocalDensity.current
  val thumbSizePx = with(density) { 160.dp.roundToPx() }

  val thumbnailKey = remember(file.path, file.size, file.lastModified, connection, thumbSizePx, showThumbnail) {
    if (showThumbnail) {
      thumbnailRepository.thumbnailKeyForNetworkPath(
        path = file.path,
        widthPx = thumbSizePx,
        heightPx = thumbSizePx,
        connection = connection,
        fileSize = file.size,
        lastModified = file.lastModified,
      )
    } else {
      null
    }
  }

  var thumbnail by remember(thumbnailKey) {
    mutableStateOf<Bitmap?>(
      if (showThumbnail) {
        thumbnailRepository.peekNetworkThumbnail(
          path = file.path,
          widthPx = thumbSizePx,
          heightPx = thumbSizePx,
          connection = connection,
          fileSize = file.size,
          lastModified = file.lastModified,
        )
      } else {
        null
      },
    )
  }

  LaunchedEffect(thumbnailKey) {
    if (thumbnailKey == null) return@LaunchedEffect
    thumbnailRepository.thumbnailReadyKeys.collect { key ->
      if (key == thumbnailKey) {
        thumbnail = withContext(Dispatchers.IO) {
          thumbnailRepository.getThumbnailForNetworkPath(
            path = file.path,
            widthPx = thumbSizePx,
            heightPx = thumbSizePx,
            connection = connection,
            fileSize = file.size,
            mimeType = file.mimeType,
            lastModified = file.lastModified,
          )
        }
      }
    }
  }

  LaunchedEffect(thumbnailKey, showThumbnail) {
    if (thumbnailKey == null || !showThumbnail || thumbnail != null) return@LaunchedEffect
    repeat(2) { attempt ->
      thumbnail = withContext(Dispatchers.IO) {
        thumbnailRepository.getThumbnailForNetworkPath(
          path = file.path,
          widthPx = thumbSizePx,
          heightPx = thumbSizePx,
          connection = connection,
          fileSize = file.size,
          mimeType = file.mimeType,
          lastModified = file.lastModified,
        )
      }
      if (thumbnail != null) return@LaunchedEffect
      if (attempt == 0) delay(30_000L)
    }
  }

  val positionMs = (playback?.lastPosition ?: 0).coerceAtLeast(0).toLong() * 1000L
  val durationMs = file.durationMs.takeIf { it > 0L }
    ?: playback?.let { (it.lastPosition.toLong() + it.timeRemaining).coerceAtLeast(0L) * 1000L }
    ?: 0L
  val progress = if (durationMs > 0L && positionMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else null
  val threshold = (watchedThreshold.coerceIn(50, 100)) / 100f
  val isWatched = playback?.hasBeenWatched == true || (progress != null && progress >= threshold)
  val showProgressBar = progress != null && progress > 0.01f && !isWatched

  val onSurface = MaterialTheme.colorScheme.onSurface
  val thumbShape = RoundedCornerShape(14.dp)
  var menuExpanded by remember { mutableStateOf(false) }
  val hasMenu = onToggleWatched != null || onMarkUpToHereWatched != null

  Box(modifier = modifier) {
  Column(
    modifier = Modifier
      .width(176.dp)
      .clip(RoundedCornerShape(14.dp))
      .combinedClickable(
        onClick = onClick,
        onLongClick = if (hasMenu) {
          { menuExpanded = true }
        } else {
          null
        },
      )
      .padding(bottom = 4.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .aspectRatio(16f / 9f)
        .clip(thumbShape)
        .background(onSurface.copy(alpha = 0.08f))
        .border(1.dp, onSurface.copy(alpha = 0.14f), thumbShape),
      contentAlignment = Alignment.Center,
    ) {
      val imageBitmap = remember(thumbnail) { thumbnail?.asImageBitmap() }
      if (imageBitmap != null) {
        Image(
          bitmap = imageBitmap,
          contentDescription = displayTitle,
          modifier = Modifier.fillMaxSize(),
          contentScale = ContentScale.Crop,
        )
      } else {
        Icon(
          imageVector = Icons.RoundedFilled.PlayArrow,
          contentDescription = null,
          modifier = Modifier.size(34.dp),
          tint = onSurface.copy(alpha = 0.42f),
        )
      }

      // Soft bottom scrim for duration & progress legibility; subtle veil for watched items without desaturating artwork.
      if (isWatched) {
        Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.18f)))
      }
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(44.dp)
          .align(Alignment.BottomCenter)
          .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.62f)))),
      )

      if (isWatched) {
        Box(
          modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(7.dp)
            .size(22.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.RoundedFilled.Check,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
          )
        }
      }

      if (showDuration && durationMs > 0L) {
        Surface(
          modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(end = 7.dp, bottom = if (showProgressBar) 9.dp else 7.dp),
          color = Color.Black.copy(alpha = 0.62f),
          shape = RoundedCornerShape(6.dp),
        ) {
          Text(
            text = formatEpisodeDuration(durationMs),
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            color = Color.White,
          )
        }
      }

      if (showProgressBar && progress != null) {
        Box(
          modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .height(3.5.dp)
            .background(Color.White.copy(alpha = 0.28f)),
        ) {
          Box(
            modifier = Modifier
              .fillMaxHeight()
              .fillMaxWidth(progress)
              .background(MaterialTheme.colorScheme.primary),
          )
        }
      }
    }

    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      if (!episodeTag.isNullOrBlank()) {
        Text(
          text = episodeTag,
          style = MaterialTheme.typography.labelMedium.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
          ),
          color = if (isWatched) onSurface.copy(alpha = 0.52f) else MaterialTheme.colorScheme.primary,
          maxLines = 1,
        )
      }
      Text(
        text = displayTitle,
        modifier = Modifier
          .fillMaxWidth()
          .basicMarquee(
            iterations = Int.MAX_VALUE,
            initialDelayMillis = 1200,
            velocity = 36.dp,
          ),
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
        color = if (isWatched) onSurface.copy(alpha = 0.68f) else onSurface,
        maxLines = 1,
        softWrap = false,
      )
    }
  }
  if (hasMenu) {
    val itemCount = (if (onToggleWatched != null) 1 else 0) + (if (onMarkUpToHereWatched != null) 1 else 0)
    AppDropdownMenu(
      expanded = menuExpanded,
      onDismissRequest = { menuExpanded = false },
    ) {
      var idx = 0
      onToggleWatched?.let { toggle ->
        val nextWatched = !isWatched
        AppDropdownMenuItem(
          text = {
            Text(
              stringResource(
                if (nextWatched) R.string.anime_mark_episode_watched else R.string.anime_mark_episode_unwatched,
              ),
            )
          },
          leadingIcon = {
            Icon(
              imageVector = if (nextWatched) Icons.RoundedFilled.Check else Icons.RoundedFilled.Refresh,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
          },
          index = idx++,
          itemCount = itemCount,
          onClick = {
            menuExpanded = false
            toggle(nextWatched)
          },
        )
      }
      onMarkUpToHereWatched?.let { markUpTo ->
        AppDropdownMenuItem(
          text = { Text(stringResource(R.string.anime_mark_up_to_here_watched)) },
          leadingIcon = {
            Icon(
              imageVector = Icons.RoundedFilled.CheckCircle,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
          },
          index = idx,
          itemCount = itemCount,
          onClick = {
            menuExpanded = false
            markUpTo()
          },
        )
      }
    }
  }
  }
}
