/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.ui.browser.networkstreaming

import android.app.Application
import android.content.Intent
import android.net.Uri
import app.gyrolet.mpvrx.utils.logging.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.gyrolet.mpvrx.database.repository.PlaylistRepository
import app.gyrolet.mpvrx.domain.cloud.withCloudFolderSummary
import app.gyrolet.mpvrx.domain.cloud.reuseCloudDirectory
import app.gyrolet.mpvrx.domain.network.DlnaPath
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.network.NetworkPath
import app.gyrolet.mpvrx.domain.network.NetworkPlaybackUri
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import app.gyrolet.mpvrx.domain.network.isNetworkImageFile
import app.gyrolet.mpvrx.preferences.BrowserPreferences
import app.gyrolet.mpvrx.preferences.NetworkSortType
import app.gyrolet.mpvrx.preferences.PlayerPreferences
import app.gyrolet.mpvrx.preferences.SortOrder
import app.gyrolet.mpvrx.repository.NetworkRepository
import app.gyrolet.mpvrx.ui.player.NetworkPlaybackSource
import app.gyrolet.mpvrx.ui.player.PlaybackItem
import app.gyrolet.mpvrx.ui.player.PreparedPlaybackLaunchStore
import app.gyrolet.mpvrx.ui.player.PlayerActivity
import app.gyrolet.mpvrx.utils.media.M3UParseResult
import app.gyrolet.mpvrx.utils.media.M3UParser
import app.gyrolet.mpvrx.utils.media.M3UPlaylistItem
import app.gyrolet.mpvrx.utils.storage.FileTypeUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.net.URI

private val NETWORK_M3U_MIME_TYPES =
  setOf(
    "application/x-mpegurl",
    "application/vnd.apple.mpegurl",
    "audio/x-mpegurl",
    "audio/mpegurl",
  )

/**
 * ViewModel for browsing files on a network share
 * Follows MVVM pattern with proper separation of concerns
 */
