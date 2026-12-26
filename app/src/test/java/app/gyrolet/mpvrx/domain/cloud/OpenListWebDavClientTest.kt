package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.data.network.client.*
import app.gyrolet.mpvrx.domain.network.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class OpenListWebDavClientTest {
  private fun connection(id: Long) = NetworkConnection(id, "storage", NetworkProtocol.WEBDAV, "example.test", 80, path = "/prefix/dav/mount")
  private class Fake(private val available: Boolean, private val size: Long = 100L) : NetworkClient {
    var failedDirectory: String? = null
    var timeoutDirectory: String? = null
    var connects = 0
    var streamConnects = 0
    var connectedState = true
    var lists = 0
    val forcedPaths = mutableListOf<String>()
    var listing: ((String, Boolean) -> List<NetworkFile>)? = null
    var streams = 0
    var sizes = 0
    var searches = 0
    override suspend fun getFileSize(path: String): Result<Long> {
      sizes++
      return if (available) Result.success(size) else Result.failure(IllegalStateException("No API"))
    }
    override suspend fun searchFiles(path: String, query: String): Result<List<NetworkFile>> {
      searches++
      return if (available) Result.success(listOf(NetworkFile("video.mp4", "$path/video.mp4", 100, false)))
      else Result.failure(IllegalStateException("No API"))
    }
    override suspend fun connect(): Result<Unit> { connects++; connectedState = true; return Result.success(Unit) }
    override suspend fun connectForStream(): Result<Unit> { streamConnects++; connectedState = true; return Result.success(Unit) }
    override suspend fun disconnect() { connectedState = false }
    override fun isConnected() = connectedState
    override suspend fun listFiles(path: String, forceRefresh: Boolean): Result<List<NetworkFile>> {
      if (forceRefresh) forcedPaths.add(path)
      listing?.let { return Result.success(it(path, forceRefresh)) }
      return listFiles(path)
    }
    override suspend fun listFiles(path: String): Result<List<NetworkFile>> {
      lists++
      if (path == timeoutDirectory) return Result.failure(java.net.SocketTimeoutException("timed out"))
      return if (available && path != failedDirectory) Result.success(listOf(NetworkFile("video.mp4", "$path/video.mp4", 100, false))) else Result.failure(IllegalStateException("No API"))
    }
    override suspend fun getFileStream(path: String, offset: Long): Result<InputStream> {
      streams++
      return if (available) Result.success(ByteArrayInputStream(byteArrayOf(1))) else Result.failure(IllegalStateException("expired"))
    }
    override suspend fun getFileUri(path: String): Result<android.net.Uri> = Result.failure(UnsupportedOperationException())
  }
  @Test fun mapsDavStorageRootToApiRoot() {
    assertEquals("/mount", OpenListWebDavClient.apiConnection(connection(71)).path)
    assertEquals("/", OpenListWebDavClient.apiConnection(connection(71).copy(path = "/dav")).path)
  }
  @Test fun unavailableApiFallsBackAndDoesNotRepeatProbe() = runBlocking {
    val dav = Fake(true); val api = Fake(false)
    val client = OpenListWebDavClient(connection(72), dav, api)
    assertTrue(client.listFiles("/").isSuccess)
    assertTrue(client.listFiles("/next").isSuccess)
    assertEquals(1, api.lists); assertEquals(2, dav.lists)
    assertTrue(client.getFileStream("/video.mp4", 0).isSuccess)
    assertEquals(1, dav.streams)
  }
  @Test fun forcedWalkFindsNewEpisodeWithUnchangedParentAndWarmServerCache() = runBlocking {
    val api = Fake(true)
    var episodes = 1
    val show = NetworkFile("show", "/show", 0, true)
    api.listing = { path, force ->
      if (path == "/") listOf(show)
      else (1..if (force) episodes else 1).map { NetworkFile("$it.mkv", "/show/$it.mkv", 10, false) }
    }
    val client = OpenListWebDavClient(connection(83), Fake(false), api)
    suspend fun walk(force: Boolean) = CloudFolderScanner(83, { client.listFiles(it, force) }, {}, parallelism = 4).scan("/")
    assertEquals(1, walk(true).videoCount)
    episodes++
    assertEquals(1, walk(false).videoCount)
    assertEquals(2, walk(true).videoCount)
    assertEquals(listOf("/", "/show", "/", "/show"), api.forcedPaths)
  }

  @Test fun forcedRootRecoversFromFailedDiscoveryAndRefreshesNestedEpisodes() = runBlocking {
    val dav = Fake(true)
    val api = Fake(true).apply { timeoutDirectory = "/" }
    val client = OpenListWebDavClient(connection(81), dav, api)
    client.listFiles("/").getOrThrow()
    api.timeoutDirectory = null
    client.listFiles("/series").getOrThrow()
    assertEquals(1, api.lists)
    client.listFiles("/", true).getOrThrow()
    client.listFiles("/series", true).getOrThrow()
    assertEquals(listOf("/", "/series"), api.forcedPaths)
    assertEquals(2, dav.lists)
  }

  @Test fun plainDavDoesNotProbeEveryDescendantOfAForcedWalk() = runBlocking {
    val dav = Fake(true)
    val api = Fake(false)
    val client = OpenListWebDavClient(connection(82), dav, api)
    client.listFiles("/").getOrThrow()
    client.listFiles("/", true).getOrThrow()
    client.listFiles("/series", true).getOrThrow()
    assertEquals(listOf("/"), api.forcedPaths)
    assertEquals(3, dav.lists)
  }

  @Test fun identifiedOpenListStreamsThroughApi() = runBlocking {
    val dav = Fake(true); val api = Fake(true)
    val client = OpenListWebDavClient(connection(73), dav, api)
    assertTrue(client.listFiles("/").isSuccess)
    client.getFileStream("/video.mp4", 0).getOrThrow().close()
    assertEquals(1, api.streams); assertEquals(0, dav.streams)
  }
  @Test fun sizeUsesApiEvenBeforeDirectoryDiscovery() = runBlocking {
    val dav = Fake(false); val api = Fake(true, 1246971922L)
    val client = OpenListWebDavClient(connection(74), dav, api)
    assertEquals(1246971922L, client.getFileSize("/video.mkv").getOrThrow())
    assertEquals(1, api.sizes); assertEquals(0, dav.sizes)
  }
  @Test fun failedAndInvalidApiSizesFallBackToDav() = runBlocking {
    for ((id, api) in listOf(75L to Fake(false), 76L to Fake(true, -1L))) {
      val dav = Fake(true, 500L)
      assertEquals(500L, OpenListWebDavClient(connection(id), dav, api).getFileSize("/video.mkv").getOrThrow())
      assertEquals(1, api.sizes); assertEquals(1, dav.sizes)
    }
  }
  @Test fun knownNonOpenListServerSkipsApiSizeProbe() = runBlocking {
    val dav = Fake(true); val api = Fake(false)
    val client = OpenListWebDavClient(connection(77), dav, api)
    client.listFiles("/").getOrThrow()
    assertEquals(100L, client.getFileSize("/video.mkv").getOrThrow())
    assertEquals(0, api.sizes); assertEquals(1, dav.sizes)
  }
  @Test fun failedChildListingDoesNotDisableIdentifiedApiAcrossSessions() = runBlocking {
    val dav = Fake(true); val api = Fake(true)
    val connection = connection(78)
    val client = OpenListWebDavClient(connection, dav, api)
    client.listFiles("/").getOrThrow()
    api.failedDirectory = "/deleted-child"
    client.listFiles("/deleted-child", true).getOrThrow()
    assertEquals(1, dav.lists)
    val reopened = OpenListWebDavClient(connection, dav, api)
    assertEquals(100L, reopened.getFileSize("/video.mp4").getOrThrow())
    reopened.getFileStream("/video.mp4", 0).getOrThrow().close()
    reopened.listFiles("/next").getOrThrow()
    assertEquals(1, api.sizes); assertEquals(0, dav.sizes)
    assertEquals(1, api.streams); assertEquals(0, dav.streams)
    assertEquals(3, api.lists)
  }

  @Test fun timeoutOnIdentifiedOpenListDoesNotFallBackToDav() = runBlocking {
    val dav = Fake(true); val api = Fake(true)
    val client = OpenListWebDavClient(connection(79), dav, api)
    client.listFiles("/").getOrThrow()
    api.timeoutDirectory = "/slow"
    val result = client.listFiles("/slow")
    assertTrue(result.isFailure)
    assertTrue(result.exceptionOrNull() is java.net.SocketTimeoutException)
    assertEquals(0, dav.lists)
  }

  @Test fun connectForStreamSkipsDavConnectOnceOpenListIsIdentified() = runBlocking {
    val dav = Fake(true).apply { connectedState = false }
    val api = Fake(true).apply { connectedState = false }
    val conn = connection(80)
    OpenListWebDavClient(conn, dav, api).listFiles("/").getOrThrow()
    val proxyClient = OpenListWebDavClient(conn, dav, api)
    assertTrue(proxyClient.connectForStream().isSuccess)
    assertTrue(proxyClient.isConnected())
    assertEquals(0, dav.connects)
    assertEquals(1, api.streamConnects)
  }

  @Test fun knownNonOpenListServerSkipsApiSearchProbe() = runBlocking {
    val dav = Fake(true)
    val api = Fake(false)
    val client = OpenListWebDavClient(connection(84), dav, api)
    client.listFiles("/").getOrThrow()
    val result = client.searchFiles("/", "video")
    assertTrue(result.isFailure)
    assertTrue(result.exceptionOrNull() is UnsupportedOperationException)
    assertEquals(0, api.searches)
  }
}
