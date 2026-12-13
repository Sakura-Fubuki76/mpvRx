package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.database.entities.CloudFolderMetadataEntity
import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.network.NetworkPath
import app.gyrolet.mpvrx.utils.storage.FileTypeUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** A failed, cancelled, cyclic or bounded scan cannot prove that a subtree is empty. */
class CloudFolderScanner(
  private val connectionId: Long,
  private val list: suspend (String) -> Result<List<NetworkFile>>,
  private val save: suspend (CloudFolderMetadataEntity) -> Unit,
  private val maxDirectories: Int = 5000,
  private val parallelism: Int = 1,
) {
  private val visited = mutableSetOf<String>()
  private val listings = Semaphore(parallelism)

  suspend fun scan(rawPath: String, depth: Int = 0): CloudFolderMetadataEntity {
    currentCoroutineContext().ensureActive()
    val path = NetworkPath.from(rawPath).value
    val empty = CloudFolderMetadataEntity(connectionId, path, 0, 0, 0, 0, false, System.currentTimeMillis())
    if (depth >= 64 || !synchronized(visited) { visited.size < maxDirectories && visited.add(path) }) return empty
    val items = try { listings.withPermit { list(path).getOrThrow() } } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { return empty }
    val videos = items.filter { !it.isDirectory && (it.mimeType?.startsWith("video/") == true ||
      cloudMediaExtension(it.name) in FileTypeUtils.VIDEO_EXTENSIONS) }
    val folders = items.filter { it.isDirectory }
    // Queue siblings before descending into slow extras. Only a listing holds a permit,
    // never a parent waiting for its children.
    val children = if (parallelism == 1 || folders.size < 2) {
      folders.map { scan(it.path, depth + 1) }
    } else coroutineScope {
      folders.map { folder ->
        async(start = CoroutineStart.UNDISPATCHED) { scan(folder.path, depth + 1) }
      }.awaitAll()
    }
    val summary = empty.copy(
      videoCount = videos.size + children.sumOf { it.videoCount },
      totalSize = videos.sumOf { it.size.coerceAtLeast(0) } + children.sumOf { it.totalSize },
      totalDurationMs = videos.sumOf { it.durationMs } + children.sumOf { it.totalDurationMs },
      folderCount = children.size + children.sumOf { it.folderCount },
      scanComplete = children.all { it.scanComplete },
      updatedAt = System.currentTimeMillis(),
    )
    save(summary)
    return summary
  }
}
