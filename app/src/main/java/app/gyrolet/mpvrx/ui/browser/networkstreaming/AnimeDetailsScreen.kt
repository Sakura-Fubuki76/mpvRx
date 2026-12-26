package app.gyrolet.mpvrx.ui.browser.networkstreaming

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.preferences.preference.collectAsState
import app.gyrolet.mpvrx.presentation.Screen
import app.gyrolet.mpvrx.presentation.components.AppDropdownMenu
import app.gyrolet.mpvrx.presentation.components.AppDropdownMenuItem
import app.gyrolet.mpvrx.presentation.components.RemoteImageLoader
import app.gyrolet.mpvrx.repository.AnimeRepository
import app.gyrolet.mpvrx.ui.icons.Icon
import app.gyrolet.mpvrx.ui.icons.Icons
import app.gyrolet.mpvrx.ui.utils.LocalBackStack
import app.gyrolet.mpvrx.ui.utils.navigateTo
import app.gyrolet.mpvrx.ui.utils.popSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import org.koin.compose.koinInject

private tailrec fun Context.findActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findActivity()
  else -> null
}

private fun isTopStripLight(bitmap: Bitmap): Boolean {
  val width = bitmap.width
  val height = (bitmap.height * 0.14f).toInt().coerceAtLeast(1)
  val stepX = (width / 16).coerceAtLeast(1)
  val stepY = (height / 6).coerceAtLeast(1)
  var sum = 0.0
  var count = 0
  var y = 0
  while (y < height) {
    var x = 0
    while (x < width) {
      val pixel = bitmap.getPixel(x, y)
      val r = ((pixel shr 16) and 0xFF) / 255.0
      val g = ((pixel shr 8) and 0xFF) / 255.0
      val b = (pixel and 0xFF) / 255.0
      sum += 0.2126 * r + 0.7152 * g + 0.0722 * b
      count++
      x += stepX
    }
    y += stepY
  }
  return count > 0 && (sum / count) > 0.56
}

