package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.database.entities.CloudFolderMetadataEntity
import app.gyrolet.mpvrx.domain.network.NetworkFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class CloudFolderScannerTest {
  @Test fun slowFirstShowDoesNotBlockLaterShowsOrExceedListingLimit() = runBlocking {
    val release = CompletableDeferred<Unit>()
    val reachedLast = CompletableDeferred<Unit>()
    var inFlight = 0
    var peak = 0
    val scanner = CloudFolderScanner(1, { path ->
      peak = maxOf(peak, ++inFlight)
      try {
        if (path in setOf("/1", "/2", "/3")) release.await()
        if (path == "/10") reachedLast.complete(Unit)
        Result.success(if (path == "/") (1..10).map { NetworkFile("$it", "/$it", 0, true) }
          else listOf(NetworkFile("ep.mkv", "$path/ep.mkv", 1, false)))
      } finally {
        inFlight--
      }
    }, {}, parallelism = 4)
    val walk = async { scanner.scan("/") }
    withTimeout(3000) { reachedLast.await() }
    release.complete(Unit)
    assertEquals(10, walk.await().videoCount)
    assertEquals(4, peak)
  }

  @Test fun countsNestedVideosAndPersistsCompleteEmptyFolders() = runBlocking {
    val saved = mutableMapOf<String, CloudFolderMetadataEntity>()
    val scanner = CloudFolderScanner(4, { path -> Result.success(when (path) {
      "/" -> listOf(NetworkFile("nested", "/nested", 0, true), NetworkFile("empty", "/empty", 0, true))
      "/nested" -> listOf(NetworkFile("movie.mkv", "/nested/movie.mkv", 100, false, durationMs = 5000))
      else -> emptyList()
    }) }, { saved[it.path] = it })
    val summary = scanner.scan("/")
    assertEquals(1, summary.videoCount)
    assertEquals(100L, summary.totalSize)
    assertEquals(5000L, summary.totalDurationMs)
    assertTrue(summary.scanComplete)
    assertEquals(0, saved["/empty"]!!.videoCount)
    assertTrue(saved["/empty"]!!.scanComplete)
  }

  @Test fun failureOrScanBudgetNeverProvesEmpty() = runBlocking {
    val scanner = CloudFolderScanner(1, { Result.failure(IllegalStateException("offline")) }, {})
    assertFalse(scanner.scan("/").scanComplete)
    val bounded = CloudFolderScanner(1, { Result.success(listOf(NetworkFile("sub", "/sub", 0, true))) }, {}, maxDirectories = 1)
    assertFalse(bounded.scan("/").scanComplete)
  }
  @Test fun rescanningDoesNotPublishAnEmptyIntermediateSummary() = runBlocking {
    val published = mutableListOf<CloudFolderMetadataEntity>()
    val scanner = CloudFolderScanner(1, {
      assertTrue(published.isEmpty())
      Result.success(listOf(NetworkFile("movie.mp4", "/movie.mp4", 100, false, durationMs = 5000)))
    }, { published.add(it) })
    scanner.scan("/")
    assertEquals(1, published.size)
    assertEquals(1, published.single().videoCount)
    assertEquals(5000L, published.single().totalDurationMs)
  }

  @Test fun failedRefreshDoesNotEraseAnExistingSummary() = runBlocking {
    val published = mutableListOf<CloudFolderMetadataEntity>()
    val scanner = CloudFolderScanner(1, { Result.failure(IllegalStateException("offline")) }, { published.add(it) })
    assertFalse(scanner.scan("/").scanComplete)
    assertTrue(published.isEmpty())
  }

}
