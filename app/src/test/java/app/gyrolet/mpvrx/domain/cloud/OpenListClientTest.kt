package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.data.network.client.OpenListClient
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class OpenListClientTest {
  @Test fun fileSizeRequiresAnExplicitNonnegative64BitValue() = runBlocking {
    for ((data, expected) in listOf(
      "{\"size\":3000000000}" to 3000000000L,
      "{\"size\":0}" to 0L,
      "{}" to null,
      "{\"size\":-1}" to null,
      "{\"size\":\"unknown\"}" to null,
    )) {
      val client = OpenListClient(connection.copy(isAnonymous = true), OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
          .body("{\"code\":200,\"data\":$data}".toResponseBody()).build()
      }.build())
      val result = client.getFileSize("/video.mkv")
      if (expected == null) assertTrue(result.isFailure) else assertEquals(expected, result.getOrThrow())
    }
  }
  private val connection = NetworkConnection(id = 10, name = "test", protocol = NetworkProtocol.OPENLIST,
    host = "example.test", port = 80, username = "alice", password = "secret", path = "/mount")

  @Test fun refreshesRejectedTokenAndKeepsPathsRelative() = runBlocking {
    var logins = 0
    var lists = 0
    val client = OpenListClient(connection, OkHttpClient.Builder().addInterceptor { chain ->
      val request = chain.request()
      val body = when (request.url.encodedPath) {
        "/api/auth/login" -> """{"code":200,"data":{"token":"token${++logins}"}}"""
        "/api/fs/list" -> {
          lists++
          if (request.header("Authorization") == "token1") """{"code":401}"""
          else """{"code":200,"data":{"total":1,"content":[{"name":"a #%.mkv","size":3000000000,"is_dir":false,"modified":"2026-01-01T00:00:00Z"}]}}"""
        }
        else -> error("Unexpected endpoint")
      }
      Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(body.toResponseBody()).build()
    }.build())
    val file = client.listFiles("/movies").getOrThrow().single()
    assertEquals("/movies/a #%.mkv", file.path)
    assertEquals(3000000000L, file.size)
    assertEquals(2, logins)
    assertEquals(2, lists)
    assertTrue(file.lastModified > 0)
  }

  @Test fun rotatesSignedAddressesWithoutForwardingApiToken() = runBlocking {
    var resolves = 0
    val client = OpenListClient(connection.copy(isAnonymous = true), OkHttpClient.Builder().addInterceptor { chain ->
      val request = chain.request()
      var code = 200
      val body = if (request.url.host == "example.test") {
        """{"code":200,"data":{"raw_url":"https://cdn.test/video?sign=${++resolves}"}}"""
      } else {
        assertNull(request.header("Authorization"))
        if (resolves == 1) { code = 403; "expired" } else "video"
      }
      Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("OK")
        .body(body.toResponseBody()).build()
    }.build())
    assertEquals("video", client.getFileStream("/video.mkv").getOrThrow().use { it.readBytes().toString(Charsets.UTF_8) })
    assertEquals(2, resolves)
  }

  @Test fun rejectsSearchResultsOutsideConfiguredStorage() = runBlocking {
    val client = OpenListClient(connection.copy(isAnonymous = true), OkHttpClient.Builder().addInterceptor { chain ->
      Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body("""{"code":200,"data":{"total":1,"content":[{"parent":"/other","name":"x.mp4"}]}}""".toResponseBody()).build()
    }.build())
    assertTrue(client.searchFiles("/", "x").isFailure)
  }

  @Test fun fileRevisionAndSignedExtensionUseStableIdentity() {
    assertNotEquals(cloudMediaKey(connection, "/movie.mp4", 1, 2), cloudMediaKey(connection, "/movie.mp4", 2, 2))
    assertNotEquals(cloudMediaKey(connection, "/movie.mp4", 1, 2), cloudMediaKey(connection, "/movie.mp4", 1, 3))
    assertEquals(
      cloudMediaKey(null, "https://example.test/movie.mp4?sign=old", 1, 2),
      cloudMediaKey(null, "https://example.test/movie.mp4?sign=new", 1, 2),
    )
    assertEquals("mp4", cloudMediaExtension("https://example.test/movie.mp4?sign=123"))
  }

  @Test fun missingDirectoryDataCannotConfirmDeletion() = runBlocking {
    suspend fun listing(data: String) = OpenListClient(connection.copy(isAnonymous = true),
      OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
          .body("""{"code":200,"data":$data}""".toResponseBody()).build()
      }.build()).listFiles("/", true)

    assertTrue(listing("null").isFailure)
    assertTrue(listing("""{"content":[]}""").isFailure)
    assertTrue(listing("""{"total":1,"content":null}""").isFailure)
    assertTrue(listing("""{"total":0,"content":"invalid"}""").isFailure)
    assertTrue(listing("""{"total":0,"content":null}""").getOrThrow().isEmpty())
    assertTrue(listing("""{"total":0,"content":[]}""").getOrThrow().isEmpty())
  }
  @Test fun thumbnailRefreshesExpiredCdnAddressWithoutApiCredentials() = runBlocking {
    var resolves = 0
    val client = OpenListClient(connection, OkHttpClient.Builder().addInterceptor { chain ->
      val request = chain.request()
      var code = 200
      val body = when {
        request.url.encodedPath == "/api/auth/login" -> """{"code":200,"data":{"token":"private-token"}}"""
        request.url.host == "example.test" -> {
          assertEquals("private-token", request.header("Authorization"))
          """{"code":200,"data":{"thumb_512":"https://cdn.test/cover?sign=${++resolves}"}}"""
        }
        else -> {
          assertNull(request.header("Authorization"))
          if (resolves == 1) { code = 403; "expired" } else "image"
        }
      }
      Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("OK")
        .body(body.toResponseBody()).build()
    }.build())
    assertEquals("image", client.getThumbnailBytes("/video.mp4").getOrThrow()!!.toString(Charsets.UTF_8))
    assertEquals(2, resolves)
  }

  @Test fun cancellingListFilesCancelsUnderlyingHttpCall() = runBlocking {
    val entered = CompletableDeferred<Unit>()
    val exited = CompletableDeferred<Unit>()
    val cancelled = AtomicBoolean(false)
    val http = OkHttpClient.Builder().addInterceptor { chain ->
      val call = chain.call()
      entered.complete(Unit)
      try {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!call.isCanceled() && System.nanoTime() < deadline) {
          try {
            Thread.sleep(10)
          } catch (_: InterruptedException) {
            // Blocking sockets ignore thread interrupts; only OkHttp Call.cancel() aborts them.
          }
        }
        cancelled.set(call.isCanceled())
      } finally {
        exited.complete(Unit)
      }
      throw java.io.IOException("Canceled")
    }.build()
    val client = OpenListClient(connection.copy(isAnonymous = true), http)
    val job = async { client.listFiles("/") }
    withTimeout(3_000) { entered.await() }
    job.cancel()
    withTimeout(3_000) { job.join() }
    withTimeout(3_000) { exited.await() }
    assertTrue(job.isCancelled)
    assertTrue(cancelled.get())
  }

  @Test fun connectForStreamSkipsRootListing() = runBlocking {
    var calls = 0
    val client = OpenListClient(connection.copy(isAnonymous = true), OkHttpClient.Builder().addInterceptor { chain ->
      calls++
      Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body("""{"code":200,"data":{"total":0,"content":[]}}""".toResponseBody()).build()
    }.build())
    assertTrue(client.connectForStream().isSuccess)
    assertTrue(client.isConnected())
    assertEquals(0, calls)
  }

  @Test fun cachesDirectUrlAcrossSizeAndRangesAndRefreshesOnExpiryOrRejection() = runBlocking {
    var now = 1_000L
    var resolves = 0
    var rejectSign1 = false
    val client = OpenListClient(
      connection = connection.copy(isAnonymous = true),
      http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        if (request.url.host == "example.test") {
          resolves++
          Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("""{"code":200,"data":{"size":10,"raw_url":"https://cdn.test/video?sign=$resolves"}}""".toResponseBody()).build()
        } else {
          val sign = request.url.queryParameter("sign")
          if (rejectSign1 && sign == "1") {
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(410).message("Gone")
              .body("expired".toResponseBody()).build()
          } else {
            val range = request.header("Range")
            if (range != null) {
              val offset = range.removePrefix("bytes=").substringBefore('-').toLong()
              Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                .header("Content-Range", "bytes $offset-9/10")
                .body("0123456789".substring(offset.toInt()).toResponseBody()).build()
            } else {
              Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("0123456789".toResponseBody()).build()
            }
          }
        }
      }.build(),
      clockMs = { now },
    )

    // Size + initial stream + subsequent ranged seek share one fs/get within TTL.
    assertEquals(10L, client.getFileSize("/video.mkv").getOrThrow())
    assertEquals("0123456789", client.getFileStream("/video.mkv", 0).getOrThrow().use { it.readBytes().toString(Charsets.UTF_8) })
    assertEquals("456789", client.getFileStream("/video.mkv", 4).getOrThrow().use { it.readBytes().toString(Charsets.UTF_8) })
    assertEquals(1, resolves)

    // When CDN rejects the cached signed URL (410), client evicts cache and resolves once.
    rejectSign1 = true
    assertEquals("6789", client.getFileStream("/video.mkv", 6).getOrThrow().use { it.readBytes().toString(Charsets.UTF_8) })
    assertEquals(2, resolves)

    // After TTL elapses, next request resolves a fresh signed URL.
    now += OpenListClient.RAW_URL_CACHE_TTL_MS + 1L
    assertEquals("89", client.getFileStream("/video.mkv", 8).getOrThrow().use { it.readBytes().toString(Charsets.UTF_8) })
    assertEquals(3, resolves)
  }

}
