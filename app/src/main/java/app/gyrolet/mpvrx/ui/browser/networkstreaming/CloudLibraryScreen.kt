package app.gyrolet.mpvrx.ui.browser.networkstreaming

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.domain.cloud.cloudMediaExtension
import app.gyrolet.mpvrx.domain.network.ConnectionStatus
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkPath
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import app.gyrolet.mpvrx.domain.thumbnail.ThumbnailRepository
import app.gyrolet.mpvrx.preferences.AppearancePreferences
import app.gyrolet.mpvrx.preferences.BrowserPreferences
import app.gyrolet.mpvrx.preferences.preference.collectAsState
import app.gyrolet.mpvrx.presentation.Screen
import app.gyrolet.mpvrx.presentation.components.RemoteImageLoader
import app.gyrolet.mpvrx.repository.AnimeRepository
import app.gyrolet.mpvrx.repository.CloudMetadataRepository
import app.gyrolet.mpvrx.repository.CloudStorageSummary
import app.gyrolet.mpvrx.repository.NetworkRepository
import app.gyrolet.mpvrx.ui.browser.LocalNavigationBarHeight
import app.gyrolet.mpvrx.ui.browser.MainScreen
import app.gyrolet.mpvrx.ui.browser.dialogs.ConnectionEditorSheet
import app.gyrolet.mpvrx.ui.browser.states.EmptyState
import app.gyrolet.mpvrx.ui.icons.AppIcon
import app.gyrolet.mpvrx.ui.icons.Icon
import app.gyrolet.mpvrx.ui.icons.Icons
import app.gyrolet.mpvrx.ui.preferences.MediaServersPreferencesScreen
import app.gyrolet.mpvrx.ui.theme.LocalAppWallpaperActive
import app.gyrolet.mpvrx.ui.theme.onWallpaper
import app.gyrolet.mpvrx.ui.theme.wallpaperAwareBackgroundColor
import app.gyrolet.mpvrx.ui.utils.LocalBackStack
import app.gyrolet.mpvrx.ui.utils.navigateTo
import app.gyrolet.mpvrx.utils.media.MediaUtils
import app.gyrolet.mpvrx.utils.storage.FileTypeUtils
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.koin.compose.koinInject

private val CloudProtocols = setOf(NetworkProtocol.WEBDAV, NetworkProtocol.OPENLIST)

/**
 * Picks a cached artwork/thumbnail per storage on every entry to the WebDAV root screen,
 * avoiding repeating the immediately previous image when multiple cached candidates exist.
 */
private object CloudCardBackdropCache {
  private val bitmaps = ConcurrentHashMap<Long, Bitmap>()
  private val lastKeys = ConcurrentHashMap<Long, String>()

  fun peek(connectionId: Long): Bitmap? = bitmaps[connectionId]?.takeUnless { it.isRecycled }

  fun evict(connectionId: Long) {
    bitmaps.remove(connectionId)
    lastKeys.remove(connectionId)
  }

  suspend fun resolveNext(
    context: Context,
    connection: NetworkConnection,
    seed: Long,
    animeRepository: AnimeRepository,
    cloudMetadata: CloudMetadataRepository,
    thumbnailRepository: ThumbnailRepository,
  ): Bitmap? {
    val previousKey = lastKeys[connection.id]
    val resolved =
      withContext(Dispatchers.IO) {
        if (connection.isAnime) {
          resolveAnimeBackdrop(context, connection, seed, previousKey, animeRepository)
            ?: resolveVideoThumbnailBackdrop(connection, seed, previousKey, cloudMetadata, thumbnailRepository)
        } else {
          resolveVideoThumbnailBackdrop(connection, seed, previousKey, cloudMetadata, thumbnailRepository)
        }
      }
    if (resolved != null && !resolved.second.isRecycled) {
      lastKeys[connection.id] = resolved.first
      bitmaps[connection.id] = resolved.second
      return resolved.second
    }
    return peek(connection.id)
  }

