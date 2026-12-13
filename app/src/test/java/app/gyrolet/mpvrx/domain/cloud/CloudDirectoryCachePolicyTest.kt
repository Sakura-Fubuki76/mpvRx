package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.database.entities.CloudFolderMetadataEntity
import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudDirectoryCachePolicyTest {
  @Test fun existingDirectoryIsReusableUntilExplicitRefresh() {
    for (protocol in listOf(NetworkProtocol.WEBDAV, NetworkProtocol.OPENLIST)) {
      assertTrue(reuseCloudDirectory(protocol, force = false))
      assertFalse(reuseCloudDirectory(protocol, force = true))
    }
    assertFalse(reuseCloudDirectory(NetworkProtocol.DLNA, force = false))
  }

  @Test fun manualRefreshAlwaysRechecksTheWholeTree() {
    assertTrue(reuseCloudTree(force = false, indexMatches = true, hasRootListing = true))
    assertFalse(reuseCloudTree(force = true, indexMatches = true, hasRootListing = true))
  }

  @Test fun initialIndexChangedStorageOrClearedCacheMustBeScanned() {
    assertFalse(reuseCloudTree(force = false, indexMatches = false, hasRootListing = false))
    assertFalse(reuseCloudTree(force = false, indexMatches = false, hasRootListing = true))
    assertFalse(reuseCloudTree(force = false, indexMatches = true, hasRootListing = false))
  }

  @Test fun reuseOngoingAndSuccessfulWalksButAllowRetryAfterFailure() {
    val scan = CloudDirectoryValidation()
    assertTrue(scan.canReuse())
    scan.finish(true)
    assertTrue(scan.canReuse())
    val partial = CloudDirectoryValidation()
    partial.finish(false)
    assertFalse(partial.canReuse())
    val cancelled = CloudDirectoryValidation()
    cancelled.result.cancel()
    assertFalse(cancelled.canReuse())
  }

  private val folder = NetworkFile("series", "/series", 0, true)
  private val summary = CloudFolderMetadataEntity(1, "/series", 360_000, 4096, 12, 2, true, 1_000_000)

  @Test fun savedSummaryRemainsDisplayableRegardlessOfAge() {
    val now = System.currentTimeMillis()
    for (ageInDays in listOf(1L, 7L, 30L, 365L)) {
      val persisted = summary.copy(updatedAt = now - ageInDays * 24 * 60 * 60_000L)
      val displayed = folder.withCloudFolderSummary(persisted)
      assertTrue(displayed.folderScanComplete)
      assertEquals(12, displayed.videoCount)
      assertEquals(4096L, displayed.size)
      assertEquals(360_000L, displayed.durationMs)
      assertEquals("/series", displayed.path)
    }
  }

  @Test fun lastKnownEmptyFolderDoesNotBecomeUnknownWithAge() {
    val empty = summary.copy(videoCount = 0, totalDurationMs = 0, totalSize = 0)
    val displayed = folder.withCloudFolderSummary(empty)
    assertTrue(displayed.folderScanComplete)
    assertEquals(0, displayed.videoCount)
  }

  @Test fun knownChangesStillInvalidateCompleteness() {
    val invalidated = summary.copy(scanComplete = false, updatedAt = 0)
    val displayed = folder.withCloudFolderSummary(invalidated)
    assertFalse(displayed.folderScanComplete)
    assertEquals(12, displayed.videoCount)
  }

  @Test fun missingSummaryDoesNotPretendTheFolderIsEmpty() {
    assertSame(folder, folder.withCloudFolderSummary(null))
    assertFalse(folder.folderScanComplete)
  }

  @Test fun folderSummaryNeverReplacesVideoMetadata() {
    val video = folder.copy(isDirectory = false, size = 99, durationMs = 200)
    assertSame(video, video.withCloudFolderSummary(summary))
  }
}