@Serializable
data class AnimeDetailsScreen(
  val connectionId: Long,
  val connectionName: String,
  val groupKey: String,
  val directory: String,
  val initialTitle: String,
) : Screen {
  @OptIn(ExperimentalMaterial3Api::class)
  @Composable
  override fun Content() {
    val backstack = LocalBackStack.current
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val model: NetworkBrowserViewModel = viewModel(
      key = "AnimeDetails_${connectionId}_$groupKey",
      factory = NetworkBrowserViewModel.factory(context.applicationContext as Application, connectionId, directory),
    )
    LaunchedEffect(connectionId, directory) { model.loadAnimeConnection() }
    DisposableEffect(model) { onDispose { model.pauseBackgroundWork() } }
    val connection by model.connection.collectAsState()
    val refreshingAnime by model.refreshingAnime.collectAsState()
    val refreshError by model.error.collectAsState()
    LaunchedEffect(refreshError) {
      refreshError?.let { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show() }
    }
    val repository = koinInject<AnimeRepository>()
    val cloud = koinInject<app.gyrolet.mpvrx.repository.CloudMetadataRepository>()
    val playbackDao = koinInject<app.gyrolet.mpvrx.database.MpvRxDatabase>().videoDataDao()
    val client = koinInject<OkHttpClient>()
    val scope = rememberCoroutineScope()
    val library = remember(connectionId) {
      repository.observeLibrary(connectionId, "/", cloud.observeLibraryData(connectionId, "/", videosOnly = true))
    }
    val snapshot by library.collectAsState()
    val playback by remember(connectionId) {
      repository.observePlayback(connectionId, "/", library, playbackDao)
    }.collectAsState()
    val detailGroup = snapshot.groups.values.firstOrNull { it.key == groupKey || groupKey in it.sourceKeys }
    val regularDetailFiles = remember(detailGroup, directory) {
      val files = detailGroup?.files.orEmpty()
      val groupDir = detailGroup?.directory ?: directory
      files.filter { file ->
        (file.path in detailGroup?.regularPaths.orEmpty() ||
          app.gyrolet.mpvrx.domain.cloud.animeSectionPath(groupDir, file).isEmpty()) &&
          !app.gyrolet.mpvrx.domain.cloud.isAnimeExtraVideo(file) &&
          !app.gyrolet.mpvrx.domain.cloud.parseAnimeFilename(file.name).special
      }.ifEmpty { files }
    }
    val allRegularWatched = remember(regularDetailFiles, playback, connectionId) {
      regularDetailFiles.isNotEmpty() && regularDetailFiles.all { file ->
        val key = app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connectionId, file.path)
        playback[key]?.hasBeenWatched == true
      }
    }
    val catalog by remember(connectionId) { repository.observe(connectionId) }
      .collectAsState()
    val subjectId = catalog.folders[groupKey]?.subjectId
    val advanced = koinInject<app.gyrolet.mpvrx.preferences.AdvancedPreferences>()
    val artworkToken by advanced.tmdbArtworkToken.collectAsState()
    val artworkKey by advanced.tmdbArtworkApiKey.collectAsState()
    LaunchedEffect(subjectId, artworkToken, artworkKey) { subjectId?.let(repository::scheduleArtwork) }
    LaunchedEffect(subjectId) {
      subjectId?.let { kotlinx.coroutines.delay(500); repository.scheduleCredits(it) }
    }
    val title = catalog.subjects[catalog.folders[groupKey]?.subjectId]?.title ?: initialTitle
    var editMatch by remember { mutableStateOf(false) }
    var editArtwork by remember(subjectId) { mutableStateOf<Boolean?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    // Anime detail pages always tint themselves from the cover; the preference toggle was
    // removed, so this is unconditional.
    val useCoverColors = true
    val subject = catalog.subjects[catalog.folders[groupKey]?.subjectId]
    val cover = subject?.detailCover
    val showPoster by koinInject<app.gyrolet.mpvrx.preferences.BrowserPreferences>().animeFields.showFolderThumbnails.collectAsState()
    val hasCoverHero = showPoster && !cover.isNullOrBlank()
    val detailListState = rememberLazyListState()

    val fadeStartPx = with(density) { 180.dp.toPx() }
    val fadeEndPx = with(density) { 300.dp.toPx() }
    val topBarTarget by remember(detailListState, hasCoverHero, fadeStartPx, fadeEndPx) {
      derivedStateOf {
        if (!hasCoverHero) 1f
        else if (detailListState.firstVisibleItemIndex > 0) 1f
        else ((detailListState.firstVisibleItemScrollOffset - fadeStartPx) / (fadeEndPx - fadeStartPx)).coerceIn(0f, 1f)
      }
    }
    val barAlpha by animateFloatAsState(
      targetValue = topBarTarget,
      animationSpec = tween(durationMillis = 150),
      label = "animeDetailsTopBarAlpha",
    )

    var coverTopLight by remember(cover, hasCoverHero) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(cover, hasCoverHero) {
      coverTopLight = if (hasCoverHero && !cover.isNullOrBlank()) {
        withContext(Dispatchers.Default) {
          RemoteImageLoader.load(context.applicationContext, client, cover)?.let(::isTopStripLight)
        }
      } else {
        null
      }
    }

    AnimeCoverTheme(cover, useCoverColors) {
      val surface = MaterialTheme.colorScheme.surface
      val surfaceIsLight = surface.luminance() > 0.5f
      val wantLightStatusIcons = if (barAlpha > 0.5f || !hasCoverHero) surfaceIsLight else (coverTopLight ?: surfaceIsLight)

      DisposableEffect(view, wantLightStatusIcons) {
        val window = context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val previous = controller?.isAppearanceLightStatusBars
        controller?.isAppearanceLightStatusBars = wantLightStatusIcons
        onDispose {
          if (previous != null) controller.isAppearanceLightStatusBars = previous
        }
      }

      val hazeState = rememberHazeState()
      Box(Modifier.fillMaxSize().background(surface)) {
        Box(Modifier.fillMaxSize().hazeSource(hazeState)) {
          // A stationary layer reuses the cover cache; scrolling never recomputes a bitmap blur.
          if (hasCoverHero && !cover.isNullOrBlank()) {
            AnimeBackdrop(cover, Modifier.matchParentSize().scale(1.15f))
            val dark = !surfaceIsLight
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
              surface.copy(alpha = if (dark) .22f else .20f),
              surface.copy(alpha = if (dark) .52f else .42f),
            ))))
          }
          connection?.let { server ->
            AnimeLibraryContent(
              server, "/", "",
              onPlay = { file, queue -> model.playAnimeVideo(file, queue) },
              onBrowse = { folder -> backstack.navigateTo(NetworkBrowserScreen(connectionId, connectionName, folder.path, showAnimeLibrary = false)) },
              onRefresh = { model.loadFiles(forceStorageScan = true, showAnimeLibrary = true) },
              isRefreshing = refreshingAnime,
              topContentPadding = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 64.dp,
              detailKey = groupKey,
              detailListState = detailListState,
              onEditMatch = { editMatch = true },
              onEditPoster = { editArtwork = false },
              onEditLogo = { editArtwork = true },
            )
          }
        }

        // Scroll-aware progressive blur header: seamless feathered blur over status bar and title
        // without a hard bar edge or divider.
        val controlBg = Color.Black.copy(alpha = 0.42f * (1f - barAlpha))
        val controlTint = lerp(Color.White, MaterialTheme.colorScheme.onSurface, barAlpha)
        Box(
          modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth(),
        ) {
          if (barAlpha > 0.01f) {
            ProgressiveDetailsTopBackdrop(
              state = hazeState,
              surfaceColor = surface,
              modifier = Modifier
                .matchParentSize()
                .alpha(barAlpha),
            )
          }
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(bottom = 24.dp),
          ) {
            Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            ) {
              IconButton(
                onClick = { backstack.popSafely() },
                modifier = Modifier
                  .align(Alignment.CenterStart)
                  .background(controlBg, CircleShape),
              ) {
                Icon(Icons.RoundedFilled.ArrowBack, contentDescription = null, tint = controlTint)
              }
              Text(
                text = title,
                modifier = Modifier
                  .align(Alignment.Center)
                  .padding(horizontal = 56.dp)
                  .alpha(barAlpha),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                IconButton(
                  onClick = { menuExpanded = true },
                  modifier = Modifier.background(controlBg, CircleShape),
                ) {
                  Icon(
                    Icons.RoundedFilled.MoreVert,
                    contentDescription = stringResource(R.string.anime_more_actions),
                    tint = controlTint,
                  )
                }
                val hasBatchToggle = regularDetailFiles.isNotEmpty()
                val menuItemCount = 2 + (if (hasBatchToggle) 1 else 0) + (if (subject != null) 3 else 0)
                AppDropdownMenu(
                  expanded = menuExpanded,
                  onDismissRequest = { menuExpanded = false },
                ) {
                  var menuIdx = 0
                  AppDropdownMenuItem(
                    text = { Text(stringResource(R.string.anime_browse_files)) },
                    leadingIcon = { Icon(Icons.RoundedFilled.FolderOpen, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    index = menuIdx++,
                    itemCount = menuItemCount,
                    onClick = {
                      menuExpanded = false
                      backstack.navigateTo(NetworkBrowserScreen(connectionId, connectionName, directory, showAnimeLibrary = false))
                    },
                  )
                  AppDropdownMenuItem(
                    text = { Text(stringResource(R.string.anime_match_edit)) },
                    leadingIcon = { Icon(Icons.RoundedFilled.Edit, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    index = menuIdx++,
                    itemCount = menuItemCount,
                    onClick = {
                      menuExpanded = false
                      editMatch = true
                    },
                  )
                  if (hasBatchToggle) {
                    val markWatched = !allRegularWatched
                    AppDropdownMenuItem(
                      text = {
                        Text(
                          stringResource(
                            if (markWatched) R.string.anime_mark_all_watched else R.string.anime_mark_all_unwatched,
                          ),
                        )
                      },
                      leadingIcon = {
                        Icon(
                          if (markWatched) Icons.RoundedFilled.CheckCircle else Icons.RoundedFilled.Refresh,
                          contentDescription = null,
                          modifier = Modifier.size(20.dp),
                        )
                      },
                      index = menuIdx++,
                      itemCount = menuItemCount,
                      onClick = {
                        menuExpanded = false
                        val targets = regularDetailFiles
                        scope.launch(Dispatchers.IO) {
                          val keys = targets.map {
                            app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connectionId, it.path)
                          }
                          val existingByKey = keys.chunked(400).flatMap { playbackDao.getVideoStates(it) }
                            .associateBy { it.mediaTitle }
                          val updated = targets.mapIndexed { i, file ->
                            val key = keys[i]
                            app.gyrolet.mpvrx.domain.cloud.animePlaybackStateForWatched(
                              identity = key,
                              existing = existingByKey[key],
                              durationSeconds = (file.durationMs / 1000L).toInt().coerceAtLeast(0),
                              watched = markWatched,
                            )
                          }
                          playbackDao.upsertAll(updated)
                        }
                      },
                    )
                  }
                  if (subject != null) {
                    AppDropdownMenuItem(
                      text = { Text(stringResource(R.string.anime_refresh_metadata)) },
                      leadingIcon = { Icon(Icons.RoundedFilled.Refresh, contentDescription = null, modifier = Modifier.size(20.dp)) },
                      index = menuIdx++,
                      itemCount = menuItemCount,
                      onClick = {
                        menuExpanded = false
                        val targetId = subject.id
                        scope.launch {
                          val ok = runCatching { repository.refreshSubject(targetId) }.isSuccess
                          if (ok) {
                            android.widget.Toast.makeText(
                              context,
                              context.getString(R.string.anime_metadata_refreshed),
                              android.widget.Toast.LENGTH_SHORT,
                            ).show()
                          }
                        }
                      },
                    )
                    AppDropdownMenuItem(
                      text = { Text(stringResource(R.string.anime_poster_match)) },
                      leadingIcon = { Icon(Icons.RoundedFilled.Image, contentDescription = null, modifier = Modifier.size(20.dp)) },
                      index = menuIdx++,
                      itemCount = menuItemCount,
                      onClick = {
                        menuExpanded = false
                        editArtwork = false
                      },
                    )
                    AppDropdownMenuItem(
                      text = { Text(stringResource(R.string.anime_logo_match)) },
                      leadingIcon = { Icon(Icons.RoundedFilled.Title, contentDescription = null, modifier = Modifier.size(20.dp)) },
                      index = menuIdx,
                      itemCount = menuItemCount,
                      onClick = {
                        menuExpanded = false
                        editArtwork = true
                      },
                    )
                  }
                }
              }
            }
          }
        }
      }
      editArtwork?.let { logo -> subject?.let { AnimeArtworkDialog(it, logo, repository) { editArtwork = null } } }
      if (editMatch) AnimeMatchDialog(connectionId, groupKey, initialTitle,
        catalog.folders[groupKey]?.episodeOffset ?: 0, repository) { editMatch = false }
    }
  }
}

@Composable
internal fun ProgressiveDetailsTopBackdrop(
  state: HazeState,
  surfaceColor: Color,
  modifier: Modifier = Modifier,
) {
  BoxWithConstraints(modifier = modifier) {
    val heightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
    val blurStyle = remember(surfaceColor, heightPx) {
      HazeBlurStyle {
        blurRadius(26.dp)
        noiseFactor(0f)
        backgroundColor(surfaceColor)
        colorEffects(listOf(HazeColorEffect.tint(surfaceColor.copy(alpha = 0.22f))))
        fallbackColorEffect(HazeColorEffect.tint(surfaceColor.copy(alpha = 0.80f)))
        progressive(
          HazeProgressive.verticalGradient(
            startIntensity = 1f,
            endIntensity = 0f,
            startY = heightPx * 0.22f,
            endY = heightPx,
          ),
        )
        mask(
          Brush.verticalGradient(
            0f to Color.Black,
            0.58f to Color.Black,
            0.84f to Color.Black.copy(alpha = 0.45f),
            1f to Color.Transparent,
          ),
        )
      }
    }
    Box(Modifier.fillMaxSize().hazeBlur(input = HazeInput.Sources(state), style = blurStyle))
  }
}