  private suspend fun resolveAnimeBackdrop(
    context: Context,
    connection: NetworkConnection,
    seed: Long,
    previousKey: String?,
    animeRepository: AnimeRepository,
  ): Pair<String, Bitmap>? {
    val catalog =
      animeRepository.observe(connection.id).let { flow ->
        flow.value.takeIf { it.loaded } ?: flow.first { it.loaded }
      }
    val subjectCandidates =
      catalog.folders.values
        .mapNotNull { binding -> binding.subjectId?.let { catalog.subjects[it] } }
        .distinctBy { it.id }
    val shuffledSubjects = pickSessionShuffled(subjectCandidates, seed, connection.id)
    var fallback: Pair<String, Bitmap>? = null
    for (subject in shuffledSubjects) {
      val urls =
        listOf(subject.libraryCover, subject.cover, subject.detailCover, subject.artworkBackdrop)
          .filter(String::isNotBlank)
          .distinct()
      for (url in urls) {
        val bitmap = RemoteImageLoader.loadCachedOnly(context, url, maxDimensionPx = 800)
        if (bitmap != null && !bitmap.isRecycled) {
          val candidate = "anime:$url" to bitmap
          if (candidate.first != previousKey) return candidate
          if (fallback == null) fallback = candidate
        }
      }
    }
    return fallback
  }

  private suspend fun resolveVideoThumbnailBackdrop(
    connection: NetworkConnection,
    seed: Long,
    previousKey: String?,
    cloudMetadata: CloudMetadataRepository,
    thumbnailRepository: ThumbnailRepository,
  ): Pair<String, Bitmap>? {
    val videos =
      cloudMetadata.cachedFilesBelow(connection.id, "/").filter { file ->
        !file.isDirectory && (
          file.mimeType?.startsWith("video/") == true ||
            cloudMediaExtension(file.name) in FileTypeUtils.VIDEO_EXTENSIONS
        )
      }
    if (videos.isEmpty()) return null
    val shuffled = pickSessionShuffled(videos, seed, connection.id)
    val cachedVideos = shuffled.filter { file -> thumbnailRepository.isNetworkThumbnailCached(connection, file) }
    val match =
      cachedVideos.firstOrNull { file -> "video:${file.path}" != previousKey }
        ?: cachedVideos.firstOrNull()
        ?: return null
    val bitmap =
      thumbnailRepository.getThumbnailForNetworkSource(
        connectionId = connection.id,
        path = match.path,
        widthPx = 480,
        heightPx = 300,
        generate = false,
        respectDisplayPreference = false,
      ) ?: return null
    return "video:${match.path}" to bitmap
  }
}

/** The cloud counterpart of the local library root. Each selected storage keeps its own identity. */
@Serializable
object CloudLibraryScreen : Screen {
  @Composable
  override fun Content() {
    Content(isTabSelected = true)
  }

