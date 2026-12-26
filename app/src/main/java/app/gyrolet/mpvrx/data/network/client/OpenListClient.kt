package app.gyrolet.mpvrx.data.network.client

import android.net.Uri
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.network.NetworkPath
import app.gyrolet.mpvrx.network.SharedHttpClient
import java.io.FilterInputStream
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** OpenList API addresses stay private to the client; playback and subtitles use the existing proxy. */
class OpenListClient(
  private val connection: NetworkConnection,
  private val http: OkHttpClient = SharedHttpClient.derive { callTimeout(0, TimeUnit.SECONDS) },
  private val tokenStore: OpenListTokenStore? = null,
  private val apiPrefix: String = "",
  private val apiHttp: OkHttpClient = http.newBuilder().callTimeout(45, TimeUnit.SECONDS).build(),
  private val clockMs: () -> Long = System::currentTimeMillis,
) : NetworkClient {
  private data class CachedFileInfo(
    val rawUrl: String,
    val headers: List<Pair<String, String>>,
    val size: Long?,
    val fetchedAtMs: Long,
  )
  private val fileInfoCache = java.util.concurrent.ConcurrentHashMap<String, CachedFileInfo>()
  private val json = Json { ignoreUnknownKeys = true }
  private val loginMutex = Mutex()
  @Volatile private var token: String? = null
  @Volatile private var connected = false
  private val origin = HttpUrl.Builder().scheme(if (connection.useHttps) "https" else "http")
    .host(connection.host.trim().removePrefix("[").removeSuffix("]")).port(connection.port).addPathSegments(apiPrefix.trim('/')).build()
  private val root = NetworkPath.from(connection.path)

  private fun fullPath(path: String): String = NetworkPath.from(root.value + "/" + NetworkPath.from(path).relative).value
  private fun relativePath(path: String): NetworkPath {
    val parsed = NetworkPath.from(path)
    require(parsed.segments.take(root.segments.size) == root.segments) { "Search result outside connection root" }
    return NetworkPath.from(parsed.segments.drop(root.segments.size).joinToString("/"))
  }

  private suspend fun <T> result(block: suspend () -> T): Result<T> = try {
    Result.success(block())
  } catch (cancelled: CancellationException) { throw cancelled }
  catch (error: Exception) { Result.failure(error) }

  override suspend fun connect(): Result<Unit> = result {
    listFiles("/").getOrThrow()
    connected = true
  }
  override suspend fun connectForStream(): Result<Unit> {
    connected = true
    return Result.success(Unit)
  }
  override suspend fun disconnect() { connected = false; token = null; fileInfoCache.clear() }
  override fun isConnected(): Boolean = connected
  override val supportsSearch: Boolean get() = true

  override suspend fun listFiles(path: String): Result<List<NetworkFile>> = listFiles(path, false)

  override suspend fun listFiles(path: String, forceRefresh: Boolean): Result<List<NetworkFile>> = result {
    val directory = NetworkPath.from(path)
    val files = linkedMapOf<String, NetworkFile>()
    var page = 1
    do {
      val data = api("fs/list", buildJsonObject {
        put("path", fullPath(path)); put("password", ""); put("page", page); put("per_page", 200); put("refresh", forceRefresh && page == 1)
      })
      // A malformed success response must not erase a previously indexed subtree.
      val total = (data["total"] as? JsonPrimitive)?.longOrNull
      check(total != null && total >= 0) { "Invalid OpenList directory total" }
      val items = when (val content = data["content"]) {
        is JsonArray -> content
        null, kotlinx.serialization.json.JsonNull -> {
          check(total == 0L) { "Missing OpenList directory content" }
          JsonArray(emptyList())
        }
        else -> error("Invalid OpenList directory content")
      }
      val before = files.size
      items.forEach { item ->
        val obj = item.jsonObject
        val child = directory.child(obj.string("name"))
        files[child.value] = obj.file(child)
      }
      if (files.size >= total) break
      // Some servers cap per_page below the requested size. A short page with more
      // advertised entries must never be committed as a complete directory.
      check(files.size > before) { "Incomplete OpenList directory listing" }
      check(page++ < 10_000) { "OpenList pagination exceeded limit" }
    } while (true)
    files.values.toList()
  }

  override suspend fun searchFiles(path: String, query: String): Result<List<NetworkFile>> = result {
    val files = linkedMapOf<String, NetworkFile>()
    var page = 1
    do {
      val data = api("fs/search", buildJsonObject {
        put("parent", fullPath(path)); put("keywords", query); put("scope", 2)
        put("page", page); put("per_page", 200); put("password", "")
      })
      val items = data["content"] as? JsonArray ?: JsonArray(emptyList())
      items.forEach { item ->
        val obj = item.jsonObject
        val raw = obj.string("fullPath").ifBlank { NetworkPath.from(obj.string("parent")).child(obj.string("name")).value }
        val relative = relativePath(raw)
        files[relative.value] = obj.file(relative)
      }
      if (items.isEmpty() || files.size >= data.long("total") || items.size < 200) break
      check(page++ < 10_000) { "OpenList search pagination exceeded limit" }
    } while (true)
    files.values.toList()
  }

  override suspend fun getFileSize(path: String): Result<Long> = result {
    val cachedSize = cachedFileInfo(fullPath(path))?.size
    val size = cachedSize ?: resolveAndCacheFileInfo(path).size
    require(size != null && size >= 0L) { "OpenList did not provide a valid file size" }
    size
  }
  override suspend fun getThumbnailBytes(path: String): Result<ByteArray?> = result {
    repeat(2) { attempt ->
      val data = get(path)
      val raw = sequenceOf("thumb_512", "thumb_1024", "thumb").map { data.string(it) }.firstOrNull { it.isNotBlank() }
        ?: return@result null
      var url = origin.resolve(raw)?.takeIf { it.scheme in setOf("http", "https") } ?: return@result null
      if (raw.startsWith('/') && data.string("sign").isNotBlank() && url.queryParameter("sign") == null) {
        url = url.newBuilder().addQueryParameter("sign", data.string("sign")).build()
      }
      val request = Request.Builder().url(url)
      if (url.host == origin.host && url.port == origin.port && url.scheme == origin.scheme) {
        authorization()?.let { request.header("Authorization", it) }
      }
      val response = openCancellable(apiHttp, request.build())
      response.use {
        if (it.code in setOf(401, 403) && attempt == 0) return@use
        if (!it.isSuccessful) return@result null
        val bytes = withContext(Dispatchers.IO) { runInterruptible { it.body.byteStream().readNBytes(8 * 1024 * 1024 + 1) } }
        check(bytes.size <= 8 * 1024 * 1024) { "OpenList thumbnail response too large" }
        return@result bytes
      }
    }
    null
  }
  private suspend fun get(path: String) = api("fs/get", buildJsonObject { put("path", fullPath(path)); put("password", "") })

  override suspend fun getFileUri(path: String): Result<Uri> = result {
    val builder = origin.newBuilder().addPathSegment("d")
    NetworkPath.from(fullPath(path)).segments.forEach(builder::addPathSegment)
    Uri.parse(builder.build().toString())
  }

  private fun cachedFileInfo(key: String): CachedFileInfo? =
    fileInfoCache[key]?.takeIf { clockMs() - it.fetchedAtMs < RAW_URL_CACHE_TTL_MS }

  private suspend fun resolveAndCacheFileInfo(path: String): CachedFileInfo {
    val key = fullPath(path)
    val data = get(path)
    val raw = data.string("raw_url")
    val headers =
      (data["header"] as? JsonObject)?.mapNotNull { (name, value) ->
        if (name.equals("Host", true) || name.equals("Range", true)) {
          null
        } else {
          (value as? JsonPrimitive)?.contentOrNull?.let { name to it }
        }
      }.orEmpty()
    val size = (data["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }
    val info = CachedFileInfo(raw, headers, size, clockMs())
    if (fileInfoCache.size >= RAW_URL_CACHE_MAX_ENTRIES) {
      val now = clockMs()
      fileInfoCache.entries.removeIf { now - it.value.fetchedAtMs >= RAW_URL_CACHE_TTL_MS }
      if (fileInfoCache.size >= RAW_URL_CACHE_MAX_ENTRIES) fileInfoCache.clear()
    }
    fileInfoCache[key] = info
    return info
  }

  override suspend fun getFileStream(path: String, offset: Long): Result<InputStream> = result {
    require(offset >= 0)
    val key = fullPath(path)
    var stream: InputStream? = null
    // Cache fs/get results briefly to avoid an extra API RTT on every range/seek, while
    // refreshing immediately whenever a signed CDN URL rotates or rejects a cached address.
    repeat(2) { attempt ->
      if (stream != null) return@repeat
      val cached = if (attempt == 0) cachedFileInfo(key)?.takeIf { it.rawUrl.isNotBlank() } else null
      val usedCache = cached != null
      val info = cached ?: resolveAndCacheFileInfo(path)
      val raw = info.rawUrl
      check(raw.startsWith("http://") || raw.startsWith("https://")) { "OpenList did not return a playable address" }
      val request = Request.Builder().url(raw).header("Accept-Encoding", "identity")
      info.headers.forEach { (name, value) -> request.header(name, value) }
      if (offset > 0) request.header("Range", "bytes=$offset-")
      val response = openCancellable(http, request.build())
      if (attempt == 0 && (response.code in setOf(401, 403, 410) || (usedCache && !response.isSuccessful))) {
        fileInfoCache.remove(key)
        response.close()
        return@repeat
      }
      if (!response.isSuccessful) {
        if (usedCache) fileInfoCache.remove(key)
        response.close()
        error("OpenList stream HTTP ${response.code}")
      }
      if (offset > 0 && (response.code != 206 || response.header("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.toLongOrNull() != offset)) {
        response.close(); error("OpenList upstream did not honor the requested range")
      }
      stream = object : FilterInputStream(response.body.byteStream()) {
        override fun close() { try { super.close() } finally { response.close() } }
      }
    }
    stream ?: error("OpenList address refresh failed")
  }

  private suspend fun authorization(): String? {
    if (connection.isAnonymous) return null
    if (connection.username.equals("bearer", true)) return connection.password
    if (connection.username.startsWith("Bearer ", true)) return connection.username.substringAfter(' ')
    return loginMutex.withLock {
      token ?: tokenStore?.read(connection)?.also { token = it } ?: login()
    }
  }

  private suspend fun login(): String {
    val data = execute("auth/login", buildJsonObject {
      put("username", connection.username); put("password", connection.password)
    }, null)
    if (data.code != 200) throw NetworkAuthenticationException("OpenList login rejected (${data.code})")
    val value = data.data?.string("token")?.takeIf { it.isNotBlank() }
      ?: throw NetworkAuthenticationException("OpenList login returned no token")
    token = value
    tokenStore?.write(connection, value)
    return value
  }

  private suspend fun api(endpoint: String, body: JsonObject): JsonObject {
    val auth = authorization()
    var response = execute(endpoint, body, auth)
    if (response.code in setOf(401, 403) && !connection.isAnonymous && !connection.username.startsWith("Bearer", true)) {
      val replacement = loginMutex.withLock {
        if (token != null && token != auth) token!! else {
          token = null; tokenStore?.remove(connection); login()
        }
      }
      response = execute(endpoint, body, replacement)
    }
    if (response.code in setOf(401, 403)) throw NetworkAuthenticationException("OpenList access rejected (${response.code})")
    check(response.code == 200) { "OpenList API error ${response.code}" }
    return response.data ?: JsonObject(emptyMap())
  }

  private data class ApiResponse(val code: Int, val data: JsonObject?)

  companion object {
    internal const val RAW_URL_CACHE_TTL_MS = 3 * 60_000L
    private const val RAW_URL_CACHE_MAX_ENTRIES = 256
  }

  private suspend fun openCancellable(client: OkHttpClient, request: Request): Response =
    suspendCancellableCoroutine { continuation ->
      val call = client.newCall(request)
      continuation.invokeOnCancellation { call.cancel() }
      call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
          if (!continuation.isActive) {
            response.close()
            return
          }
          continuation.resume(response) { _, value, _ -> value.close() }
        }
      })
    }

  private suspend fun execute(endpoint: String, body: JsonObject, auth: String?): ApiResponse =
    suspendCancellableCoroutine { continuation ->
      val request = Request.Builder().url(origin.newBuilder().addPathSegments("api/$endpoint").build())
        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
      auth?.let { request.header("Authorization", it) }
      val call = apiHttp.newCall(request.build())
      continuation.invokeOnCancellation { call.cancel() }
      call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
          try {
            val parsed = response.use { res ->
              if (!res.isSuccessful) return@use ApiResponse(res.code, null)
              val bytes = res.body.byteStream().readNBytes(8 * 1024 * 1024 + 1)
              check(bytes.size <= 8 * 1024 * 1024) { "OpenList API response too large" }
              val obj = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
              ApiResponse(obj.long("code").toInt(), obj["data"] as? JsonObject)
            }
            if (continuation.isActive) continuation.resume(parsed)
          } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
          }
        }
      })
    }

  private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
  private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull ?: 0L
  private fun JsonObject.file(path: NetworkPath): NetworkFile {
    val directory = (get("is_dir") as? JsonPrimitive)?.booleanOrNull == true
    val modified = string("modified").toLongOrNull()?.let { if (it < 10_000_000_000L) it * 1000 else it }
      ?: runCatching { Instant.parse(string("modified")).toEpochMilli() }.getOrDefault(0L)
    return NetworkFile(string("name"), path.value, long("size"), directory, modified,
      if (directory) null else NetworkMimeTypes.forFileName(string("name")),
      width = long("width").coerceIn(0, 32768).toInt(), height = long("height").coerceIn(0, 32768).toInt())
  }
}
