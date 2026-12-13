package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.database.entities.CloudFolderMetadataEntity
import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import kotlinx.coroutines.CompletableDeferred

/** A saved listing (including an empty one) stays usable until the user requests a refresh. */
internal fun reuseCloudDirectory(protocol: NetworkProtocol, force: Boolean): Boolean =
  !force && (protocol == NetworkProtocol.WEBDAV || protocol == NetworkProtocol.OPENLIST)

/** The index marker is written only after a complete walk. A cleared database needs a new walk. */
internal fun reuseCloudTree(force: Boolean, indexMatches: Boolean, hasRootListing: Boolean): Boolean =
  !force && indexMatches && hasRootListing

/** Directory validation finishes independently of the much longer metadata queue. */
internal class CloudDirectoryValidation {
  val result = CompletableDeferred<Boolean>()
  @Volatile private var succeeded = false

  fun finish(complete: Boolean) {
    succeeded = complete
    result.complete(complete)
  }

  fun canReuse(): Boolean = !result.isCompleted || succeeded
}

/** A completed snapshot stays displayable until an observed directory change invalidates it. */
internal fun NetworkFile.withCloudFolderSummary(summary: CloudFolderMetadataEntity?): NetworkFile =
  if (isDirectory && summary != null) copy(
    videoCount = summary.videoCount,
    size = summary.totalSize,
    durationMs = summary.totalDurationMs,
    folderScanComplete = summary.scanComplete,
  ) else this