  @OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
  @Composable
  fun Content(isTabSelected: Boolean) {
    val context = LocalContext.current
    val preferences = koinInject<BrowserPreferences>()
    val appearancePreferences = koinInject<AppearancePreferences>()
    val cloudMetadata = koinInject<CloudMetadataRepository>()
    val networkRepository = koinInject<NetworkRepository>()
    val animeRepository = koinInject<AnimeRepository>()
    val thumbnailRepository = koinInject<ThumbnailRepository>()
    val selection by preferences.cloudStorageSelection.collectAsState()
    val showNetworkThumbnails by appearancePreferences.showNetworkThumbnails.collectAsState()
    val showCloudThumbnails by appearancePreferences.showCloudThumbnails.collectAsState()
    val selected = remember(selection) { selection.split(',').mapNotNull(String::toLongOrNull).toSet() }
    val model: NetworkStreamingViewModel =
      viewModel(factory = NetworkStreamingViewModel.factory(context.applicationContext as Application))
    val connections by model.connections.collectAsState()
    val statuses by model.connectionStatuses.collectAsState()
    val scanningIds by cloudMetadata.scanningConnections.collectAsState()
    var editor by remember { mutableStateOf<NetworkConnection?>(null) }
    var deleting by remember { mutableStateOf<NetworkConnection?>(null) }

    val allCloudStorages = remember(connections) {
      connections.filter { !it.isDeleted && it.protocol in CloudProtocols }
    }
    val storages = remember(allCloudStorages, selected) {
      allCloudStorages.filter { selected.isEmpty() || it.id in selected }
    }
    val hiddenCount = (allCloudStorages.size - storages.size).coerceAtLeast(0)
    val storageIds = remember(storages) { storages.map { it.id } }
    val summaries by remember(storageIds) {
      cloudMetadata.observeStorageSummaries(storageIds)
    }.collectAsState(initial = emptyMap())

    val animeStorages = remember(storages) { storages.filter { it.isAnime } }
    val videoStorages = remember(storages) { storages.filterNot { it.isAnime } }
    val showSectionHeaders = animeStorages.isNotEmpty() && videoStorages.isNotEmpty()
    val totalIndexedVideos = remember(storages, summaries) {
      storages.sumOf { summaries[it.id]?.videoCount ?: 0 }
    }

    val stack = LocalBackStack.current
    val wallpaperActive = LocalAppWallpaperActive.current
    val bottomPadding = LocalNavigationBarHeight.current + 24.dp
    var backdropSeed by remember { mutableLongStateOf(0L) }
    val isEntryVisible =
      isTabSelected && (stack.lastOrNull() == MainScreen || stack.lastOrNull() == CloudLibraryScreen)
    LifecycleResumeEffect(isEntryVisible) {
      if (isEntryVisible) {
        var nextSeed = Random.nextLong()
        if (nextSeed == 0L || nextSeed == backdropSeed) nextSeed = nextSeed xor 0x5A5A5A5A5A5A5A5AL
        backdropSeed = nextSeed
      }
      onPauseOrDispose { }
    }

    fun openAddSheet() {
      editor = NetworkConnection(name = "", protocol = NetworkProtocol.WEBDAV, host = "", port = 80)
    }

    fun openStorage(storage: NetworkConnection, showAnimeLibrary: Boolean = true) {
      stack.navigateTo(
        NetworkBrowserScreen(
          connectionId = storage.id,
          connectionName = storage.name,
          showAnimeLibrary = showAnimeLibrary,
        ),
      )
    }

    fun refreshStorageIndex(storage: NetworkConnection) {
      cloudMetadata.scanStorage(
        connection = storage,
        network = networkRepository,
        includeThumbnails = showNetworkThumbnails || showCloudThumbnails,
        force = true,
      )
    }

    Scaffold(
      containerColor = wallpaperAwareBackgroundColor(),
      topBar = {
        TopAppBar(
          colors =
            if (wallpaperActive) {
              TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            } else {
              TopAppBarDefaults.topAppBarColors()
            },
          title = {
            Text(
              text = "WebDAV",
              style = MaterialTheme.typography.headlineMedium,
              fontWeight = FontWeight.ExtraBold,
              color = MaterialTheme.colorScheme.primary.onWallpaper(),
            )
          },
          actions = {
            FilledTonalIconButton(
              onClick = ::openAddSheet,
              colors =
                IconButtonDefaults.filledTonalIconButtonColors(
                  containerColor =
                    if (wallpaperActive) {
                      MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.78f)
                    } else {
                      MaterialTheme.colorScheme.secondaryContainer
                    },
                  contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ),
            ) {
              Icon(
                Icons.RoundedFilled.Add,
                contentDescription = stringResource(R.string.cloud_add_server),
              )
            }
            Spacer(modifier = Modifier.width(4.dp))
            IconButton(onClick = { stack.navigateTo(MediaServersPreferencesScreen) }) {
              Icon(
                Icons.RoundedFilled.Settings,
                contentDescription = stringResource(R.string.pref_media_servers_title),
              )
            }
          },
        )
      },
    ) { padding ->
      when {
        allCloudStorages.isEmpty() -> {
          EmptyState(
            icon = Icons.RoundedFilled.CloudDownload,
            title = stringResource(R.string.cloud_empty_title),
            message = stringResource(R.string.cloud_empty_message),
            modifier = Modifier.fillMaxSize().padding(padding).padding(bottom = bottomPadding),
            action = {
              Button(
                onClick = ::openAddSheet,
                shapes = ButtonDefaults.shapes(),
              ) {
                Icon(Icons.RoundedFilled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.cloud_add_server))
              }
            },
          )
        }

        storages.isEmpty() -> {
          EmptyState(
            icon = Icons.RoundedFilled.VisibilityOff,
            title = stringResource(R.string.cloud_hidden_title),
            message = stringResource(R.string.cloud_hidden_message),
            modifier = Modifier.fillMaxSize().padding(padding).padding(bottom = bottomPadding),
            action = {
              Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Button(
                  onClick = { preferences.cloudStorageSelection.set("") },
                  shapes = ButtonDefaults.shapes(),
                ) {
                  Text(stringResource(R.string.cloud_show_all_storages))
                }
                FilledTonalButton(
                  onClick = { stack.navigateTo(MediaServersPreferencesScreen) },
                  shapes = ButtonDefaults.shapes(),
                ) {
                  Text(stringResource(R.string.cloud_manage_storages))
                }
              }
            },
          )
        }

