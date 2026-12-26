package app.gyrolet.mpvrx.ui.browser.networkstreaming

import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.preferences.FolderViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudViewModeTest {
  private fun file(path: String, directory: Boolean = false) = NetworkFile(path.substringAfterLast('/'), path, 100, directory)
  private val files = listOf(file("/anime", true), file("/anime/season", true),
    file("/anime/season/ep1.mkv"), file("/anime/movie.mp4"), file("/loose.mp4"),
    file("/images", true), file("/images/cover.jpg"), file("/song.flac"), file("/empty", true))

  @Test fun treeKeepsImmediateFoldersAndVideos() {
    assertEquals(listOf("/anime", "/loose.mp4", "/images", "/empty"),
      cloudFilesForViewMode(files, "/", FolderViewMode.FileManager).map { it.path })
  }
  @Test fun libraryIncludesDescendantVideosWithoutFoldersImagesOrAudio() {
    assertEquals(listOf("/anime/season/ep1.mkv", "/anime/movie.mp4", "/loose.mp4"),
      cloudFilesForViewMode(files, "/", FolderViewMode.MediaLibrary).map { it.path })
  }
  @Test fun folderModeFlattensVideoContainingAlbumsAndKeepsLooseVideos() {
    assertEquals(listOf("/anime", "/anime/season", "/loose.mp4"),
      cloudFilesForViewMode(files, "/", FolderViewMode.AlbumView).map { it.path })
  }
  @Test fun nestedLibraryDoesNotEscapeItsFolderOrMatchSimilarPrefixes() {
    assertEquals(listOf("/anime/season/ep1.mkv", "/anime/movie.mp4"),
      cloudFilesForViewMode(files + file("/anime-other/ep2.mp4"), "/anime", FolderViewMode.MediaLibrary).map { it.path })
  }
  @Test fun changingModesPreservesKnownMetadataAndStablePaths() {
    val video = file("/anime/season/ep1.mkv").copy(durationMs = 120_000, width = 1920, height = 1080)
    for (mode in FolderViewMode.entries) {
      assertEquals(video, cloudFilesForViewMode(listOf(video), "/anime/season", mode).single())
    }
  }

  @Test fun resolvesDirectAndNestedFolderPreviewVideosWithoutPrefixCollisions() {
    val below = listOf(
      file("/series/season1/ep1.mkv"),
      file("/movies/poster.jpg"),
      file("/movies/feature.mp4"),
      file("/movies/extras/bonus.mkv"),
      file("/series-extra/ep9.mkv"),
    )
    val previews = resolveFolderPreviewVideos(
      folderPaths = listOf("/series", "/movies", "/empty"),
      filesBelow = below,
    )
    assertEquals("/series/season1/ep1.mkv", previews["/series"]?.path)
    assertEquals("/movies/feature.mp4", previews["/movies"]?.path)
    assertEquals(null, previews["/empty"])
  }

  @Test fun formatsCloudStorageAddressOmittingDefaultPortsAndRootSlash() {
    val httpsDefault = app.gyrolet.mpvrx.domain.network.NetworkConnection(
      id = 1,
      name = "NAS",
      protocol = app.gyrolet.mpvrx.domain.network.NetworkProtocol.WEBDAV,
      host = "nas.example.com",
      port = 443,
      path = "/dav/Anime",
      useHttps = true,
    )
    val httpDefaultRoot = httpsDefault.copy(port = 80, path = "/", useHttps = false)
    val customPort = httpsDefault.copy(port = 5244, path = "/dav", useHttps = false)
    assertEquals("nas.example.com/dav/Anime", formatCloudStorageAddress(httpsDefault))
    assertEquals("nas.example.com", formatCloudStorageAddress(httpDefaultRoot))
    assertEquals("nas.example.com:5244/dav", formatCloudStorageAddress(customPort))
  }

  @Test fun sessionShuffledCandidatesStayStableWithinSessionAndVaryAcrossSeeds() {
    val candidates = (1..20).map { "item-$it" }
    val first = pickSessionShuffled(candidates, seed = 42L, connectionId = 7L)
    val second = pickSessionShuffled(candidates, seed = 42L, connectionId = 7L)
    val nextLaunch = pickSessionShuffled(candidates, seed = 99L, connectionId = 7L)
    assertEquals(first, second)
    assertEquals(candidates.toSet(), first.toSet())
    assertTrue(first != nextLaunch)
  }
}
