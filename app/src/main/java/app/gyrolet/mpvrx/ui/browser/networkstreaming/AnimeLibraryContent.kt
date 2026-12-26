package app.gyrolet.mpvrx.ui.browser.networkstreaming

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gyrolet.mpvrx.preferences.preference.collectAsState
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.domain.cloud.*
import app.gyrolet.mpvrx.domain.network.*
import app.gyrolet.mpvrx.repository.*
import app.gyrolet.mpvrx.presentation.components.RemoteImage
import app.gyrolet.mpvrx.ui.browser.components.ExpressiveScrollBar
import app.gyrolet.mpvrx.ui.icons.Icon
import app.gyrolet.mpvrx.ui.icons.Icons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private enum class AnimeLibraryFilter {
  ALL,
  WATCHING,
  UNWATCHED,
  COMPLETED,
  TOP_RATED,
  UNMATCHED,
}

private data class AnimeSeriesTotals(
  val totalBytes: Long,
  val totalDurationSeconds: Long,
)

private fun formatShortRemaining(seconds: Int): String {
  val safe = seconds.coerceAtLeast(0)
  val hours = safe / 3600
  val minutes = (safe % 3600) / 60
  val secs = safe % 60
  return if (hours > 0) {
    String.format(java.util.Locale.ROOT, "%d:%02d:%02d", hours, minutes, secs)
  } else {
    String.format(java.util.Locale.ROOT, "%d:%02d", minutes, secs)
  }
}