        else -> {
          LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = bottomPadding),
            verticalArrangement = Arrangement.spacedBy(14.dp),
          ) {
            item(key = "cloud_summary_strip") {
              CloudLibrarySummaryStrip(
                storageCount = storages.size,
                totalVideoCount = totalIndexedVideos,
                hiddenCount = hiddenCount,
                onShowAll = { preferences.cloudStorageSelection.set("") },
              )
            }

            if (showSectionHeaders) {
              cloudStorageSection(
                keyPrefix = "anime",
                titleRes = R.string.cloud_section_anime,
                icon = Icons.RoundedFilled.AutoAwesome,
                storages = animeStorages,
                summaries = summaries,
                statuses = statuses,
                scanningIds = scanningIds,
                backdropSeed = backdropSeed,
                wallpaperActive = wallpaperActive,
                animeRepository = animeRepository,
                cloudMetadata = cloudMetadata,
                thumbnailRepository = thumbnailRepository,
                onOpen = { openStorage(it) },
                onBrowseFolders = { openStorage(it, showAnimeLibrary = false) },
                onRefresh = ::refreshStorageIndex,
                onEdit = { editor = it },
                onDelete = { deleting = it },
              )
              cloudStorageSection(
                keyPrefix = "video",
                titleRes = R.string.cloud_section_video,
                icon = Icons.RoundedFilled.VideoLibrary,
                storages = videoStorages,
                summaries = summaries,
                statuses = statuses,
                scanningIds = scanningIds,
                backdropSeed = backdropSeed,
                wallpaperActive = wallpaperActive,
                animeRepository = animeRepository,
                cloudMetadata = cloudMetadata,
                thumbnailRepository = thumbnailRepository,
                onOpen = { openStorage(it) },
                onBrowseFolders = { openStorage(it, showAnimeLibrary = false) },
                onRefresh = ::refreshStorageIndex,
                onEdit = { editor = it },
                onDelete = { deleting = it },
              )
            } else {
              items(storages, key = { it.id }) { storage ->
                CloudStorageCard(
                  connection = storage,
                  summary = summaries[storage.id],
                  isScanning = storage.id in scanningIds,
                  error = statuses[storage.id]?.error,
                  backdropSeed = backdropSeed,
                  wallpaperActive = wallpaperActive,
                  animeRepository = animeRepository,
                  cloudMetadata = cloudMetadata,
                  thumbnailRepository = thumbnailRepository,
                  onClick = { openStorage(storage) },
                  onBrowseFolders = if (storage.isAnime) ({ openStorage(storage, showAnimeLibrary = false) }) else null,
                  onRefreshIndex = { refreshStorageIndex(storage) },
                  onEdit = { editor = storage },
                  onDelete = { deleting = storage },
                )
              }
            }
          }
        }
      }
    }

    editor?.let { connection ->
      val isEditing = connection.id != 0L
      ConnectionEditorSheet(
        title =
          stringResource(
            if (isEditing) R.string.cloud_edit_server else R.string.cloud_add_server,
          ),
        initialConnection = connection,
        isEditing = isEditing,
        allowedProtocols =
          if (connection.protocol == NetworkProtocol.OPENLIST) {
            listOf(NetworkProtocol.OPENLIST)
          } else {
            listOf(NetworkProtocol.WEBDAV)
          },
        savedConnections = allCloudStorages,
        onDismiss = { editor = null },
        onSave = { value, replace ->
          if (isEditing) {
            if (value.isAnime != connection.isAnime) {
              CloudCardBackdropCache.evict(value.id)
            }
            model.updateConnection(value, replace)
          } else {
            model.addConnection(value) { addedId ->
              if (selected.isNotEmpty()) {
                val updatedSelection = (selected.filter { it > 0L } + addedId).distinct().sorted()
                preferences.cloudStorageSelection.set(updatedSelection.joinToString(","))
              }
            }
          }
          editor = null
        },
      )
    }

    deleting?.let { connection ->
      AlertDialog(
        onDismissRequest = { deleting = null },
        title = { Text(stringResource(R.string.delete)) },
        text = { Text(stringResource(R.string.cloud_delete_confirm_message, connection.name)) },
        confirmButton = {
          TextButton(
            onClick = {
              CloudCardBackdropCache.evict(connection.id)
              model.deleteConnection(connection)
              deleting = null
            },
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
          ) {
            Text(stringResource(R.string.delete))
          }
        },
        dismissButton = {
          TextButton(onClick = { deleting = null }) {
            Text(stringResource(R.string.generic_cancel))
          }
        },
      )
    }
  }
}