class NetworkBrowserViewModel(
  private val application: Application,
  private val connectionId: Long,
  private val currentPath: String,
) : AndroidViewModel(application),
  KoinComponent {
  private val repository: NetworkRepository by inject()
  private val cloudMetadata: app.gyrolet.mpvrx.repository.CloudMetadataRepository by inject()
  private val database: app.gyrolet.mpvrx.database.MpvRxDatabase by inject()
  private var directoryJob: Job? = null
  private var metadataObserver: Job? = null
  private var metadataProbe: Job? = null
  private var folderScan: Job? = null
  private var thumbnailBatch: Job? = null
  private val appearance: app.gyrolet.mpvrx.preferences.AppearancePreferences by inject()
  private var loadGeneration = 0L
  private val playlistRepository: PlaylistRepository by inject()
  private val browserPreferences: BrowserPreferences by inject()
  private val playerPreferences: PlayerPreferences by inject()

  // A refresh can overtake a previous SMB request; never allow the older listing
  // to replace the currently selected share/folder's results.
  private var pendingListing: Job? = null
  private val _files = MutableStateFlow<List<NetworkFile>>(emptyList())


  private val _connection = MutableStateFlow<NetworkConnection?>(null)
  val connection: StateFlow<NetworkConnection?> = _connection.asStateFlow()

  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  val files: StateFlow<List<NetworkFile>> = kotlinx.coroutines.flow.combine(
    _connection, browserPreferences.cloudViewMode.changes(),
  ) { connection, mode -> connection to mode }
    .flatMapLatest { (connection, mode) ->
      if (connection?.protocol in setOf(NetworkProtocol.WEBDAV, NetworkProtocol.OPENLIST) &&
        mode != app.gyrolet.mpvrx.preferences.FolderViewMode.FileManager) {
        cloudMetadata.observeLibrary(connectionId, currentPath).map { all -> cloudFilesForViewMode(all, currentPath, mode) }.flowOn(kotlinx.coroutines.Dispatchers.Default)
      } else _files
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), emptyList())

  private val _isLoading = MutableStateFlow(false)
  val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()
  val isScanningStorage: StateFlow<Boolean> =
    cloudMetadata.scanningConnections
      .map { connectionId in it }
      .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), false)
  private val _refreshingAnime = MutableStateFlow(false)
  val refreshingAnime = _refreshingAnime.asStateFlow()

  private val _error = MutableStateFlow<String?>(null)
  val error: StateFlow<String?> = _error.asStateFlow()

  private val _importedPlaylistId = MutableSharedFlow<Int>()
  val importedPlaylistId: SharedFlow<Int> = _importedPlaylistId.asSharedFlow()

  /**
   * Load files in the current directory
   */
  private fun scheduleThumbnails(connection: NetworkConnection, files: List<NetworkFile>) {
    thumbnailBatch?.cancel()
    thumbnailBatch = viewModelScope.launch {
      kotlinx.coroutines.flow.combine(
        appearance.showCloudThumbnails.changes(),
        appearance.showNetworkThumbnails.changes(),
        browserPreferences.showVideoThumbnails.changes(),
      ) { cloud, network, video -> (cloud || network) && video }
        .collectLatest { enabled ->
          Log.d("CloudBatch", "directory connection=${connection.id} files=${files.size} enabled=$enabled")
          cloudMetadata.scanStorage(connection, repository, enabled, "true|true")
          cloudMetadata.cacheMissingMetadata(connection, files,
            app.gyrolet.mpvrx.domain.cloud.MetadataRequestPriority.FOREGROUND, enabled)

        }
    }
  }

  /** Details observe the existing library; opening them must not enumerate storage again. */
  fun loadAnimeConnection() {
    viewModelScope.launch { _connection.value = repository.getConnectionById(connectionId) }
  }

  var animeScrollIndex: Int = 0
  var animeScrollOffset: Int = 0
  var browserListScrollIndex: Int = 0
  var browserListScrollOffset: Int = 0
  var browserGridScrollIndex: Int = 0
  var browserGridScrollOffset: Int = 0

  fun resetBrowserScroll() {
    browserListScrollIndex = 0
    browserListScrollOffset = 0
    browserGridScrollIndex = 0
    browserGridScrollOffset = 0
  }

  suspend fun refreshFiles() {
    loadFiles(forceStorageScan = true)
    directoryJob?.join()
  }

  fun loadFiles(forceStorageScan: Boolean = false, showAnimeLibrary: Boolean = false) {
    if (showAnimeLibrary && forceStorageScan && _refreshingAnime.value) return
    app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("browse.load", connectionId, currentPath, "force=$forceStorageScan")
    if (forceStorageScan && !showAnimeLibrary) cloudMetadata.cancelStorage(connectionId)
    thumbnailBatch?.cancel()
    folderScan?.cancel()
    directoryJob?.cancel()
    metadataObserver?.cancel()
    metadataProbe?.cancel()
    val generation = ++loadGeneration
    val request = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
      _isLoading.value = true
      _refreshingAnime.value = showAnimeLibrary && forceStorageScan
      _error.value = null
      var hasCachedListing = false

      try {
        val connection =
          repository.getConnectionById(connectionId)
            ?: throw Exception("Connection not found")
        _connection.value = connection
        if (!connection.isAnime) getKoin().get<app.gyrolet.mpvrx.repository.AnimeRepository>().stop(connectionId)

        val isCloud = connection.protocol == NetworkProtocol.WEBDAV || connection.protocol == NetworkProtocol.OPENLIST
        if (showAnimeLibrary && connection.isAnime && isCloud) {
          // The library observes Room directly. Start one root walk without first listing the
          // visible directory or waiting for a thumbnail preference emission.
          val scan = cloudMetadata.scanStorage(connection, repository,
            appearance.networkThumbnailsEnabled() && browserPreferences.showVideoThumbnails.get(),
            "true|true", force = forceStorageScan)
          if (scan?.await() != true && generation == loadGeneration) {
            _error.value = application.getString(app.gyrolet.mpvrx.R.string.anime_scan_incomplete)
          }
          return@launch
        }

        suspend fun publish(fileList: List<NetworkFile>, startWork: Boolean = true) {
          if (generation != loadGeneration) return
          metadataObserver?.cancel()
          metadataProbe?.cancel()
          // DLNA paths encode opaque object IDs. Do not send them through the cloud
          // metadata scanner, which treats paths as filesystem names and reorders entries.
          if (connection.protocol == NetworkProtocol.DLNA) {
            _files.value = if (DlnaPath.isOrderedContainer(NetworkPath.from(currentPath))) {
              fileList
            } else {
              fileList.sortedForNetworkBrowser(NetworkSortType.Title, SortOrder.Ascending)
            }
            return
          }
          val sorted = cloudMetadata.enrichVideos(connectionId, fileList).sortedForNetworkBrowser(NetworkSortType.Title, SortOrder.Ascending)
          _files.value = sorted
          metadataObserver = viewModelScope.launch {
            kotlinx.coroutines.flow.combine(cloudMetadata.observeVideos(connectionId, sorted),
              cloudMetadata.observeFolders(connectionId)) { videos, folders ->
              val summaries = folders.associateBy { it.path }
              videos.map { file ->
                file.withCloudFolderSummary(summaries[file.path])
              }
            }.collect { enriched ->
              if (generation == loadGeneration && _files.value != enriched) {
                app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("view.snapshot", connectionId, currentPath,
                  "files=${enriched.size} durationKnown=${enriched.count { !it.isDirectory && it.durationMs > 0 }} emptyFolders=${enriched.count { it.isDirectory && it.folderScanComplete && it.videoCount == 0 }} hideEmpty=true")
                _files.value = enriched
              }
            }
          }
          if (startWork) scheduleThumbnails(connection, sorted)
        }

        val cached = if (connection.protocol == NetworkProtocol.DLNA) null else cloudMetadata.cachedDirectory(connectionId, currentPath)
        if (cached != null) {
          val reuse = reuseCloudDirectory(connection.protocol, forceStorageScan)
          publish(cached, startWork = reuse)
          hasCachedListing = true
          // A cached listing, including an empty directory, is immediately usable.
          _isLoading.value = false
          app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("browse.cache", connectionId, currentPath, "items=${cached.size} reuse=$reuse")
          if (reuse) return@launch
        }

        repository
          .listFiles(connection, currentPath, forceRefresh = forceStorageScan || isCloud)
          .onSuccess { fileList ->
            coroutineContext.ensureActive()
            if (generation == loadGeneration) {
              if (connection.protocol != NetworkProtocol.DLNA) {
                cloudMetadata.saveDirectory(connectionId, currentPath, fileList)
                if (isCloud) {
                  cloudMetadata.scanStorage(connection, repository,
                    appearance.networkThumbnailsEnabled() && browserPreferences.showVideoThumbnails.get(),
                    "true|true", force = forceStorageScan, refreshedPath = NetworkPath.from(currentPath).value)
                }
              }
              publish(fileList)

              if (lastSearchQuery.isNotBlank()) searchIndex(lastSearchQuery, forceRefresh = forceStorageScan)
            }
          }.onFailure { e ->
            if (e is CancellationException) throw e
            coroutineContext.ensureActive()
            // Revalidation failure is not evidence of deletion. Keep the persisted snapshot
            // (also on explicit refresh), and surface the error alongside it.
            if (!hasCachedListing) _files.value = emptyList()
            _error.value = e.message ?: "Unknown error"
          }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (e: Exception) {
        coroutineContext.ensureActive()
        if (!hasCachedListing) _files.value = emptyList()
        _error.value = e.message ?: "Unknown error"
      } finally {
        if (generation == loadGeneration) {
          _isLoading.value = false
          _refreshingAnime.value = false
        }
      }
    }
    directoryJob = request
    pendingListing = request
    request.start()
  }

  private var searchJob: Job? = null
  private var lastSearchQuery = ""
  private var searchGeneration = 0L
  private val _searchResults = MutableStateFlow<List<NetworkFile>?>(null)
  val searchResults: StateFlow<List<NetworkFile>?> = _searchResults.asStateFlow()

  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  val playbackStates: StateFlow<Map<String, app.gyrolet.mpvrx.database.entities.PlaybackStateEntity>> =
    kotlinx.coroutines.flow.combine(_connection, files, _searchResults) { connection, listed, searched ->
      if (connection?.protocol !in setOf(NetworkProtocol.WEBDAV, NetworkProtocol.OPENLIST)) {
        emptyList()
      } else {
        (searched ?: listed)
          .asSequence()
          .filterNot { it.isDirectory }
          .map { app.gyrolet.mpvrx.ui.player.PlaybackIdentity.forNetwork(connectionId, it.path) }
          .distinct()
          .toList()
      }
    }.flatMapLatest { keys ->
      if (keys.isEmpty()) {
        kotlinx.coroutines.flow.flowOf(emptyMap())
      } else {
        val dao = database.videoDataDao()
        kotlinx.coroutines.flow.combine(keys.chunked(400).map { dao.observeVideoStates(it) }) { batches ->
          batches.flatMap { it }.associateBy { it.mediaTitle }
        }
      }
    }.flowOn(kotlinx.coroutines.Dispatchers.Default)
      .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), emptyMap())

  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  val folderPreviewVideos: StateFlow<Map<String, NetworkFile>> =
    kotlinx.coroutines.flow.combine(
      _connection,
      files,
      cloudMetadata.observeFolders(connectionId),
    ) { connection, listed, _ ->
      if (connection?.protocol !in setOf(NetworkProtocol.WEBDAV, NetworkProtocol.OPENLIST)) {
        emptyList()
      } else {
        listed.filter { it.isDirectory }.map { NetworkPath.from(it.path).value }.distinct()
      }
    }.flatMapLatest { folderPaths ->
      if (folderPaths.isEmpty()) {
        kotlinx.coroutines.flow.flowOf(emptyMap())
      } else {
        kotlinx.coroutines.flow.flow {
          val below = cloudMetadata.cachedFilesBelow(connectionId, currentPath)
          emit(resolveFolderPreviewVideos(folderPaths, below))
        }
      }
    }.flowOn(kotlinx.coroutines.Dispatchers.IO)
      .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), emptyMap())
  fun searchIndex(query: String, forceRefresh: Boolean = false) {
    val changed = lastSearchQuery != query
    if (!forceRefresh && !changed && searchJob?.isActive == true) return
    lastSearchQuery = query
    val generation = ++searchGeneration
    searchJob?.cancel()
    // Background directory/connection updates must not discard an already visible search.
    if (changed || query.isBlank()) _searchResults.value = null
    val connection = _connection.value ?: return
    if (connection.protocol !in setOf(NetworkProtocol.OPENLIST, NetworkProtocol.WEBDAV) || query.isBlank()) return
    searchJob = viewModelScope.launch {
      kotlinx.coroutines.delay(250)
      val trimmed = query.trim()
      app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("search.begin", connectionId, currentPath, "generation=$generation refresh=$forceRefresh queryKey=${trimmed.hashCode().toUInt().toString(16)} length=${trimmed.length}")
      val cachedSubtree = cloudMetadata.cachedFilesBelow(connectionId, currentPath)
      val localMatches = app.gyrolet.mpvrx.domain.cloud.filterLocalCloudSearch(cachedSubtree + _files.value, trimmed, currentPath)
      if (generation != searchGeneration) return@launch
      kotlinx.coroutines.coroutineScope {
        var observeJob: Job? = null
        if (localMatches.isNotEmpty()) {
          scheduleThumbnails(connection, localMatches)
          observeJob = launch {
            cloudMetadata.observeVideos(connectionId, localMatches).collect { enriched ->
              if (generation == searchGeneration) {
                _searchResults.value = enriched
                app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("search.local", connectionId, currentPath, "generation=$generation count=${enriched.size}")
              }
            }
          }
        }
        val remoteResult = repository.searchFiles(connection, currentPath, trimmed)
        if (generation != searchGeneration) {
          observeJob?.cancel()
          return@coroutineScope
        }
        remoteResult.onSuccess { indexed ->
          val combined = app.gyrolet.mpvrx.domain.cloud.mergeCloudSearchResults(indexed, localMatches, trimmed, currentPath)
          app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("search.sources", connectionId, currentPath,
            "generation=$generation api=${indexed.size} cached=${localMatches.size} merged=${combined.size} normalized=${indexed.count { app.gyrolet.mpvrx.domain.network.NetworkPath.from(it.path).value != it.path }}")
          val results = cloudMetadata.registerIndexedFiles(connectionId, combined)
          if (generation != searchGeneration) {
            observeJob?.cancel()
            return@onSuccess
          }
          scheduleThumbnails(connection, results)
          observeJob?.cancel()
          cloudMetadata.observeVideos(connectionId, results).collect { enriched ->
            if (generation == searchGeneration) {
              _searchResults.value = enriched
              app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("search.result", connectionId, currentPath, "generation=$generation count=${enriched.size}")
            }
          }
        }.onFailure { error ->
          val hasLocalIndex = cachedSubtree.isNotEmpty() || localMatches.isNotEmpty()
          app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("search.fallback", connectionId, currentPath,
            "generation=$generation cached=${localMatches.size} subtree=${cachedSubtree.size} error=${error.javaClass.simpleName}")
          if (localMatches.isEmpty() && generation == searchGeneration) {
            _searchResults.value = emptyList()
          }
          if (generation == searchGeneration && app.gyrolet.mpvrx.domain.cloud.shouldReportCloudSearchFailure(error, hasLocalIndex)) {
            _error.value = error.message
          }
        }
      }
    }
  }

  fun pauseBackgroundWork() {
    ++searchGeneration
    ++loadGeneration
    directoryJob?.cancel()
    thumbnailBatch?.cancel()
    metadataObserver?.cancel()
    metadataProbe?.cancel()
    folderScan?.cancel()
    searchJob?.cancel()
    _isLoading.value = false
    _refreshingAnime.value = false
  }

  /**
   * Play a video file
   */
  fun openMedia(file: NetworkFile) {
    app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("player.click", connectionId, file.path)
    viewModelScope.launch {
      try {
        val connection =
          repository.getConnectionById(connectionId)
            ?: throw Exception("Connection not found")

        if (file.isNetworkPlaylistFile()) {
          openM3uFile(connection, file)
        } else {
          playVideoInternal(connection, file)
        }
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (e: Exception) {
        Log.e(TAG, "Error opening network media", e)
        _error.value = e.message ?: "Unknown error"
      }
    }
  }

  private suspend fun openM3uFile(
    connection: NetworkConnection,
    file: NetworkFile,
  ) {
    val client = repository.createClient(connection.id).getOrThrow()
    val sourceUrl = NetworkPlaybackUri.create(connection.id, file.path)
    val parseResult =
      try {
        client.connect().getOrThrow()
        M3UParser.parseFromStream(
          inputStream = client.getFileStream(file.path).getOrThrow(),
          sourceUrl = sourceUrl,
          overridePlaylistName = file.name,
        )
      } finally {
        withContext(NonCancellable) { client.disconnect() }
      }

    if (M3UParser.shouldPlayHlsDirectly(parseResult)) {
      playVideoInternal(connection, file)
      return
    }

    val parsed =
      parseResult as? M3UParseResult.Success
        ?: throw IllegalArgumentException((parseResult as M3UParseResult.Error).message)
    val persistentResult =
      parsed.copy(items = parsed.items.map { item -> item.forSavedConnection(connection) })

    val playlistId =
      playlistRepository
        .createM3UPlaylistFromParsed(
          parseResult = persistentResult,
          sourceName = file.name,
        ).getOrElse { e ->
          Log.e(TAG, "Failed to create playlist from M3U content", e)
          _error.value = "Failed to import playlist: ${e.message}"
          return
        }
    _importedPlaylistId.emit(playlistId.toInt())
  }

  fun playAnimeVideo(file: NetworkFile, episodes: List<NetworkFile>) {
    viewModelScope.launch {
      try {
        val connection = _connection.value ?: repository.getConnectionById(connectionId) ?: error("Connection not found")
        val queue = if (playerPreferences.playlistMode.get()) episodes.filter { it.isPlayableNetworkVideo() } else listOf(file)
        playVideoInternal(connection, file, queue.takeIf { rows -> rows.any { it.path == file.path } })
      } catch (cancelled: CancellationException) { throw cancelled }
      catch (error: Exception) { _error.value = error.message }
    }
  }

  private fun playVideoInternal(
    connection: NetworkConnection,
    file: NetworkFile,
    explicitQueue: List<NetworkFile>? = null,
  ) {
    val playableFiles = explicitQueue?.takeIf { it.isNotEmpty() } ?: currentDirectoryPlayableFiles(file)
    val playlistIndex =
      playableFiles
        .indexOfFirst { it.path == file.path }
        .takeIf { it >= 0 }
        ?: 0
    val queueItems =
      playableFiles.map { networkFile ->
        val networkUri = NetworkPlaybackUri.create(connection.id, networkFile.path)
        PlaybackItem.fromUri(
          uri = networkUri,
          title = networkFile.name,
          artist = networkFile.artist,
          mimeType = networkFile.mimeType,
          artworkUri = networkFile.artworkUrl,
          durationSeconds = (networkFile.durationMs / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt().takeIf { it > 0 },
          networkSource = NetworkPlaybackSource(
            connection.id, networkFile.path, networkFile.size.coerceAtLeast(-1L),
          ),
        )
      }
    val launchToken = PreparedPlaybackLaunchStore.stage(
      items = queueItems,
      currentIndex = playlistIndex,
      isExplicitQueue = true,
    )
    val uri = Uri.parse(queueItems[playlistIndex].originalUri)

    val intent = Intent(Intent.ACTION_VIEW, uri)
    intent.setClass(application, PlayerActivity::class.java)
    intent.putExtra("internal_launch", true)
    intent.putExtra("launch_source", "network_stream")
    intent.putExtra(PlayerActivity.EXTRA_PREPARED_PLAYBACK_QUEUE, true)
    intent.putExtra(PlayerActivity.EXTRA_PREPARED_PLAYBACK_TOKEN, launchToken)
    intent.putExtra("title", file.name)
    intent.putExtra("filename", file.name)
    intent.putExtra("network_file_path", file.path)
    intent.putExtra("network_connection_id", connectionId)
    intent.putExtra("playlist_index", playlistIndex)
    // A "video/*" fallback for audio would suppress the audio-only player UI and prefs.
    val fallbackMimeType = if (file.isPlayableNetworkAudio()) "audio/*" else "video/*"
    intent.setDataAndType(uri, file.mimeType ?: fallbackMimeType)
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    application.startActivity(intent)
  }

  private fun currentDirectoryPlayableFiles(clickedFile: NetworkFile): List<NetworkFile> {
    return networkPlaybackQueue(
      clickedFile = clickedFile,
      directoryFiles = if (_connection.value?.protocol == NetworkProtocol.DLNA) _files.value else files.value,
      searchResults = _searchResults.value,
      protocol = _connection.value?.protocol,
      currentPath = NetworkPath.from(currentPath),
      playlistMode = playerPreferences.playlistMode.get(),
      includeAudioBrowser = browserPreferences.includeAudioBrowser.get(),
      sortType = browserPreferences.networkSortType.get(),
      sortOrder = browserPreferences.networkSortOrder.get(),
    )

  }

  private fun M3UPlaylistItem.forSavedConnection(connection: NetworkConnection): M3UPlaylistItem {
    val resource = url.substringBefore('|')
    NetworkPlaybackUri.parse(resource)?.let { reference ->
      if (reference.connectionId == connection.id) {
        return copy(url = NetworkPlaybackUri.create(connection.id, reference.path.value))
      }
    }

    val absolutePath = absoluteConnectionPath(resource, connection) ?: return copy(url = M3UParser.sanitizeSourceUrl(url))
    return copy(url = NetworkPlaybackUri.create(connection.id, absolutePath.value))
  }

  private fun absoluteConnectionPath(
    rawUri: String,
    connection: NetworkConnection,
  ): NetworkPath? =
    runCatching {
      // DLNA references are ContentDirectory IDs, not paths below the description URL.
      if (connection.protocol == NetworkProtocol.DLNA) return@runCatching null
      val uri = URI(rawUri)
      val expectedScheme =
        when (connection.protocol) {
          NetworkProtocol.SMB -> "smb"
          NetworkProtocol.FTP -> "ftp"
          NetworkProtocol.SFTP -> "sftp"
          NetworkProtocol.WEBDAV, NetworkProtocol.OPENLIST, NetworkProtocol.DLNA -> if (connection.useHttps) "https" else "http"
        }
      if (!uri.scheme.equals(expectedScheme, ignoreCase = true) ||
        !uri.host.equals(connection.host.trim('[', ']'), ignoreCase = true) ||
        uri.rawQuery != null ||
        uri.rawFragment != null
      ) {
        return@runCatching null
      }

      val actualPort = uri.port.takeIf { it >= 0 } ?: defaultPort(expectedScheme)
      if (actualPort != connection.port) return@runCatching null

      val root = NetworkPath.from(connection.path).segments
      val fullPath = uri.path.orEmpty().split('/').filter(String::isNotEmpty)
      val matchesRoot =
        root.indices.all { index ->
          val actual = fullPath.getOrNull(index) ?: return@all false
          if (connection.protocol == NetworkProtocol.SMB) actual.equals(root[index], ignoreCase = true) else actual == root[index]
        }
      if (!matchesRoot) return@runCatching null
      NetworkPath.from(fullPath.drop(root.size).joinToString("/"))
    }.getOrNull()

  private fun defaultPort(scheme: String): Int =
    when (scheme.lowercase()) {
      "smb" -> 445
      "ftp" -> 21
      "sftp" -> 22
      "https" -> 443
      else -> 80
    }

  companion object {
    private const val TAG = "NetworkBrowserVM"

    fun factory(
      application: Application,
      connectionId: Long,
      currentPath: String,
    ): ViewModelProvider.Factory =
      viewModelFactory {
        initializer {
          NetworkBrowserViewModel(application, connectionId, currentPath)
        }
      }
  }
}

internal fun NetworkFile.isPlayableNetworkVideo(): Boolean {
  if (isDirectory || isNetworkPlaylistFile()) return false
  if (mimeType?.startsWith("video/", ignoreCase = true) == true) return true

  val cleanName = name.substringBefore('?').substringBefore('#')
  val extension = cleanName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
  return extension in FileTypeUtils.VIDEO_EXTENSIONS
}

internal fun NetworkFile.isPlayableNetworkAudio(): Boolean {
  if (isDirectory || isNetworkPlaylistFile()) return false
  if (mimeType?.startsWith("audio/", ignoreCase = true) == true) return true

  val cleanName = name.substringBefore('?').substringBefore('#')
  val extension = cleanName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
  return extension in FileTypeUtils.AUDIO_EXTENSIONS
}

internal fun NetworkFile.isPlayableNetworkMedia(includeAudio: Boolean): Boolean =
  isPlayableNetworkVideo() || (includeAudio && isPlayableNetworkAudio())

internal fun NetworkFile.isNetworkPlaylistFile(): Boolean {
  val lowerName = name.lowercase()
  val lowerPath = path.substringBefore('?').substringBefore('#').lowercase()
  return lowerName.endsWith(".m3u") ||
    lowerName.endsWith(".m3u8") ||
    lowerPath.endsWith(".m3u") ||
    lowerPath.endsWith(".m3u8") ||
    mimeType in NETWORK_M3U_MIME_TYPES
}

internal fun List<NetworkFile>.sortedForNetworkBrowser(
  sortType: NetworkSortType,
  sortOrder: SortOrder,
): List<NetworkFile> {
  val directories = filter(NetworkFile::isDirectory)
  val images = filter { it.isNetworkImageFile() }
  val media = filter { !it.isDirectory && !it.isNetworkImageFile() }

  val titleComparator = Comparator<NetworkFile> { a, b ->
    val title = app.gyrolet.mpvrx.utils.sort.SortUtils.NaturalOrderComparator.DEFAULT.compare(a.name, b.name)
    if (title != 0) title else a.path.compareTo(b.path)
  }
  val comparator = when (sortType) {
    NetworkSortType.Title -> titleComparator
    NetworkSortType.Date -> compareBy<NetworkFile> { it.lastModified }.then(titleComparator)
    NetworkSortType.Size -> compareBy<NetworkFile> { it.size }.then(titleComparator)
  }
  fun List<NetworkFile>.sortedGroup(): List<NetworkFile> =
    sortedWith(if (sortOrder.isAscending) comparator else comparator.reversed())

  return directories.sortedGroup() + media.sortedGroup() + images.sortedGroup()
}

/** Cloud libraries remain video-only; DLNA music is available regardless of the local-audio toggle. */
internal fun resolveFolderPreviewVideos(
  folderPaths: List<String>,
  filesBelow: List<NetworkFile>,
): Map<String, NetworkFile> {
  if (folderPaths.isEmpty() || filesBelow.isEmpty()) return emptyMap()
  val videos =
    filesBelow.filter { file ->
      !file.isDirectory && (
        file.mimeType?.startsWith("video/", ignoreCase = true) == true ||
          app.gyrolet.mpvrx.domain.cloud.cloudMediaExtension(file.name) in FileTypeUtils.VIDEO_EXTENSIONS
      )
    }
  if (videos.isEmpty()) return emptyMap()
  val directByParent = LinkedHashMap<String, NetworkFile>()
  for (video in videos) {
    val normalized = NetworkPath.from(video.path).value
    val parent = normalized.substringBeforeLast('/').ifEmpty { "/" }
    directByParent.putIfAbsent(parent, video)
  }
  val result = LinkedHashMap<String, NetworkFile>(folderPaths.size)
  for (rawFolder in folderPaths) {
    val folder = NetworkPath.from(rawFolder).value
    val direct = directByParent[folder]
    if (direct != null) {
      result[folder] = direct
      continue
    }
    val prefix = if (folder == "/") "/" else "$folder/"
    val nested = videos.firstOrNull { NetworkPath.from(it.path).value.startsWith(prefix) }
    if (nested != null) result[folder] = nested
  }
  return result
}

internal fun networkBrowserIncludesAudio(protocol: NetworkProtocol?, includeAudioBrowser: Boolean): Boolean =
  protocol == NetworkProtocol.DLNA ||
    (includeAudioBrowser && protocol !in setOf(NetworkProtocol.WEBDAV, NetworkProtocol.OPENLIST))

/** Preserve ordered DLNA albums/playlists, but keep cloud index results and ordinary sorting intact. */
internal fun networkPlaybackQueue(
  clickedFile: NetworkFile,
  directoryFiles: List<NetworkFile>,
  searchResults: List<NetworkFile>?,
  protocol: NetworkProtocol?,
  currentPath: NetworkPath,
  playlistMode: Boolean,
  includeAudioBrowser: Boolean,
  sortType: NetworkSortType,
  sortOrder: SortOrder,
): List<NetworkFile> {
  val orderedContainer = protocol == NetworkProtocol.DLNA && DlnaPath.isOrderedContainer(currentPath)
  val includeAudio = networkBrowserIncludesAudio(protocol, includeAudioBrowser)
  if ((!orderedContainer && !playlistMode) || !clickedFile.isPlayableNetworkMedia(includeAudio)) return listOf(clickedFile)

  val playable = (searchResults ?: directoryFiles).filter { it.isPlayableNetworkMedia(includeAudio) }
  val queue = if (orderedContainer) playable else playable.sortedForNetworkBrowser(sortType, sortOrder)
  return if (queue.any { it.path == clickedFile.path }) queue else (queue + clickedFile).distinctBy(NetworkFile::path)
}