private fun Modifier.softCardShadow(
  shape: Shape,
  isDark: Boolean,
  radius: Dp,
  yOffset: Dp,
  diffusedAlpha: Float,
  contactAlpha: Float = diffusedAlpha * 0.55f,
): Modifier = this
  .dropShadow(
    shape = shape,
    shadow = Shadow(
      radius = radius,
      color = Color.Black.copy(alpha = if (isDark) (diffusedAlpha * 2.2f).coerceAtMost(0.45f) else diffusedAlpha),
      offset = DpOffset(0.dp, yOffset),
    ),
  )
  .dropShadow(
    shape = shape,
    shadow = Shadow(
      radius = 3.dp,
      color = Color.Black.copy(alpha = if (isDark) (contactAlpha * 2f).coerceAtMost(0.28f) else contactAlpha),
      offset = DpOffset(0.dp, 1.dp),
    ),
  )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AnimeLibraryContent(
  connection: NetworkConnection,
  currentPath: String,
  searchQuery: String,
  onPlay: (NetworkFile, List<NetworkFile>) -> Unit,
  onBrowse: (NetworkFile) -> Unit,
  onRefresh: () -> Unit,
  onOpenDetails: (String, String, String) -> Unit = { _, _, _ -> },
  detailKey: String? = null,
  isRefreshing: Boolean = false,
  libraryGridState: LazyGridState? = null,
  detailListState: LazyListState? = null,
  topContentPadding: Dp = 0.dp,
  bottomContentPadding: Dp = 0.dp,
  onEditMatch: () -> Unit = {},
  onEditPoster: () -> Unit = {},
  onEditLogo: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  if (detailKey == null) {
    AnimeLibraryGridContent(
      connection = connection,
      currentPath = currentPath,
      searchQuery = searchQuery,
      onPlay = onPlay,
      onRefresh = onRefresh,
      onOpenDetails = onOpenDetails,
      isRefreshing = isRefreshing,
      libraryGridState = libraryGridState,
      topContentPadding = topContentPadding,
      bottomContentPadding = bottomContentPadding,
      modifier = modifier,
    )
  } else {
    AnimeDetailsBodyContent(
      connection = connection,
      currentPath = currentPath,
      detailKey = detailKey,
      onPlay = onPlay,
      onRefresh = onRefresh,
      isRefreshing = isRefreshing,
      detailListState = detailListState,
      topContentPadding = topContentPadding,
      modifier = modifier,
    )
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AnimeLibraryGridContent(
  connection: NetworkConnection,
  currentPath: String,
  searchQuery: String,
  onPlay: (NetworkFile, List<NetworkFile>) -> Unit,
  onRefresh: () -> Unit,
  onOpenDetails: (String, String, String) -> Unit,
  isRefreshing: Boolean,
  libraryGridState: LazyGridState?,
  topContentPadding: Dp,
  bottomContentPadding: Dp,
  modifier: Modifier = Modifier,
) {
  val context = androidx.compose.ui.platform.LocalContext.current
  val preferences = koinInject<app.gyrolet.mpvrx.preferences.BrowserPreferences>()
  val fields = preferences.animeFields
  val fullName by fields.unlimitedNameLines.collectAsState()
  val showPoster by fields.showFolderThumbnails.collectAsState()
  val centerTitles by fields.centerGridTitles.collectAsState()
  val showCount by fields.showTotalVideosChip.collectAsState()
  val showProgress by fields.showProgressBar.collectAsState()
  val showPath by fields.showFolderPath.collectAsState()
  val showTotalSize by fields.showTotalSizeChip.collectAsState()
  val showTotalDuration by fields.showTotalDurationChip.collectAsState()
  val sortType by preferences.animeSortType.collectAsState()
  val sortOrder by preferences.animeSortOrder.collectAsState()
  val cloud = koinInject<CloudMetadataRepository>()
  val anime = koinInject<AnimeRepository>()
  val library = remember(connection.id, currentPath) {
    anime.observeLibrary(connection.id, currentPath, cloud.observeLibraryData(connection.id, currentPath, videosOnly = true))
  }
  val snapshot by library.collectAsState()
  LaunchedEffect(snapshot.loaded) {
    if (snapshot.loaded) CloudTrace.event("anime.library.ready", connection.id, currentPath, "videos=${snapshot.files.size} groups=${snapshot.groups.size}")
  }
  val allFiles = snapshot.files
  val libraryGroups = snapshot.groups
  val catalog by remember(connection.id) { anime.observe(connection.id) }.collectAsState()
  val artworkIds = remember(libraryGroups, catalog.folders) {
    libraryGroups.keys.mapNotNull { catalog.folders[it]?.subjectId }.distinct().sorted()
  }
  val advanced = koinInject<app.gyrolet.mpvrx.preferences.AdvancedPreferences>()
  val artworkToken by advanced.tmdbArtworkToken.collectAsState()
  val artworkKey by advanced.tmdbArtworkApiKey.collectAsState()
  LaunchedEffect(artworkIds, artworkToken, artworkKey, showPoster) {
    if (showPoster) anime.scheduleLibraryArtwork(artworkIds)
  }
  val matchProgress by remember(connection.id) { anime.observeProgress(connection.id) }.collectAsState()
  val playbackDao = koinInject<app.gyrolet.mpvrx.database.MpvRxDatabase>().videoDataDao()
  val playback by remember(connection.id, currentPath) {
    anime.observePlayback(connection.id, currentPath, library, playbackDao)
  }.collectAsState()
  val groups = remember(libraryGroups) { libraryGroups.mapValues { it.value.files } }
  val seriesTotals = remember(libraryGroups) {
    libraryGroups.mapValues { (_, group) ->
      AnimeSeriesTotals(
        totalBytes = group.files.sumOf { it.size.coerceAtLeast(0L) },
        totalDurationSeconds = group.files.sumOf { it.durationMs.coerceAtLeast(0L) } / 1000L,
      )
    }
  }
  LaunchedEffect(connection.id, snapshot.playbackIdentities) {
    kotlinx.coroutines.delay(750)
    if (snapshot.loaded && allFiles.isNotEmpty()) anime.schedule(connection.id, allFiles)
  }

  val visible by produceState(initialValue = emptyList<Map.Entry<String, List<NetworkFile>>>(), snapshot, catalog, searchQuery, sortType, sortOrder) {
    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
      val sortItems = groups.keys.associateWith { key ->
        val subject = catalog.subjects[catalog.folders[key]?.subjectId]
        AnimeSortItem(key, subject?.title ?: libraryGroups[key]?.query ?: key, subject?.date.orEmpty(), subject?.score ?: 0.0)
      }
      if (!snapshot.loaded || !catalog.loaded) emptyList() else groups.entries.filter { (path, files) ->
        val subject = catalog.subjects[catalog.folders[path]?.subjectId]
        animeGroupMatchesQuery(path, libraryGroups[path]?.query, files, subject, searchQuery)
      }.sortedWith(Comparator { left, right ->
        compareAnimeSort(
          sortItems.getValue(left.key), sortItems.getValue(right.key),
          sortType, sortOrder.isAscending,
        )
      })
    }
  }
  // Structure work is independent of artwork/metadata updates. Never render an empty
  // asynchronous count map when this composition is recreated after a details page.
  val regularFilesByGroup = remember(libraryGroups) {
    libraryGroups.mapValues { (_, group) ->
      group.files.filter { file ->
        (file.path in group.regularPaths || animeSectionPath(group.directory, file).isEmpty()) &&
          !isAnimeExtraVideo(file) &&
          !parseAnimeFilename(file.name).special
      }.ifEmpty { group.files.filterNot(::isAnimeExtraVideo) }
        .ifEmpty { group.files }
    }
  }
  val episodeIdentities = remember(regularFilesByGroup, snapshot.playbackIdentities) {
    regularFilesByGroup.mapValues { (_, mainFiles) ->
      mainFiles.map { snapshot.playbackIdentities[it.path] }
    }
  }
  val watchedCounts = remember(episodeIdentities, playback) {
    episodeIdentities.mapValues { (_, identities) ->
      identities.count { playback[it]?.hasBeenWatched == true } to identities.size
    }
  }
  val hasPartialProgress = remember(episodeIdentities, playback) {
    episodeIdentities.mapValues { (_, identities) ->
      identities.any { (playback[it]?.lastPosition ?: 0) > 0 }
    }
  }
  val recentOrder = remember(libraryGroups, snapshot.recentPaths) {
    val rankByPath = snapshot.recentPaths.withIndex().associate { it.value to it.index }
    libraryGroups.mapValues { (_, group) ->
      group.files.minOfOrNull { rankByPath[it.path] ?: Int.MAX_VALUE } ?: Int.MAX_VALUE
    }
  }
  val retainedGridState = libraryGridState ?: rememberLazyGridState()
  var activeFilter by rememberSaveable(connection.id, currentPath) { mutableStateOf(AnimeLibraryFilter.ALL) }
  var recommendedKey by rememberSaveable(connection.id, currentPath) { mutableStateOf<String?>(null) }

  val pullRefreshState = rememberPullToRefreshState()
  PullToRefreshBox(
    isRefreshing = isRefreshing,
    onRefresh = {
      onRefresh()
      if (allFiles.isNotEmpty()) anime.schedule(connection.id, allFiles, retryUnmatched = true)
    },
    state = pullRefreshState,
    indicator = {
      PullToRefreshDefaults.Indicator(
        state = pullRefreshState,
        isRefreshing = isRefreshing,
        modifier = Modifier.align(Alignment.TopCenter).padding(top = topContentPadding),
      )
    },
    modifier = modifier.fillMaxSize(),
  ) {
  if (visible.isNotEmpty()) {
  val recommendationPool = remember(visible, catalog) {
    visible.filter { catalog.subjects[catalog.folders[it.key]?.subjectId]?.libraryCover?.isNotBlank() == true }
      .ifEmpty { visible }
  }
  LaunchedEffect(recommendationPool) {
    if (recommendationPool.isNotEmpty() && (recommendedKey == null || recommendationPool.none { it.key == recommendedKey })) {
      recommendedKey = recommendationPool.random().key
    }
  }
  val featured = recommendationPool.firstOrNull { it.key == recommendedKey } ?: recommendationPool.firstOrNull()
  val watchingEntries = remember(visible, watchedCounts, hasPartialProgress, recentOrder) {
    visible.filter { entry ->
      val (watched, total) = watchedCounts[entry.key] ?: (0 to 0)
      (watched > 0 || hasPartialProgress[entry.key] == true) && (total == 0 || watched < total)
    }.sortedBy { recentOrder[it.key] ?: Int.MAX_VALUE }
  }
  val watchingCount = watchingEntries.size
  val unmatchedCount = remember(visible, catalog) {
    visible.count { catalog.subjects[catalog.folders[it.key]?.subjectId] == null }
  }
  val filteredVisible = remember(visible, activeFilter, watchedCounts, hasPartialProgress, watchingEntries, catalog) {
    when (activeFilter) {
      AnimeLibraryFilter.ALL -> visible
      AnimeLibraryFilter.WATCHING -> watchingEntries
      AnimeLibraryFilter.UNWATCHED -> visible.filter { entry ->
        val (watched, _) = watchedCounts[entry.key] ?: (0 to 0)
        watched == 0 && hasPartialProgress[entry.key] != true
      }
      AnimeLibraryFilter.COMPLETED -> visible.filter { entry ->
        val (watched, total) = watchedCounts[entry.key] ?: (0 to 0)
        total > 0 && watched >= total
      }
      AnimeLibraryFilter.TOP_RATED -> visible.filter { entry ->
        (catalog.subjects[catalog.folders[entry.key]?.subjectId]?.score ?: 0.0) >= 7.5
      }.sortedByDescending { entry ->
        catalog.subjects[catalog.folders[entry.key]?.subjectId]?.score ?: 0.0
      }
      AnimeLibraryFilter.UNMATCHED -> visible.filter { entry ->
        catalog.subjects[catalog.folders[entry.key]?.subjectId] == null
      }
    }
  }
  val showHeroBanner = featured != null && searchQuery.isBlank()
  val showContinueWatching = searchQuery.isBlank() && activeFilter == AnimeLibraryFilter.ALL && watchingEntries.isNotEmpty()
  val scrollLabels = remember(filteredVisible, catalog, libraryGroups, featured?.key, showHeroBanner, showContinueWatching, sortType) {
    fun sortItem(key: String): AnimeSortItem {
      val subject = catalog.subjects[catalog.folders[key]?.subjectId]
      return AnimeSortItem(key, subject?.title ?: libraryGroups[key]?.query ?: key, subject?.date.orEmpty(), subject?.score ?: 0.0)
    }
    val base = animeFastScrollLabels(
      filteredVisible.map { sortItem(it.key) },
      featured?.takeIf { showHeroBanner }?.let { sortItem(it.key) },
      sortType,
    )
    val extraHeaderSlots = if (showContinueWatching) listOf("", "") else listOf("")
    if (showHeroBanner && base.isNotEmpty()) listOf(base.first()) + extraHeaderSlots + base.drop(1)
    else extraHeaderSlots + base
  }
  val ratingGold = Color(0xFFFFCA28)
  val isDarkSurface = MaterialTheme.colorScheme.surface.luminance() < 0.5f
  LazyVerticalGrid(state = retainedGridState, columns = GridCells.Adaptive(145.dp), modifier = Modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp, topContentPadding + 8.dp, 16.dp, bottomContentPadding + 96.dp),
    horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
    if (featured != null && searchQuery.isBlank()) item(key = "anime-featured", span = { GridItemSpan(maxLineSpan) }) {
      val shufflePick = {
        val candidates = recommendationPool.filter { it.key != featured.key }
        val next = candidates.randomOrNull() ?: recommendationPool.randomOrNull()
        if (next != null) recommendedKey = next.key
      }
      val heroShape = RoundedCornerShape(24.dp)
      Card(
        onClick = {
          val featuredSubject = catalog.subjects[catalog.folders[featured.key]?.subjectId]
          val featuredTitle = featuredSubject?.title ?: libraryGroups[featured.key]?.query.orEmpty()
          onOpenDetails(featured.key, libraryGroups.getValue(featured.key).directory, featuredTitle)
        },
        modifier = Modifier.softCardShadow(
          shape = heroShape,
          isDark = isDarkSurface,
          radius = 18.dp,
          yOffset = 6.dp,
          diffusedAlpha = 0.16f,
        ),
        shape = heroShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
      ) {
        AnimatedContent(
          targetState = featured,
          transitionSpec = { fadeIn(tween(280)) togetherWith fadeOut(tween(200)) },
          label = "animeRandomFeaturedCard",
        ) { picked ->
          val subject = catalog.subjects[catalog.folders[picked.key]?.subjectId]
          val featuredTitle = subject?.title ?: libraryGroups[picked.key]?.query.orEmpty()
          val coverUrl = subject?.libraryCover.orEmpty()
          val containerColor = MaterialTheme.colorScheme.surfaceContainer
          Box(Modifier.fillMaxWidth().height(256.dp)) {
            if (showPoster && coverUrl.isNotBlank()) {
              AnimeBackdrop(coverUrl, Modifier.matchParentSize().scale(1.12f))
              Box(
                Modifier.matchParentSize().background(
                  Brush.horizontalGradient(
                    0f to containerColor.copy(alpha = 0.90f),
                    0.55f to containerColor.copy(alpha = 0.68f),
                    1f to containerColor.copy(alpha = 0.28f),
                  ),
                ),
              )
            }
            Row(
              modifier = Modifier.fillMaxSize().padding(18.dp),
              horizontalArrangement = Arrangement.spacedBy(16.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
              ) {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                  Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.90f),
                  ) {
                    Row(
                      modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                      Icon(
                        Icons.RoundedFilled.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                      )
                      Text(
                        text = stringResource(R.string.anime_random_pick),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                      )
                    }
                  }
                  Text(
                    text = featuredTitle,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                  )
                  val year = subject?.date?.take(4)?.takeIf { it.isNotBlank() }
                  val score = subject?.score?.takeIf { it > 0 }
                  if (year != null || score != null) {
                    Row(
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                      if (year != null) {
                        Text(
                          year,
                          style = MaterialTheme.typography.labelMedium,
                          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.76f),
                        )
                      }
                      if (year != null && score != null) {
                        Text(
                          "·",
                          style = MaterialTheme.typography.labelMedium,
                          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.52f),
                        )
                      }
                      if (score != null) {
                        Row(
                          verticalAlignment = Alignment.CenterVertically,
                          horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                          Icon(Icons.RoundedFilled.Star, contentDescription = null, modifier = Modifier.size(14.dp), tint = ratingGold)
                          Text(
                            String.format(java.util.Locale.ROOT, "%.1f", score),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                          )
                        }
                      }
                    }
                  }
                  val summary = subject?.summary.orEmpty()
                  if (summary.isNotBlank()) {
                    Text(
                      text = summary,
                      style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                      color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                      maxLines = 3,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                }
                if (recommendationPool.size > 1) {
                  val shuffleShape = RoundedCornerShape(50)
                  Surface(
                    onClick = shufflePick,
                    modifier = Modifier.dropShadow(
                      shape = shuffleShape,
                      shadow = Shadow(
                        radius = 6.dp,
                        color = Color.Black.copy(alpha = if (isDarkSurface) 0.26f else 0.10f),
                        offset = DpOffset(0.dp, 2.dp),
                      ),
                    ),
                    shape = shuffleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.80f),
                  ) {
                    Row(
                      modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                      Icon(
                        Icons.RoundedFilled.Shuffle,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                      )
                      Text(
                        text = stringResource(R.string.anime_shuffle_pick),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                      )
                    }
                  }
                }
              }
              if (showPoster && coverUrl.isNotBlank()) {
                val heroPosterShape = RoundedCornerShape(16.dp)
                Surface(
                  modifier = Modifier.softCardShadow(
                    shape = heroPosterShape,
                    isDark = isDarkSurface,
                    radius = 14.dp,
                    yOffset = 5.dp,
                    diffusedAlpha = 0.24f,
                  ),
                  shape = heroPosterShape,
                ) {
                  RemoteImage(
                    url = coverUrl,
                    contentDescription = featuredTitle,
                    modifier = Modifier.width(126.dp).aspectRatio(2f / 3f),
                    contentScale = ContentScale.Crop,
                    fadeIn = true,
                    maxDimensionPx = 800,
                  )
                }
              }
            }
          }
        }
      }
    }
    if (showContinueWatching) item(key = "anime-continue-watching", span = { GridItemSpan(maxLineSpan) }) {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          text = stringResource(R.string.anime_continue_watching),
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
          color = MaterialTheme.colorScheme.onSurface,
        )
        LazyRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          items(watchingEntries.take(10), key = { it.key }) { (entryKey, _) ->
            val group = libraryGroups[entryKey] ?: return@items
            val binding = catalog.folders[entryKey]
            val subject = catalog.subjects[binding?.subjectId]
            val seriesTitle = subject?.title ?: group.query
            val regularFiles = regularFilesByGroup[entryKey].orEmpty()
            val resumeFile = animeResumeFile(
              regularFiles,
              snapshot.recentPaths,
              isPartial = { file -> (playback[snapshot.playbackIdentities[file.path]]?.lastPosition ?: 0) > 0 },
              isWatched = { file -> playback[snapshot.playbackIdentities[file.path]]?.hasBeenWatched == true },
            ) ?: return@items
            val resumeState = playback[snapshot.playbackIdentities[resumeFile.path]]
            val offset = group.episodeOffsets[resumeFile.path] ?: binding?.episodeOffset ?: 0
            val ep = subject?.let { animeMappedEpisode(it, resumeFile.name, offset, true) }
            val epNum = ep?.number ?: parseAnimeFilename(resumeFile.name).episode?.minus(offset)
            val epTag = epNum?.let {
              val formatted = if (it % 1.0 == 0.0) it.toInt().toString().padStart(2, '0') else it.toString()
              "EP $formatted"
            }
            val posSec = (resumeState?.lastPosition ?: 0).coerceAtLeast(0)
            val totalSec = (resumeFile.durationMs / 1000L).toInt().takeIf { it > 0 }
              ?: resumeState?.let { (it.lastPosition + it.timeRemaining).coerceAtLeast(0) } ?: 0
            val remainingSec = (totalSec - posSec).coerceAtLeast(0)
            val progress = if (totalSec > 0 && posSec > 0) (posSec.toFloat() / totalSec).coerceIn(0f, 1f) else null
            val subtitle = listOfNotNull(
              epTag,
              if (posSec > 0 && remainingSec > 0) stringResource(R.string.anime_remaining_short, formatShortRemaining(remainingSec)) else null,
            ).joinToString(" · ")
            val cardShape = RoundedCornerShape(16.dp)
            Card(
              onClick = { onOpenDetails(entryKey, group.directory, seriesTitle) },
              modifier = Modifier
                .width(262.dp)
                .softCardShadow(
                  shape = cardShape,
                  isDark = isDarkSurface,
                  radius = 10.dp,
                  yOffset = 3.dp,
                  diffusedAlpha = 0.12f,
                ),
              shape = cardShape,
              colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth().padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Box(
                  modifier = Modifier
                    .width(50.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                  val coverUrl = subject?.libraryCover.orEmpty()
                  if (showPoster && coverUrl.isNotBlank()) {
                    RemoteImage(coverUrl, seriesTitle, Modifier.fillMaxSize(), ContentScale.Crop, maxDimensionPx = 256)
                  }
                }
                Column(
                  modifier = Modifier.weight(1f),
                  verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  Text(
                    text = seriesTitle,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                  if (subtitle.isNotBlank()) {
                    Text(
                      text = subtitle,
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                  if (progress != null) {
                    LinearProgressIndicator(
                      progress = { progress },
                      modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                      gapSize = 0.dp,
                      drawStopIndicator = {},
                    )
                  }
                }
                FilledTonalIconButton(
                  onClick = { onPlay(resumeFile, regularFiles) },
                  modifier = Modifier.size(36.dp),
                ) {
                  Icon(
                    imageVector = Icons.RoundedFilled.PlayArrow,
                    contentDescription = stringResource(R.string.anime_continue),
                    modifier = Modifier.size(20.dp),
                  )
                }
              }
            }
          }
        }
      }
    }
    item(key = "anime-filters", span = { GridItemSpan(maxLineSpan) }) {
      val filters = buildList {
        add(AnimeLibraryFilter.ALL to stringResource(R.string.anime_filter_all))
        add(
          AnimeLibraryFilter.WATCHING to if (watchingCount > 0) {
            "${stringResource(R.string.anime_filter_watching)} · $watchingCount"
          } else {
            stringResource(R.string.anime_filter_watching)
          },
        )
        add(AnimeLibraryFilter.UNWATCHED to stringResource(R.string.anime_filter_unwatched))
        add(AnimeLibraryFilter.COMPLETED to stringResource(R.string.anime_filter_completed))
        add(AnimeLibraryFilter.TOP_RATED to stringResource(R.string.anime_filter_top_rated))
        if (unmatchedCount > 0 || activeFilter == AnimeLibraryFilter.UNMATCHED) {
          add(
            AnimeLibraryFilter.UNMATCHED to if (unmatchedCount > 0) {
              "${stringResource(R.string.anime_filter_unmatched)} · $unmatchedCount"
            } else {
              stringResource(R.string.anime_filter_unmatched)
            },
          )
        }
      }
      LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        items(filters, key = { it.first.name }) { (filter, label) ->
          val selected = activeFilter == filter
          FilterChip(
            selected = selected,
            onClick = { activeFilter = filter },
            label = {
              Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                  fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
              )
            },
            shape = RoundedCornerShape(50),
          )
        }
      }
    }
    if (filteredVisible.isEmpty()) item(key = "anime-filter-empty", span = { GridItemSpan(maxLineSpan) }) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Text(
          text = stringResource(R.string.anime_filter_empty),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = { activeFilter = AnimeLibraryFilter.ALL }) {
          Text(stringResource(R.string.anime_filter_show_all))
        }
      }
    }
    items(filteredVisible, key = { it.key }) { (path, files) ->
      val binding = catalog.folders[path]
      val subject = catalog.subjects[binding?.subjectId]
      val fallback = libraryGroups[path]?.query.orEmpty()
      val (watched, episodeCount) = watchedCounts[path] ?: (0 to 0)
      val showProgressOverlay = showProgress && watched > 0
      val posterShape = RoundedCornerShape(18.dp)
      Column(horizontalAlignment = if (centerTitles) Alignment.CenterHorizontally else Alignment.Start) {
        Card(
          onClick = { onOpenDetails(path, libraryGroups.getValue(path).directory, subject?.title ?: fallback) },
          modifier = Modifier.softCardShadow(
            shape = posterShape,
            isDark = isDarkSurface,
            radius = 12.dp,
            yOffset = 4.dp,
            diffusedAlpha = 0.15f,
          ),
          shape = posterShape,
        ) {
          Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            if (showPoster && subject?.libraryCover?.isNotBlank() == true) {
              RemoteImage(subject.libraryCover, subject.title, Modifier.fillMaxSize(), ContentScale.Crop, maxDimensionPx = 800)
            } else {
              Text(fallback, Modifier.align(Alignment.Center).padding(20.dp), style = MaterialTheme.typography.titleMedium)
            }
            if (subject != null && subject.score > 0) {
              Surface(
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                color = Color.Black.copy(alpha = 0.62f),
                shape = RoundedCornerShape(8.dp),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                  Icon(Icons.RoundedFilled.Star, contentDescription = null, modifier = Modifier.size(13.dp), tint = ratingGold)
                  Text(
                    String.format(java.util.Locale.ROOT, "%.1f", subject.score),
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                  )
                }
              }
            }
            if (showProgressOverlay) {
              Box(
                Modifier
                  .fillMaxWidth()
                  .height(52.dp)
                  .align(Alignment.BottomCenter)
                  .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.68f)))),
              )
              Column(
                modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                Surface(color = Color.Black.copy(alpha = 0.56f), shape = RoundedCornerShape(6.dp)) {
                  Text(
                    "$watched/$episodeCount",
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                  )
                }
                LinearProgressIndicator(
                  progress = { (watched.toFloat() / episodeCount.coerceAtLeast(1)).coerceIn(0f, 1f) },
                  modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                  color = Color.White,
                  trackColor = Color.White.copy(alpha = 0.28f),
                  gapSize = 0.dp,
                  drawStopIndicator = {},
                )
              }
            }
          }
        }
        Text(
          text = subject?.title ?: fallback,
          modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
          maxLines = if (fullName) Int.MAX_VALUE else 2,
          textAlign = if (centerTitles) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start,
          overflow = TextOverflow.Ellipsis,
        )
        val matchLabel = when {
          subject != null -> subject.date.take(4)
          matchProgress.running && matchProgress.current == path -> stringResource(R.string.anime_matching)
          binding?.query?.endsWith(" | request-failed") == true -> stringResource(R.string.anime_match_failed)
          binding?.attemptedAt != null -> stringResource(R.string.anime_no_match)
          else -> stringResource(R.string.anime_unmatched)
        }
        val subtitleLine = listOfNotNull(
          matchLabel.takeIf { it.isNotBlank() },
          if (showCount && episodeCount > 0) stringResource(R.string.anime_episode_count_short, episodeCount) else null,
        ).joinToString(" · ")
        if (subtitleLine.isNotBlank()) {
          Text(
            text = subtitleLine,
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (centerTitles) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start,
          )
        }
        if (showPath) Text(libraryGroups[path]?.directory.orEmpty(), style = MaterialTheme.typography.bodySmall,
          maxLines = if (fullName) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
        val seriesTotal = seriesTotals[path]
        val totals = buildList {
          if (showTotalSize && seriesTotal != null) {
            add(android.text.format.Formatter.formatShortFileSize(context, seriesTotal.totalBytes))
          }
          if (showTotalDuration && seriesTotal != null && seriesTotal.totalDurationSeconds > 0L) {
            val seconds = seriesTotal.totalDurationSeconds
            add(String.format(java.util.Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60))
          }
        }
        if (totals.isNotEmpty()) Text(totals.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
      }
    }
    if (visible.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
      Text(stringResource(R.string.anime_index_loading), Modifier.padding(vertical = 40.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    item(span = { GridItemSpan(maxLineSpan) }) {
      Text(stringResource(R.string.anime_attribution), style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
  if (filteredVisible.size >= 20) ExpressiveScrollBar(
    gridState = retainedGridState,
    dragLabelProvider = { index -> scrollLabels.getOrNull(index) },
    dragLabelSize = if (sortType == AnimeSortType.Year) 64.dp else 48.dp,
    modifier = Modifier.align(Alignment.CenterEnd).padding(top = topContentPadding + 8.dp, bottom = bottomContentPadding + 96.dp, end = 4.dp),
  )
  if (matchProgress.running) Surface(
    modifier = Modifier.align(Alignment.TopCenter).padding(top = topContentPadding + if (isRefreshing) 48.dp else 8.dp),
    shape = RoundedCornerShape(16.dp), tonalElevation = 3.dp,
  ) {
    Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
      Text(stringResource(R.string.anime_matching_progress, matchProgress.completed, matchProgress.total), style = MaterialTheme.typography.labelMedium)
    }
  }
  }
  if (visible.isEmpty()) Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
      .padding(start = 24.dp, top = topContentPadding + 24.dp, end = 24.dp, bottom = 24.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    val readingCache = !snapshot.loaded || (snapshot.groups.isNotEmpty() && searchQuery.isBlank())
    if (readingCache) CircularProgressIndicator(Modifier.size(24.dp))
    Text(stringResource(when {
      readingCache -> R.string.anime_cache_loading
      searchQuery.isNotBlank() -> R.string.ui_no_results_found
      else -> R.string.anime_index_loading
    }))
  }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AnimeDetailsBodyContent(
  connection: NetworkConnection,
  currentPath: String,
  detailKey: String,
  onPlay: (NetworkFile, List<NetworkFile>) -> Unit,
  onRefresh: () -> Unit,
  isRefreshing: Boolean,
  detailListState: LazyListState?,
  topContentPadding: Dp,
  modifier: Modifier = Modifier,
) {
  val preferences = koinInject<app.gyrolet.mpvrx.preferences.BrowserPreferences>()
  val fields = preferences.animeFields
  val showPoster by fields.showFolderThumbnails.collectAsState()
  val showVideoThumbnails by fields.showVideoThumbnails.collectAsState()
  val showEpisodeDuration by fields.showDurationField.collectAsState()
  val watchedThreshold by preferences.watchedThreshold.collectAsState()
  val cloud = koinInject<CloudMetadataRepository>()
  val anime = koinInject<AnimeRepository>()
  val playbackDao = koinInject<app.gyrolet.mpvrx.database.MpvRxDatabase>().videoDataDao()
  val scope = rememberCoroutineScope()
  val library = remember(connection.id, currentPath) {
    anime.observeLibrary(connection.id, currentPath, cloud.observeLibraryData(connection.id, currentPath, videosOnly = true))
  }
  val snapshot by library.collectAsState()
  val libraryGroups = snapshot.groups
  val catalog by remember(connection.id) { anime.observe(connection.id) }.collectAsState()
  val playback by remember(connection.id, currentPath) {
    anime.observePlayback(connection.id, currentPath, library, playbackDao)
  }.collectAsState()

  val detailGroup = libraryGroups.values.firstOrNull { it.key == detailKey || detailKey in it.sourceKeys }
  val detailFiles = detailGroup?.files.orEmpty()
  val detailVersions = remember(detailFiles) { detailFiles.map { Triple(it.path, it.size, it.lastModified) } }
  LaunchedEffect(connection.id, detailKey, detailVersions, showVideoThumbnails) {
    if (detailFiles.isNotEmpty()) {
      cloud.cacheMissingMetadata(connection, detailFiles,
        app.gyrolet.mpvrx.domain.cloud.MetadataRequestPriority.FOREGROUND, showVideoThumbnails)
    }
  }

  val pullRefreshState = rememberPullToRefreshState()
  PullToRefreshBox(
    isRefreshing = isRefreshing,
    onRefresh = onRefresh,
    state = pullRefreshState,
    indicator = {
      PullToRefreshDefaults.Indicator(
        state = pullRefreshState,
        isRefreshing = isRefreshing,
        modifier = Modifier.align(Alignment.TopCenter).padding(top = topContentPadding),
      )
    },
    modifier = modifier.fillMaxSize(),
  ) {
    val path = detailGroup?.key ?: detailKey
    val files = detailFiles
    val binding = catalog.folders[path]
    val subject = catalog.subjects[binding?.subjectId]
    val title = subject?.title ?: libraryGroups[path]?.query.orEmpty()
    val detailCover = subject?.detailCover.orEmpty()
    val hasCoverHero = showPoster && detailCover.isNotBlank()
    var coverRatio by remember(detailCover) { mutableFloatStateOf(2f / 3f) }
    val resolvedDetailListState = detailListState ?: rememberLazyListState()
    var summaryExpanded by remember(path) { mutableStateOf(false) }
    var summaryOverflow by remember(path, subject?.summary) { mutableStateOf(false) }
    val ratingGold = Color(0xFFFFCA28)

      LazyColumn(
        state = resolvedDetailListState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 40.dp),
      ) {
        item(key = "anime-detail-hero") {
          Column {
            if (hasCoverHero) {
              Box(Modifier.fillMaxWidth().aspectRatio(coverRatio)) {
                RemoteImage(detailCover, title, Modifier.fillMaxSize()
                  .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                  .drawWithContent {
                    drawContent()
                    drawRect(Brush.verticalGradient(0f to Color.White, .45f to Color.White, .95f to Color.Transparent),
                      blendMode = BlendMode.DstIn)
                  }, ContentScale.Fit, Alignment.TopCenter, onAspectRatio = { coverRatio = it })
                AnimeDetailsTitle(title, subject?.displayLogo.orEmpty(), showPoster,
                  Modifier.align(Alignment.BottomCenter).padding(horizontal = 24.dp, vertical = 16.dp))
              }
            }
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .then(if (!hasCoverHero) Modifier.statusBarsPadding().padding(top = 64.dp) else Modifier)
                .padding(horizontal = 24.dp, vertical = 16.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              if (!hasCoverHero) AnimeDetailsTitle(title, "", false)
              val titleKeys = remember(subject, title) {
                listOfNotNull(title, subject?.title, subject?.name, subject?.chineseName)
                  .map(::animeNameKey)
                  .filter { it.isNotBlank() }
                  .toSet()
              }
              val filteredTags = remember(subject?.tags, titleKeys) {
                subject?.tags.orEmpty()
                  .filter { tag -> tag.isNotBlank() && animeNameKey(tag) !in titleKeys }
                  .distinct()
                  .take(3)
              }
              val year = subject?.date?.take(4)?.takeIf { it.isNotBlank() }
              val score = subject?.score?.takeIf { it > 0 }
              val mutedText = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
              if (year != null || score != null || filteredTags.isNotEmpty()) {
                FlowRow(
                  modifier = Modifier.fillMaxWidth().padding(top = if (hasCoverHero) 4.dp else 12.dp),
                  horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                  verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                ) {
                  var hasPrev = false
                  if (year != null) {
                    Text(year, style = MaterialTheme.typography.bodyMedium, color = mutedText)
                    hasPrev = true
                  }
                  if (score != null) {
                    if (hasPrev) Text("·", style = MaterialTheme.typography.bodyMedium, color = mutedText)
                    Row(
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                      Icon(Icons.RoundedFilled.Star, contentDescription = null, modifier = Modifier.size(16.dp), tint = ratingGold)
                      Text(
                        String.format(java.util.Locale.ROOT, "%.1f", score),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                      )
                    }
                    hasPrev = true
                  }
                  filteredTags.forEach { tag ->
                    if (hasPrev) Text("·", style = MaterialTheme.typography.bodyMedium, color = mutedText)
                    Text(tag, style = MaterialTheme.typography.bodyMedium, color = mutedText)
                    hasPrev = true
                  }
                }
              }
            }
          }
        }

        item(key = "anime-detail-actions") {
          val directory = libraryGroups[path]?.directory ?: currentPath
          val regularFiles = files.filter { (it.path in libraryGroups[path]?.regularPaths.orEmpty() || animeSectionPath(directory, it).isEmpty()) && !parseAnimeFilename(it.name).special }.ifEmpty { files }
          val resume = app.gyrolet.mpvrx.domain.cloud.animeResumeFile(
            regularFiles, snapshot.recentPaths,
            isPartial = { file -> playback[app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connection.id, file.path)]?.lastPosition?.let { it > 0 } == true },
            isWatched = { file -> playback[app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connection.id, file.path)]?.hasBeenWatched == true },
          )
          resume?.let { file ->
            val partial = playback[app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connection.id, file.path)]?.lastPosition?.let { it > 0 } == true
            val anyWatched = regularFiles.any { playback[app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connection.id, it.path)]?.hasBeenWatched == true }
            val parsed = remember(file.name) { parseAnimeFilename(file.name) }
            val offset = libraryGroups[path]?.episodeOffsets?.get(file.path) ?: binding?.episodeOffset ?: 0
            val ep = subject?.let { animeMappedEpisode(it, file.name, offset, true) }
            val epNum = ep?.number ?: parsed.episode?.minus(offset)
            val epTag = epNum?.let {
              val formatted = if (it % 1.0 == 0.0) it.toInt().toString().padStart(2, '0') else it.toString()
              "EP $formatted"
            }
            val baseLabel = stringResource(if (partial || anyWatched) R.string.anime_continue else R.string.anime_play)
            val ctaLabel = if (epTag != null) "$baseLabel · $epTag" else baseLabel
            Button(
              onClick = { onPlay(file, regularFiles) },
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 4.dp)
                .heightIn(min = 50.dp),
              shape = RoundedCornerShape(25.dp),
            ) {
              Icon(Icons.RoundedFilled.PlayArrow, contentDescription = null, modifier = Modifier.size(22.dp))
              Spacer(Modifier.width(8.dp))
              Text(ctaLabel, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
            }
          }
          subject?.summary?.takeIf { it.isNotBlank() }?.let { summary ->
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 14.dp)
                .animateContentSize(),
            ) {
              Text(
                text = summary,
                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.86f),
                maxLines = if (summaryExpanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout -> if (!summaryExpanded) summaryOverflow = layout.hasVisualOverflow },
                modifier = if (summaryOverflow || summaryExpanded) {
                  Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { summaryExpanded = !summaryExpanded }
                } else {
                  Modifier.fillMaxWidth()
                },
              )
              if (summaryOverflow || summaryExpanded) {
                Row(
                  modifier = Modifier
                    .align(Alignment.End)
                    .padding(top = 6.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { summaryExpanded = !summaryExpanded }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                  Text(
                    text = stringResource(if (summaryExpanded) R.string.anime_synopsis_collapse else R.string.anime_synopsis_expand),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                  )
                  Icon(
                    imageVector = if (summaryExpanded) Icons.RoundedFilled.ExpandLess else Icons.RoundedFilled.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                  )
                }
              }
            }
          }
        }
        val directory = libraryGroups[path]?.directory ?: currentPath
        val sections = files.groupBy { animeSectionPath(directory, it) }.toSortedMap()
        val seriesTitles = listOfNotNull(subject?.title, subject?.name, subject?.chineseName, libraryGroups[path]?.query)
          .filter { it.isNotBlank() }
          .distinct()
        sections.forEach { (section, sectionFiles) ->
          item(key = "section:$section") {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 10.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                text = if (section.isEmpty()) stringResource(R.string.anime_regular_episodes) else section.replace("/", " / "),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = sectionFiles.size.toString(),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.56f),
              )
            }
          }
          // Episodes scroll sideways: a long series is swiped through in one strip instead of
          // pushing everything below it down the page.
          item(key = "section-row:$section") {
            LazyRow(
              modifier = Modifier.fillMaxWidth(),
              contentPadding = PaddingValues(horizontal = 24.dp),
              horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
              items(sectionFiles, key = { it.path }) { file ->
                val parsed = remember(file.name) { parseAnimeFilename(file.name) }
                val offset = libraryGroups[path]?.episodeOffsets?.get(file.path) ?: binding?.episodeOffset ?: 0
                val isRegular = section.isEmpty() || file.path in libraryGroups[path]?.regularPaths.orEmpty()
                val episode = subject?.let { animeMappedEpisode(it, file.name, offset, isRegular) }
                val number = episode?.number ?: parsed.episode?.minus(offset)
                val formattedNumber = number?.let {
                  if (it % 1.0 == 0.0) it.toInt().toString().padStart(2, '0') else it.toString()
                }
                val episodeTag = formattedNumber?.takeIf { episode != null || section.isEmpty() }?.let { num ->
                  if (section.isEmpty() && !parsed.special) "EP $num" else "SP $num"
                }
                val mappedTitle = episode?.title?.takeIf { it.isNotBlank() }
                  ?: subject?.takeIf { episode != null && it.episodes.count { row -> row.type == episode.type } == 1 }?.title
                val displayTitle = mappedTitle ?: remember(file.name, seriesTitles) {
                  cleanAnimeSpecialTitle(file.name, seriesTitles)
                }
                val playbackKey = app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connection.id, file.path)
                val playbackEntry = playback[playbackKey]
                val fileIndexInSection = sectionFiles.indexOfFirst { it.path == file.path }
                AnimeEpisodeCard(
                  file = file,
                  connection = connection,
                  displayTitle = displayTitle,
                  episodeTag = episodeTag,
                  playback = playbackEntry,
                  showThumbnail = showVideoThumbnails,
                  showDuration = showEpisodeDuration,
                  watchedThreshold = watchedThreshold,
                  onClick = { onPlay(file, sectionFiles) },
                  onToggleWatched = { markWatched ->
                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                      val current = playbackDao.getVideoDataByTitle(playbackKey)
                      playbackDao.upsert(
                        animePlaybackStateForWatched(
                          identity = playbackKey,
                          existing = current,
                          durationSeconds = (file.durationMs / 1000L).toInt().coerceAtLeast(0),
                          watched = markWatched,
                        ),
                      )
                    }
                  },
                  onMarkUpToHereWatched = if (fileIndexInSection > 0) {
                    {
                      val targets = sectionFiles.subList(0, fileIndexInSection + 1).toList()
                      scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val keys = targets.map {
                          app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connection.id, it.path)
                        }
                        val existingByKey = keys.chunked(400).flatMap { playbackDao.getVideoStates(it) }
                          .associateBy { it.mediaTitle }
                        val updated = targets.mapIndexed { idx, target ->
                          val key = keys[idx]
                          animePlaybackStateForWatched(
                            identity = key,
                            existing = existingByKey[key],
                            durationSeconds = (target.durationMs / 1000L).toInt().coerceAtLeast(0),
                            watched = true,
                          )
                        }
                        playbackDao.upsertAll(updated)
                      }
                    }
                  } else {
                    null
                  },
                )
              }
            }
          }
        }
        if (subject != null && (subject.cast.isNotEmpty() || subject.staff.isNotEmpty())) {
          item(key = "credits") { AnimeCreditsContent(subject) }
        }

      }
  }
}