private fun LazyListScope.cloudStorageSection(
  keyPrefix: String,
  titleRes: Int,
  icon: AppIcon,
  storages: List<NetworkConnection>,
  summaries: Map<Long, CloudStorageSummary>,
  statuses: Map<Long, ConnectionStatus>,
  scanningIds: Set<Long>,
  backdropSeed: Long,
  wallpaperActive: Boolean,
  animeRepository: AnimeRepository,
  cloudMetadata: CloudMetadataRepository,
  thumbnailRepository: ThumbnailRepository,
  onOpen: (NetworkConnection) -> Unit,
  onBrowseFolders: (NetworkConnection) -> Unit,
  onRefresh: (NetworkConnection) -> Unit,
  onEdit: (NetworkConnection) -> Unit,
  onDelete: (NetworkConnection) -> Unit,
) {
  item(key = "section_$keyPrefix") {
    Row(
      modifier = Modifier.fillMaxWidth().padding(top = 6.dp, start = 4.dp, end = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.size(16.dp),
        tint = MaterialTheme.colorScheme.primary.onWallpaper(),
      )
      Text(
        text = stringResource(titleRes),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant.onWallpaper(),
      )
    }
  }
  items(storages, key = { it.id }) { storage ->
    CloudStorageCard(
      connection = storage,
      summary = summaries[storage.id],
      isScanning = storage.id in scanningIds,
      error = statuses[storage.id]?.error,
      backdropSeed = backdropSeed,
      wallpaperActive = wallpaperActive,
      animeRepository = animeRepository,
      cloudMetadata = cloudMetadata,
      thumbnailRepository = thumbnailRepository,
      onClick = { onOpen(storage) },
      onBrowseFolders = if (storage.isAnime) ({ onBrowseFolders(storage) }) else null,
      onRefreshIndex = { onRefresh(storage) },
      onEdit = { onEdit(storage) },
      onDelete = { onDelete(storage) },
    )
  }
}

