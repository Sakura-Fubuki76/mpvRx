package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.domain.network.NetworkFile
import org.junit.Assert.*
import org.junit.Test

class CloudSearchResultsTest {
  @Test fun emptyIndexRetainsKnownMatchesButNotUnrelatedCachedFiles() {
    val match = NetworkFile("Episode.mkv", "/anime/Episode.mkv", 100, false)
    val unrelated = NetworkFile("Other.mkv", "/anime/Other.mkv", 100, false)
    assertEquals(listOf(match), mergeCloudSearchResults(emptyList(), listOf(match, unrelated), " episode "))
  }
  @Test fun normalizedDuplicateUsesFreshApiVersion() {
    val cached = NetworkFile("Episode.mkv", "anime/Episode.mkv", 100, false)
    val fresh = cached.copy(path = "/anime/Episode.mkv", size = 200, lastModified = 1000)
    assertEquals(listOf(fresh), mergeCloudSearchResults(listOf(fresh), listOf(cached), "Episode"))
  }

  @Test fun localSearchMatchesNestedFolderNameWithoutMatchingParentBasePath() {
    val inMatchingSubfolder = NetworkFile("EP01.mkv", "/Movies/Conan/EP01.mkv", 100, false)
    val inUnrelatedSubfolder = NetworkFile("EP01.mkv", "/Movies/Other/EP01.mkv", 100, false)
    assertEquals(
      listOf(inMatchingSubfolder),
      filterLocalCloudSearch(listOf(inMatchingSubfolder, inUnrelatedSubfolder), "conan", basePath = "/Movies"),
    )
    assertEquals(
      emptyList<NetworkFile>(),
      filterLocalCloudSearch(listOf(inMatchingSubfolder, inUnrelatedSubfolder), "movies", basePath = "/Movies"),
    )
  }

  @Test fun remoteSearchFailureOnlyReportsWhenSupportedAndNoLocalIndexExists() {
    assertFalse(shouldReportCloudSearchFailure(UnsupportedOperationException("Server search is unavailable"), hasLocalIndex = false))
    assertFalse(shouldReportCloudSearchFailure(IllegalStateException("timeout"), hasLocalIndex = true))
    assertTrue(shouldReportCloudSearchFailure(IllegalStateException("timeout"), hasLocalIndex = false))
  }
}
