package app.gyrolet.mpvrx.repository

import app.gyrolet.mpvrx.domain.cloud.CloudTrace
import app.gyrolet.mpvrx.domain.cloud.withCloudFolderSummary
import android.media.MediaMetadataRetriever
import app.gyrolet.mpvrx.database.dao.CloudMetadataDao
import app.gyrolet.mpvrx.database.entities.CloudDirectoryItemEntity
import app.gyrolet.mpvrx.database.entities.CloudDirectoryStateEntity
import app.gyrolet.mpvrx.database.entities.CloudVideoMetadataEntity
import app.gyrolet.mpvrx.data.network.proxy.NetworkStreamingProxy
import app.gyrolet.mpvrx.domain.cloud.probeVideoDurationMs
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.cloud.CloudDirectoryValidation
import app.gyrolet.mpvrx.domain.cloud.reuseCloudTree
import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.network.NetworkPath
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import app.gyrolet.mpvrx.utils.storage.FileTypeUtils
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/** Cloud state is isolated from local File-based metadata and its maintenance rules. */
class CloudMetadataRepository(
  private val dao: CloudMetadataDao,
  httpClient: OkHttpClient,
  private val keyframes: app.gyrolet.mpvrx.domain.cloud.CloudKeyframeExtractor,
  context: android.content.Context,
) {
  private val indexVersions = context.getSharedPreferences("cloud_index_versions", android.content.Context.MODE_PRIVATE)
  private val http = httpClient.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
  private val workers = Semaphore(2)
  private val mediaConcurrency = app.gyrolet.mpvrx.domain.cloud.cloudMediaConcurrency()
  private val metadataQueue = app.gyrolet.mpvrx.domain.cloud.MetadataWorkQueue(mediaConcurrency, foregroundWorkers = if (mediaConcurrency > 1) 1 else 0, backgroundAllowed = { app.gyrolet.mpvrx.domain.cloud.cloudBackgroundAllowed() })
  private val locks = Array(64) { Mutex() }

  private val storageScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
  private data class StorageScan(val revision: String, val job: kotlinx.coroutines.Job, val directories: CloudDirectoryValidation)
  private val storageScans = java.util.concurrent.ConcurrentHashMap<Long, StorageScan>()
  private val _scanningConnections = MutableStateFlow<Set<Long>>(emptySet())
  val scanningConnections: StateFlow<Set<Long>> = _scanningConnections.asStateFlow()
  private val probeFailureCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
  private val durationRefreshLock = Any()
  private val pendingDurationFolders = mutableMapOf<Long, MutableSet<String>>()
  private val durationRefreshJobs = mutableMapOf<Long, kotlinx.coroutines.Job>()

  /** Survives directory navigation; starts at the connection root, not the visible folder. */
  @Synchronized
  fun scanStorage(connection: NetworkConnection, network: NetworkRepository, includeThumbnails: Boolean,
    strategy: String = "", force: Boolean = false,
    refreshedPath: String? = null): Deferred<Boolean>? {
    if (connection.protocol !in setOf(app.gyrolet.mpvrx.domain.network.NetworkProtocol.WEBDAV, app.gyrolet.mpvrx.domain.network.NetworkProtocol.OPENLIST)) return null
    val revision = "${connection.copy(lastConnected = 0, name = "", autoConnect = false).hashCode()}|$includeThumbnails|$strategy"
    val indexKey = "completeTree.v2.${connection.id}"
    val indexIdentity = app.gyrolet.mpvrx.domain.cloud.cloudIndexIdentity(connection)
    val revalidateTree = indexVersions.getString(indexKey, null) != indexIdentity
    val previous = storageScans[connection.id]
    if (!force && previous?.revision == revision && previous.directories.canReuse()) {
      CloudTrace.event("storage.skip", connection.id, detail = "reason=${if (!previous.directories.result.isCompleted) "running" else "indexed"}")
      return previous.directories.result
    }
    CloudTrace.event("storage.schedule", connection.id, detail = "thumbnails=$includeThumbnails force=$force treeUpgrade=$revalidateTree replacing=${previous != null}")
    previous?.job?.cancel()
    val directories = CloudDirectoryValidation()
    lateinit var job: kotlinx.coroutines.Job
    job = storageScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
      try {
        android.util.Log.d("CloudBatch", "storage start connection=${connection.id}")
        val discovered = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var fileCount = 0
        val metadataComplete = java.util.concurrent.atomic.AtomicBoolean(true)
        suspend fun processBatch(batch: List<NetworkFile>) {
          if (!cacheMissingMetadata(connection, batch,
              app.gyrolet.mpvrx.domain.cloud.MetadataRequestPriority.BACKGROUND, includeThumbnails)) metadataComplete.set(false)
        }
        val enumerationComplete = app.gyrolet.mpvrx.domain.cloud.streamStorageMetadata<NetworkFile>(
          enumerate = enumerate@ { submit ->
            fun video(file: NetworkFile) = !file.isDirectory && (file.mimeType?.startsWith("video/") == true ||
              app.gyrolet.mpvrx.domain.cloud.cloudMediaExtension(file.name) in FileTypeUtils.VIDEO_EXTENSIONS)
            fun revision(file: NetworkFile) = "${file.path}|${file.size}|${file.lastModified}"
            val persisted = cachedFilesBelow(connection.id, "/")
            val warm = persisted.filter(::video)
            warm.forEach { discovered.add(revision(it)) }
            // Repair legacy 'complete' trees before a large warm metadata queue can delay indexing.
            // Cached rows remain available to the UI throughout this one-time validation.
            if (!revalidateTree && !force) submit(warm)
            CloudTrace.event("storage.warm", connection.id, detail = "cachedVideos=${warm.size}")
            if (reuseCloudTree(force, indexMatches = !revalidateTree, hasRootListing = dao.getDirectoryState(connection.id, "/") != null)) {
              fileCount = persisted.size
              directories.finish(true)
              CloudTrace.event("storage.index.skip", connection.id, detail = "reason=persistent_tree videos=${warm.size}")
              return@enumerate true
            }
            // Initial indexing and explicit refresh both check all descendants, even if
            // the parent listing looks unchanged.
            if (storageScans[connection.id]?.job === job) {
              _scanningConnections.update { it + connection.id }
            }
            val complete =
              try {
                scanFolders(connection, listOf("/"), network, refreshedPath) { listed ->
                  val videos = listed.filter { video(it) && discovered.add(revision(it)) }
                  submit(videos)
                }
              } finally {
                if (storageScans[connection.id]?.job === job) {
                  _scanningConnections.update { it - connection.id }
                }
              }
            if (complete) indexVersions.edit().putString(indexKey, indexIdentity).apply()
            directories.finish(complete)
            val files = cachedFilesBelow(connection.id, "/")
            fileCount = files.size
            // Retain offline cached work for directories whose refreshed listing failed.
            submit(files.filter { video(it) && (revalidateTree || force || discovered.add(revision(it))) })
            CloudTrace.event("storage.enumerated", connection.id, detail = "files=$fileCount complete=$complete streaming=true")
            complete
          },
          process = { batch -> processBatch(batch) },
          consumers = mediaConcurrency,
        )
        // Retry missing rows after the initial pass, with increasing delay; never re-enumerate.
        var retry = 0
        while (!metadataComplete.get() && retry < 2) {
          kotlinx.coroutines.delay(30_000L shl retry)
          retry++
          metadataComplete.set(true)
          CloudTrace.event("storage.metadata.retry", connection.id, detail = "attempt=$retry")
          app.gyrolet.mpvrx.domain.cloud.streamStorageMetadata<NetworkFile>(
            enumerate = { submit -> submit(cachedFilesBelow(connection.id, "/")); true },
            process = { batch -> processBatch(batch) }, consumers = mediaConcurrency,
          )
        }
        CloudTrace.event("storage.finished", connection.id, detail = "directoriesComplete=$enumerationComplete metadataComplete=${metadataComplete.get()} files=$fileCount retries=$retry")
        android.util.Log.d("CloudBatch", "storage complete connection=${connection.id} files=$fileCount enumerationComplete=$enumerationComplete")
      } catch (cancelled: CancellationException) {
        CloudTrace.event("storage.cancelled", connection.id)
        throw cancelled
      } catch (error: Exception) {
        CloudTrace.event("storage.failed", connection.id, detail = "error=${error.javaClass.simpleName}")
        android.util.Log.w("CloudBatch", "Storage scan failed; retaining cache", error)
      }
    }
    job.invokeOnCompletion { cause ->
      if (cause is CancellationException) directories.result.cancel(cause)
      else directories.result.complete(false)
      if (storageScans[connection.id]?.job === job) {
        _scanningConnections.update { it - connection.id }
      }
    }
    storageScans[connection.id] = StorageScan(revision, job, directories)
    job.start()
    return directories.result
  }

  fun cancelStorage(connectionId: Long) {
    storageScans.remove(connectionId)?.job?.cancel()
    _scanningConnections.update { it - connectionId }
  }

  internal suspend fun cachedDirectory(connectionId: Long, rawPath: String): List<NetworkFile>? = withContext(Dispatchers.IO) {
    val path = NetworkPath.from(rawPath).value
    if (dao.getDirectoryState(connectionId, path) == null) return@withContext null
    dao.getDirectory(connectionId, path).map {
      NetworkFile(it.name, it.path, it.size, it.isDirectory, it.lastModified, it.mimeType)
    }
  }

  suspend fun saveDirectory(connectionId: Long, rawPath: String, files: List<NetworkFile>, fromScan: Boolean = false) = withContext(Dispatchers.IO) {
    val path = NetworkPath.from(rawPath).value
    val items = files.map {
      CloudDirectoryItemEntity(connectionId, path, NetworkPath.from(it.path).value,
        it.name, it.size, it.lastModified, it.isDirectory, it.mimeType)
    }
    val changed = !fromScan && dao.getDirectory(connectionId, path).toSet() != items.toSet()
    dao.replaceDirectory(
      CloudDirectoryStateEntity(connectionId, path, System.currentTimeMillis()),
      items,
    )
    if (changed) {
      cancelStorage(connectionId)
      CloudTrace.event("directory.changed", connectionId, path, "items=${items.size} scanInvalidated=true")
    }
  }

  suspend fun cachedFilesBelow(connectionId: Long, path: String): List<NetworkFile> = withContext(Dispatchers.IO) {
    dao.getFilesBelow(connectionId, NetworkPath.from(path).value).map {
      NetworkFile(it.name, it.path, it.size, it.isDirectory, it.lastModified, it.mimeType)
    }
  }

  fun observeVideos(connectionId: Long, files: List<NetworkFile>): Flow<List<NetworkFile>> {
    if (files.isEmpty()) return flowOf(emptyList())
    val paths = files.map { NetworkPath.from(it.path).value }.distinct()
    return combine(paths.chunked(400).map { dao.observeVideos(connectionId, it) }) { batches ->
      batches.flatMap { it }.associateBy { it.path }
    }.map { byPath ->
      files.map { file ->
        val entry = byPath[NetworkPath.from(file.path).value]
        if (entry != null && entry.matches(file)) file.copy(durationMs = entry.durationMs.takeIf { it > 0 } ?: file.durationMs, width = entry.width.takeIf { it > 0 } ?: file.width, height = entry.height.takeIf { it > 0 } ?: file.height, fps = entry.fps, videoCodec = entry.videoCodec, hasEmbeddedSubtitles = entry.hasEmbeddedSubtitles, subtitleCodec = entry.subtitleCodec) else file
      }
    }.distinctUntilChanged()
  }

  suspend fun enrichVideos(connectionId: Long, files: List<NetworkFile>): List<NetworkFile> {
    val summaries = observeFolders(connectionId).first().associateBy { it.path }
    return observeVideos(connectionId, files).first().map { file ->
      file.withCloudFolderSummary(summaries[file.path])
    }
  }

  private val librarySnapshots = java.util.concurrent.ConcurrentHashMap<Triple<Long, String, Boolean>, kotlinx.coroutines.flow.StateFlow<List<NetworkFile>>>()

  private val libraryStreams = java.util.concurrent.ConcurrentHashMap<Triple<Long, String, Boolean>, kotlinx.coroutines.flow.SharedFlow<List<NetworkFile>>>()

  /** Replay actual Room results, without emitting a synthetic empty library before the disk read. */
  fun observeLibraryData(connectionId: Long, rawPath: String, videosOnly: Boolean = false): kotlinx.coroutines.flow.SharedFlow<List<NetworkFile>> {
    val key = Triple(connectionId, NetworkPath.from(rawPath).value, videosOnly)
    return libraryStreams.getOrPut(key) {
      val rows = dao.observeLibrary(connectionId, key.second, videosOnly)
      val source = if (videosOnly) rows.map { items -> items to emptyList<app.gyrolet.mpvrx.database.entities.CloudFolderMetadataEntity>() }
        else combine(rows, observeFolders(connectionId)) { items, folders -> items to folders }
      source.map { (items, folders) ->
        val summaries = folders.associateBy { it.path }
        items.map { row ->
          val item = row.item
          NetworkFile(item.name, item.path, item.size, item.isDirectory,
            item.lastModified, item.mimeType, row.durationMs, row.width, row.height,
            fps = row.fps, videoCodec = row.videoCodec, hasEmbeddedSubtitles = row.hasEmbeddedSubtitles, subtitleCodec = row.subtitleCodec)
            .withCloudFolderSummary(summaries[item.path])
        }
      }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .shareIn(storageScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), replay = 1)
    }
  }

  fun observeLibrary(connectionId: Long, rawPath: String, videosOnly: Boolean = false): kotlinx.coroutines.flow.StateFlow<List<NetworkFile>> {
    val key = Triple(connectionId, NetworkPath.from(rawPath).value, videosOnly)
    return librarySnapshots.getOrPut(key) {
      observeLibraryData(connectionId, rawPath, videosOnly)
        .stateIn(storageScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), emptyList())
    }
  }

  fun observeFolders(connectionId: Long) = dao.observeFolders(connectionId).distinctUntilChanged()

  fun observeStorageSummaries(connectionIds: List<Long>): Flow<Map<Long, CloudStorageSummary>> {
    val ids = connectionIds.distinct()
    if (ids.isEmpty()) return flowOf(emptyMap())
    return combine(dao.observeRootFolders(ids), dao.observeVideoCounts(ids)) { roots, counts ->
      val rootById = roots.associateBy { it.connectionId }
      val countById = counts.associate { it.connectionId to it.videoCount }
      ids.mapNotNull { id ->
        val root = rootById[id]
        val indexedVideos = countById[id] ?: 0
        if (root == null && indexedVideos == 0) {
          null
        } else {
          id to CloudStorageSummary(
            videoCount = maxOf(root?.videoCount ?: 0, indexedVideos),
            folderCount = root?.folderCount ?: 0,
            totalSize = root?.totalSize ?: 0L,
            totalDurationMs = root?.totalDurationMs ?: 0L,
            scanComplete = root?.scanComplete == true,
            updatedAt = root?.updatedAt ?: 0L,
          )
        }
      }.toMap()
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
  }

  suspend fun registerIndexedFiles(connectionId: Long, files: List<NetworkFile>): List<NetworkFile> = withContext(Dispatchers.IO) {
    // OpenList search omits modified timestamps; absence must not invalidate a listed file's version.
    val resolved = files.map { file ->
      val current = dao.getItem(connectionId, NetworkPath.from(file.path).value)
      if (current != null && current.size == file.size && file.lastModified == 0L)
        file.copy(lastModified = current.lastModified)
      else file
    }
    dao.insertItems(resolved.map { file ->
      val path = NetworkPath.from(file.path)
      val parent = NetworkPath.from(path.segments.dropLast(1).joinToString("/"))
      CloudDirectoryItemEntity(connectionId, parent.value, path.value, file.name, file.size, file.lastModified, file.isDirectory, file.mimeType)
    })
    enrichVideos(connectionId, resolved)
  }

  private suspend fun scanFolders(connection: NetworkConnection, paths: List<String>, network: NetworkRepository,
    refreshedPath: String?, onListed: suspend (List<NetworkFile>) -> Unit): Boolean {
    val scanner = app.gyrolet.mpvrx.domain.cloud.CloudFolderScanner(connection.id, { path ->
      val current = network.getConnectionById(connection.id)
      if (current == null || current.isDeleted || current.copy(lastConnected = 0, name = "", autoConnect = false) !=
        connection.copy(lastConnected = 0, name = "", autoConnect = false)) throw CancellationException("Storage settings changed")
      // Only the visible directory fetched from the server by this same request can be reused.
      if (path == refreshedPath) {
        cachedDirectory(connection.id, path)?.let { cached ->
          CloudTrace.event("directory.already_refreshed", connection.id, path, "items=${cached.size}")
          onListed(cached)
          return@CloudFolderScanner Result.success(cached)
        }
      }
      CloudTrace.event("directory.begin", connection.id, path, "forceRefresh=true bypassCache=true")
      network.listFiles(connection, path, forceRefresh = true).also { result ->
        CloudTrace.event("directory.result", connection.id, path,
          "success=${result.isSuccess} items=${result.getOrNull()?.size ?: 0} error=${result.exceptionOrNull()?.javaClass?.simpleName ?: "none"}")
        currentCoroutineContext().ensureActive()
        result.getOrNull()?.let { saveDirectory(connection.id, path, it, fromScan = true); onListed(it) }
      }
    }, {
      dao.putScannedFolder(it)
      CloudTrace.event("folder.summary", connection.id, it.path, "videos=${it.videoCount} complete=${it.scanComplete} empty=${it.scanComplete && it.videoCount == 0}")
    }, parallelism = when (connection.protocol) {
      NetworkProtocol.WEBDAV, NetworkProtocol.OPENLIST -> 4
      else -> 1
    })
    val complete = paths.map { scanner.scan(it).scanComplete }.all { it }
    // Each visited directory already has its persisted duration sum. Only ancestors outside
    // these subtrees need reconciliation; a full-tree scan therefore refreshes just the root.
    paths.forEach { dao.refreshFolderDurations(connection.id, NetworkPath.from(it).value, includeAncestors = true) }
    return complete
  }

  /** yume's complete-directory entry point: preload, skip completed rows, then submit all pending items. */
  internal suspend fun cacheMissingMetadata(connection: NetworkConnection, files: List<NetworkFile>,
    priority: app.gyrolet.mpvrx.domain.cloud.MetadataRequestPriority, includeThumbnails: Boolean) = withContext(Dispatchers.IO) {
    val videos = files.filter { !it.isDirectory && (it.mimeType?.startsWith("video/") == true ||
      it.name.substringAfterLast('.', "").lowercase() in FileTypeUtils.VIDEO_EXTENSIONS) }.distinctBy { it.path }
    val cached = videos.map { NetworkPath.from(it.path).value }.chunked(400).flatMap { dao.getVideos(connection.id, it) }.associateBy { it.path }
    val thumbnails = org.koin.java.KoinJavaComponent.get<app.gyrolet.mpvrx.domain.thumbnail.ThumbnailRepository>(app.gyrolet.mpvrx.domain.thumbnail.ThumbnailRepository::class.java)
    val pending = videos.filter { file ->
      val entry = cached[NetworkPath.from(file.path).value]
      entry == null || !entry.matches(file) || entry.durationMs <= 0 || entry.technicalVersion < 1 || (includeThumbnails && !thumbnails.isNetworkThumbnailCached(connection, file))
    }
    val done = java.util.concurrent.atomic.AtomicInteger()
    val ready = java.util.concurrent.atomic.AtomicInteger()
    CloudTrace.event("batch.begin", connection.id, detail = "priority=$priority videos=${videos.size} pending=${pending.size} thumbnails=$includeThumbnails")
    android.util.Log.d("CloudBatch", "yume batch connection=${connection.id} priority=$priority total=${videos.size} needed=${pending.size}")
    if (priority == app.gyrolet.mpvrx.domain.cloud.MetadataRequestPriority.FOREGROUND) {
      metadataQueue.promote(pending.map { "${connection.id}|${it.path}" }.toSet())
    }
    metadataQueue.process(pending, key = { "${connection.id}|${it.path}" }, priority = priority) { file ->
      try {
        probe(connection, file)
        val bitmap = if (includeThumbnails) thumbnails.getThumbnailForNetworkPath(file.path, 480, 300, connection, file.size, file.mimeType, file.lastModified,
          backgroundWork = priority == app.gyrolet.mpvrx.domain.cloud.MetadataRequestPriority.BACKGROUND) else null
        val metadata = dao.getVideo(connection.id, NetworkPath.from(file.path).value)
        val durationReady = metadata?.matches(file) == true && metadata.durationMs > 0
        val success = durationReady && (!includeThumbnails || bitmap != null)
        if (success) ready.incrementAndGet()
        CloudTrace.event("metadata.result", connection.id, file.path, "durationReady=$durationReady thumbnailReady=${bitmap != null} priority=$priority")
        success
      } catch (cancelled: CancellationException) { throw cancelled }
      catch (error: Exception) {
        CloudTrace.event("metadata.failed", connection.id, file.path, "error=${error.javaClass.simpleName}")
        android.util.Log.w("CloudBatch", "Metadata item failed", error); false
      }
      finally {
        val count = done.incrementAndGet()
        if (count % 10 == 0 || count == pending.size) android.util.Log.d("CloudBatch", "yume progress connection=${connection.id} priority=$priority completed=$count/${pending.size}")
      }
    }
    CloudTrace.event("batch.end", connection.id, detail = "priority=$priority processed=${done.get()} ready=${ready.get()} pending=${pending.size}")
    flushFolderDurationRefreshes(connection.id)
    ready.get() == pending.size
  }

  suspend fun probeMissing(connection: NetworkConnection, files: List<NetworkFile>) = coroutineScope {
    files.filter { !it.isDirectory && (it.mimeType?.startsWith("video/") == true ||
      it.name.substringAfterLast('.', "").lowercase() in FileTypeUtils.VIDEO_EXTENSIONS) }
      .chunked(8).forEach { batch ->
        batch.map { file -> async(Dispatchers.IO) { workers.withPermit { probe(connection, file) } } }.awaitAll()
      }
  }

  private suspend fun probe(connection: NetworkConnection, file: NetworkFile) {
    val path = NetworkPath.from(file.path).value
    val failureKey = "${connection.id}|$path|${file.size}|${file.lastModified}"
    val lock = locks[((connection.id.hashCode() * 31 + path.hashCode()) and Int.MAX_VALUE) % locks.size]
    lock.withLock {
      val cached = dao.getVideo(connection.id, path)
      if (cached != null && cached.matches(file) && cached.durationMs > 0 && cached.technicalVersion >= 1) {
        probeFailureCounts.remove(failureKey)
        if (file.width > 0 || file.height > 0) publish(connection.id, path, file.size, file.lastModified, 0, file.width, file.height, System.currentTimeMillis())
        return
      }
      // Retry incomplete rows with exponential backoff (30s -> 1m -> 2m -> ... -> 30m).
      val failures = probeFailureCounts[failureKey] ?: 1
      val cooldownMs = (PROBE_BASE_COOLDOWN_MS shl (failures - 1).coerceIn(0, 6)).coerceAtMost(PROBE_MAX_COOLDOWN_MS)
      if (cached != null && cached.matches(file) && System.currentTimeMillis() - cached.updatedAt < cooldownMs) return
      if (cached != null && !cached.matches(file)) {
        probeFailureCounts.remove(failureKey)
        publish(connection.id, path, file.size, file.lastModified, 0, 0, 0, 0)
      }
      val proxy = NetworkStreamingProxy.getInstance()
      val streamId = "metadata_${UUID.randomUUID()}"
      try {
        // Proxy owns credential resolution; requests never persist an authenticated URL.
        // Disable 8 MiB chunk prefetch for short header/metadata probes.
        val url = proxy.registerStream(streamId, connection, path, file.size, file.mimeType ?: "application/octet-stream", cacheChunks = false)
        val extension = app.gyrolet.mpvrx.domain.cloud.cloudMediaExtension(file.name)
        val key = app.gyrolet.mpvrx.domain.cloud.cloudMediaKey(connection, path, file.size, file.lastModified)
        var technical: app.gyrolet.mpvrx.domain.cloud.CloudTechnicalMetadata? = null
        var duration = probeVideoDurationMs(url, http, extension, onHeader = {
          technical = app.gyrolet.mpvrx.domain.cloud.parseCloudTechnicalMetadata(it)
        }) { keyframes.extractDurationMs(it, key, extension) } ?: cached?.takeIf { it.matches(file) }?.durationMs ?: 0
        if (technical == null) technical = keyframes.cachedTechnicalMetadata(key)
        if (duration <= 0 && keyframes.supports(extension)) duration = keyframes.extractDurationMs(url, key, extension) ?: 0
        var width = 0
        var height = 0
        if (duration > 0) {
          currentCoroutineContext().ensureActive()
          probeFailureCounts.remove(failureKey)
          publish(connection.id, path, file.size, file.lastModified, duration, technical?.width ?: file.width, technical?.height ?: file.height, System.currentTimeMillis(), technical)
        } else {
          withTimeoutOrNull(10_000) {
            runInterruptible(Dispatchers.IO) {
              val retriever = MediaMetadataRetriever()
              try {
                retriever.setDataSource(url, emptyMap<String, String>())
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                technical = app.gyrolet.mpvrx.domain.cloud.CloudTechnicalMetadata(width, height,
                  retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 0f)
              } finally {
                retriever.release()
              }
            }
          }
          currentCoroutineContext().ensureActive()
          if (duration > 0) probeFailureCounts.remove(failureKey)
          else probeFailureCounts.merge(failureKey, 1) { prev, inc -> (prev + inc).coerceAtMost(8) }
          publish(connection.id, path, file.size, file.lastModified, duration, width, height, System.currentTimeMillis(), technical)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        probeFailureCounts.merge(failureKey, 1) { prev, inc -> (prev + inc).coerceAtMost(8) }
        publish(connection.id, path, file.size, file.lastModified, 0, 0, 0, System.currentTimeMillis())
      } finally {
        proxy.unregisterStream(streamId)
      }
    }
  }

  suspend fun publish(connectionId: Long, path: String, size: Long, modified: Long,
    duration: Long, width: Int, height: Int, updatedAt: Long = System.currentTimeMillis(), technical: app.gyrolet.mpvrx.domain.cloud.CloudTechnicalMetadata? = null) {
    val normalized = NetworkPath.from(path).value
    dao.mergeCurrentVideo(connectionId, normalized, size, modified, duration, width, height, updatedAt,
      technical?.fps ?: 0f, technical?.videoCodec.orEmpty(), technical?.hasEmbeddedSubtitles ?: false,
      technical?.subtitleCodec.orEmpty(), if (technical != null) 1 else 0)
    if (technical != null) CloudTrace.event("metadata.technical", connectionId, normalized,
      "width=$width height=$height fps=${technical.fps} codec=${technical.videoCodec} subtitles=${technical.hasEmbeddedSubtitles}")
    if (duration > 0) scheduleFolderDurationRefresh(connectionId, normalized)
  }

  private fun scheduleFolderDurationRefresh(connectionId: Long, filePath: String) {
    val folder = filePath.substringBeforeLast('/').ifEmpty { "/" }
    synchronized(durationRefreshLock) {
      pendingDurationFolders.getOrPut(connectionId) { linkedSetOf() }.add(folder)
      if (durationRefreshJobs[connectionId]?.isActive != true) {
        startFolderDurationJobLocked(connectionId)
      }
    }
  }

  private fun startFolderDurationJobLocked(connectionId: Long) {
    durationRefreshJobs[connectionId] = storageScope.launch {
      try {
        kotlinx.coroutines.delay(FOLDER_DURATION_COALESCE_MS)
        flushFolderDurationRefreshes(connectionId)
      } finally {
        val self = currentCoroutineContext()[kotlinx.coroutines.Job]
        synchronized(durationRefreshLock) {
          if (durationRefreshJobs[connectionId] === self) durationRefreshJobs.remove(connectionId)
          if (pendingDurationFolders[connectionId]?.isNotEmpty() == true && durationRefreshJobs[connectionId]?.isActive != true) {
            startFolderDurationJobLocked(connectionId)
          }
        }
      }
    }
  }

  internal suspend fun flushFolderDurationRefreshes(connectionId: Long) {
    while (true) {
      val batch = synchronized(durationRefreshLock) {
        pendingDurationFolders.remove(connectionId)?.toList().orEmpty()
      }
      if (batch.isEmpty()) break
      for (folder in coalesceDurationRefreshFolders(batch)) {
        dao.refreshFolderDurations(connectionId, folder, includeAncestors = true)
      }
    }
  }

  private fun CloudVideoMetadataEntity.matches(file: NetworkFile): Boolean =
    size == file.size && lastModified == file.lastModified

  companion object {
    private const val FOLDER_DURATION_COALESCE_MS = 1_500L
    private const val PROBE_BASE_COOLDOWN_MS = 30_000L
    private const val PROBE_MAX_COOLDOWN_MS = 30 * 60_000L

    internal fun coalesceDurationRefreshFolders(folders: Collection<String>): List<String> {
      val unique = folders.map { NetworkPath.from(it).value }.distinct()
      return unique.filter { candidate ->
        unique.none { other -> other != candidate && (candidate == "/" || other.startsWith("$candidate/")) }
      }
    }
  }
}

data class CloudStorageSummary(
  val videoCount: Int,
  val folderCount: Int,
  val totalSize: Long,
  val totalDurationMs: Long,
  val scanComplete: Boolean,
  val updatedAt: Long,
)