@Composable
private fun CloudLibrarySummaryStrip(
  storageCount: Int,
  totalVideoCount: Int,
  hiddenCount: Int,
  onShowAll: () -> Unit,
) {
  val summaryText =
    buildString {
      append(stringResource(R.string.cloud_storage_count, storageCount))
      if (totalVideoCount > 0) {
        append(" · ")
        append(stringResource(R.string.cloud_video_count, totalVideoCount))
      }
    }

  Row(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(
      text = summaryText,
      style = MaterialTheme.typography.labelLarge,
      color = MaterialTheme.colorScheme.onSurfaceVariant.onWallpaper(),
    )
    if (hiddenCount > 0) {
      TextButton(
        onClick = onShowAll,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
      ) {
        Text(
          text = stringResource(R.string.cloud_hidden_count, hiddenCount),
          style = MaterialTheme.typography.labelMedium,
        )
      }
    }
  }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CloudStorageCard(
  connection: NetworkConnection,
  summary: CloudStorageSummary?,
  isScanning: Boolean,
  error: String?,
  backdropSeed: Long,
  wallpaperActive: Boolean,
  animeRepository: AnimeRepository,
  cloudMetadata: CloudMetadataRepository,
  thumbnailRepository: ThumbnailRepository,
  onClick: () -> Unit,
  onBrowseFolders: (() -> Unit)?,
  onRefreshIndex: () -> Unit,
  onEdit: () -> Unit,
  onDelete: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  var menuExpanded by remember { mutableStateOf(false) }
  var backdrop by remember(connection.id, connection.isAnime) {
    mutableStateOf(CloudCardBackdropCache.peek(connection.id))
  }
  var appliedSeed by remember(connection.id, connection.isAnime) { mutableLongStateOf(0L) }
  val hasBackdrop = backdrop != null

  LaunchedEffect(connection.id, connection.isAnime, backdropSeed, summary?.videoCount) {
    if (backdropSeed == 0L) return@LaunchedEffect
    if (appliedSeed == backdropSeed && backdrop != null) return@LaunchedEffect
    val resolved =
      CloudCardBackdropCache.resolveNext(
        context = context,
        connection = connection,
        seed = backdropSeed,
        animeRepository = animeRepository,
        cloudMetadata = cloudMetadata,
        thumbnailRepository = thumbnailRepository,
      )
    appliedSeed = backdropSeed
    if (resolved != null) {
      backdrop = resolved
    }
  }

  val isAnime = connection.isAnime
  val cardShape = RoundedCornerShape(24.dp)
  val cardContainer =
    if (wallpaperActive) {
      MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.82f)
    } else {
      MaterialTheme.colorScheme.surfaceContainerHigh
    }
  val titleColor = if (hasBackdrop) Color.White else MaterialTheme.colorScheme.onSurface
  val subtitleColor = if (hasBackdrop) Color.White.copy(alpha = 0.78f) else MaterialTheme.colorScheme.onSurfaceVariant
  val iconContainerColor =
    when {
      hasBackdrop -> Color.White.copy(alpha = 0.16f)
      isAnime -> MaterialTheme.colorScheme.tertiaryContainer
      else -> MaterialTheme.colorScheme.primaryContainer
    }
  val iconTintColor =
    when {
      hasBackdrop -> Color.White
      isAnime -> MaterialTheme.colorScheme.onTertiaryContainer
      else -> MaterialTheme.colorScheme.onPrimaryContainer
    }
  val badgePrimaryBg =
    when {
      hasBackdrop -> Color.White.copy(alpha = 0.18f)
      isAnime -> MaterialTheme.colorScheme.tertiaryContainer
      else -> MaterialTheme.colorScheme.secondaryContainer
    }
  val badgePrimaryFg =
    when {
      hasBackdrop -> Color.White
      isAnime -> MaterialTheme.colorScheme.onTertiaryContainer
      else -> MaterialTheme.colorScheme.onSecondaryContainer
    }
  val badgeSecondaryBg =
    if (hasBackdrop) Color.Black.copy(alpha = 0.28f) else MaterialTheme.colorScheme.surfaceContainerHighest
  val badgeSecondaryFg =
    if (hasBackdrop) Color.White.copy(alpha = 0.88f) else MaterialTheme.colorScheme.onSurfaceVariant
  val footerBg =
    if (hasBackdrop) {
      Color.Black.copy(alpha = 0.26f)
    } else {
      MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = if (wallpaperActive) 0.56f else 0.52f)
    }
  val footerTextColor =
    if (hasBackdrop) Color.White.copy(alpha = 0.9f) else MaterialTheme.colorScheme.onSurfaceVariant
  val chevronTint =
    when {
      hasBackdrop -> Color.White.copy(alpha = 0.92f)
      isAnime -> MaterialTheme.colorScheme.tertiary
      else -> MaterialTheme.colorScheme.primary
    }

  val formattedAddress = remember(connection.host, connection.port, connection.path, connection.useHttps) {
    formatCloudStorageAddress(connection)
  }
  val backdropImage = remember(backdrop) { backdrop?.takeUnless { it.isRecycled }?.asImageBitmap() }

  Surface(
    onClick = onClick,
    modifier = modifier.fillMaxWidth().clip(cardShape),
    shape = cardShape,
    color = cardContainer,
    tonalElevation = 0.dp,
  ) {
    Box(modifier = Modifier.fillMaxWidth()) {
      if (backdropImage != null) {
        Crossfade(
          targetState = backdropImage,
          animationSpec = tween(durationMillis = 260),
          label = "cloudCardBackdrop",
          modifier = Modifier.matchParentSize(),
        ) { currentImage ->
          Image(
            bitmap = currentImage,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            filterQuality = FilterQuality.Medium,
            modifier = Modifier.fillMaxSize(),
          )
        }
        Box(
          modifier =
            Modifier
              .matchParentSize()
              .background(
                Brush.horizontalGradient(
                  colors =
                    listOf(
                      Color(0x880D1016),
                      Color(0x4A0D1016),
                      Color(0x260D1016),
                    ),
                ),
              ),
        )
        Box(
          modifier =
            Modifier
              .matchParentSize()
              .background(
                Brush.verticalGradient(
                  colors =
                    listOf(
                      Color.Transparent,
                      Color(0x1E0D1016),
                      Color(0x5A0D1016),
                    ),
                ),
              ),
        )
      }

      Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Surface(
            modifier = Modifier.size(52.dp),
            shape = RoundedCornerShape(16.dp),
            color = iconContainerColor,
          ) {
            Box(contentAlignment = Alignment.Center) {
              Icon(
                imageVector = if (isAnime) Icons.RoundedFilled.AutoAwesome else Icons.RoundedFilled.VideoLibrary,
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = iconTintColor,
              )
            }
          }

          Spacer(modifier = Modifier.width(14.dp))

          Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
          ) {
            Text(
              text = connection.name,
              style = MaterialTheme.typography.titleMediumEmphasized,
              fontWeight = FontWeight.SemiBold,
              color = titleColor,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              text = formattedAddress,
              style = MaterialTheme.typography.bodySmall,
              color = subtitleColor,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }

          Box {
            IconButton(onClick = { menuExpanded = true }) {
              Icon(
                Icons.RoundedFilled.MoreVert,
                contentDescription = stringResource(R.string.pref_server_more_options),
                tint = if (hasBackdrop) Color.White.copy(alpha = 0.88f) else MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            DropdownMenu(
              expanded = menuExpanded,
              onDismissRequest = { menuExpanded = false },
            ) {
              if (onBrowseFolders != null) {
                DropdownMenuItem(
                  text = { Text(stringResource(R.string.cloud_browse_as_folders)) },
                  leadingIcon = { Icon(Icons.RoundedFilled.FolderOpen, contentDescription = null) },
                  onClick = {
                    menuExpanded = false
                    onBrowseFolders()
                  },
                )
              }
              DropdownMenuItem(
                text = { Text(stringResource(R.string.cloud_refresh_index)) },
                leadingIcon = { Icon(Icons.RoundedFilled.Refresh, contentDescription = null) },
                onClick = {
                  menuExpanded = false
                  onRefreshIndex()
                },
              )
              DropdownMenuItem(
                text = { Text(stringResource(R.string.ui_edit)) },
                leadingIcon = { Icon(Icons.RoundedFilled.Edit, contentDescription = null) },
                onClick = {
                  menuExpanded = false
                  onEdit()
                },
              )
              DropdownMenuItem(
                text = {
                  Text(
                    text = stringResource(R.string.delete),
                    color = MaterialTheme.colorScheme.error,
                  )
                },
                leadingIcon = {
                  Icon(
                    Icons.RoundedFilled.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                  )
                },
                onClick = {
                  menuExpanded = false
                  onDelete()
                },
              )
            }
          }
        }

        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          CloudBadge(
            text = stringResource(if (isAnime) R.string.cloud_badge_anime else R.string.cloud_badge_video),
            containerColor = badgePrimaryBg,
            contentColor = badgePrimaryFg,
          )
          CloudBadge(
            text = connection.protocol.displayName,
            containerColor = badgeSecondaryBg,
            contentColor = badgeSecondaryFg,
            leadingIcon = if (connection.useHttps) Icons.RoundedFilled.Lock else null,
          )
          if (isScanning) {
            Surface(
              shape = RoundedCornerShape(999.dp),
              color = if (hasBackdrop) Color.White.copy(alpha = 0.22f) else MaterialTheme.colorScheme.primaryContainer,
            ) {
              Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                CircularProgressIndicator(
                  modifier = Modifier.size(11.dp),
                  strokeWidth = 1.75.dp,
                  color = if (hasBackdrop) Color.White else MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                  text = stringResource(R.string.cloud_indexing),
                  style = MaterialTheme.typography.labelSmall,
                  fontWeight = FontWeight.Medium,
                  color = if (hasBackdrop) Color.White else MaterialTheme.colorScheme.onPrimaryContainer,
                )
              }
            }
          }
        }

        if (!error.isNullOrBlank()) {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = if (hasBackdrop) 0.9f else 0.72f),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Icon(
                imageVector = Icons.RoundedFilled.Warning,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onErrorContainer,
              )
              Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }

        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(14.dp),
          color = footerBg,
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            val statsText =
              if (summary != null && (summary.videoCount > 0 || summary.scanComplete)) {
                buildList {
                  add(stringResource(R.string.cloud_video_count, summary.videoCount))
                  if (summary.folderCount > 0) {
                    add(stringResource(R.string.cloud_folder_count, summary.folderCount))
                  }
                  if (summary.totalSize > 0L) {
                    add(MediaUtils.formatFileSize(summary.totalSize))
                  }
                }.joinToString(" · ")
              } else {
                stringResource(R.string.cloud_tap_to_browse)
              }

            Text(
              text = statsText,
              style = MaterialTheme.typography.labelMedium,
              color = footerTextColor,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
              imageVector = Icons.RoundedFilled.ChevronRight,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
              tint = chevronTint,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun CloudBadge(
  text: String,
  containerColor: Color,
  contentColor: Color,
  leadingIcon: AppIcon? = null,
) {
  Surface(
    shape = RoundedCornerShape(999.dp),
    color = containerColor,
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      if (leadingIcon != null) {
        Icon(
          imageVector = leadingIcon,
          contentDescription = null,
          modifier = Modifier.size(12.dp),
          tint = contentColor,
        )
      }
      Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = contentColor,
      )
    }
  }
}

internal fun <T> pickSessionShuffled(
  items: List<T>,
  seed: Long,
  connectionId: Long,
): List<T> {
  if (items.size <= 1) return items
  return items.shuffled(Random(seed xor (connectionId * 0x9E3779B97F4A7C15UL.toLong())))
}

internal fun formatCloudStorageAddress(connection: NetworkConnection): String {
  val defaultPort = if (connection.useHttps) 443 else 80
  val hostPart =
    if (connection.port > 0 && connection.port != defaultPort) {
      "${connection.host}:${connection.port}"
    } else {
      connection.host
    }
  val normalizedPath = NetworkPath.from(connection.path).value
  return if (normalizedPath == "/") hostPart else "$hostPart$normalizedPath"
}