@Composable
private fun AnimeDetailsTitle(title: String, logo: String, showLogo: Boolean, modifier: Modifier = Modifier) {
  var logoReady by remember(logo) { mutableStateOf(false) }
  Box(modifier.fillMaxWidth().heightIn(min = 80.dp), contentAlignment = Alignment.Center) {
    if (showLogo && logo.isNotBlank()) RemoteImage(logo, title,
      Modifier.fillMaxWidth(.8f).height(112.dp), ContentScale.Fit,
      onAspectRatio = { logoReady = true }, fadeIn = true)
    if (!showLogo || !logoReady) Text(title, Modifier.fillMaxWidth(),
      style = MaterialTheme.typography.headlineMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
  }
}

@Composable
internal fun AnimeMatchDialog(id: Long, path: String, initialQuery: String, initialOffset: Int, repository: AnimeRepository, onDismiss: () -> Unit) {
  var query by remember(path) { mutableStateOf(initialQuery) }
  var offset by remember(path) { mutableStateOf(initialOffset.toString()) }
  var results by remember(path) { mutableStateOf(emptyList<AnimeSubject>()) }
  var busy by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }
  val scope = rememberCoroutineScope()
  AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.anime_match_edit)) }, text = {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
      OutlinedTextField(query, { query = it }, label = { Text(stringResource(R.string.anime_search_hint)) }, singleLine = true)
      OutlinedTextField(offset, { offset = it }, label = { Text(stringResource(R.string.anime_offset)) }, singleLine = true)
      Text(stringResource(R.string.anime_offset_hint), style = MaterialTheme.typography.bodySmall)
      if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
      error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
      LazyColumn(Modifier.heightIn(max = 300.dp)) {
        items(results, key = { it.id }) { subject ->
          TextButton(enabled = !busy && offset.toIntOrNull() != null, onClick = {
            busy = true
            scope.launch {
              try { repository.bind(id, path, subject.id, offset.toInt()); onDismiss() }
              catch (cancelled: CancellationException) { throw cancelled }
              catch (e: Exception) { error = e.message }
              finally { busy = false }
            }
          }) { Text("${subject.title} · ${subject.date.take(4)} · #${subject.id}") }
        }
      }
    }
  }, confirmButton = {
    TextButton(enabled = !busy && query.isNotBlank(), onClick = {
      busy = true; error = null
      scope.launch {
        try { results = query.toLongOrNull()?.takeIf { it > 0 }?.let { listOf(repository.subject(it)) } ?: repository.search(query) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { error = e.message }
        finally { busy = false }
      }
    }) { Text(stringResource(R.string.anime_search)) }
  }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.anime_close)) } })
}
