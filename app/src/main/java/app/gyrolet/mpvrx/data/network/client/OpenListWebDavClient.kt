package app.gyrolet.mpvrx.data.network.client

import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkPath
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** OpenList is a capability of a WebDAV storage, not a separate user-facing protocol. */
class OpenListWebDavClient(
  private val connection: NetworkConnection,
  private val dav: NetworkClient = WebDavClient(connection),
  private val api: NetworkClient = createApi(connection),
) : NetworkClient by dav {
  private data class Capability(val revision: Int, val supported: Boolean, val checkedAt: Long)
  companion object {
    private val capabilities = ConcurrentHashMap<Long, Capability>()
    internal fun apiConnection(connection: NetworkConnection): NetworkConnection {
      val segments = NetworkPath.from(connection.path).segments
      val index = segments.indexOf("dav")
      return connection.copy(protocol = NetworkProtocol.OPENLIST,
        path = if (index >= 0) "/" + segments.drop(index + 1).joinToString("/") else connection.path)
    }
    private fun createApi(connection: NetworkConnection): NetworkClient {
      val segments = NetworkPath.from(connection.path).segments
      val index = segments.indexOf("dav")
      val prefix = if (index >= 0) segments.take(index).joinToString("/") else ""
      return OpenListClient(apiConnection(connection), apiPrefix = prefix, tokenStore = OpenListTokenStore(
        org.koin.java.KoinJavaComponent.get(android.content.Context::class.java)))
    }
  }
  private fun supported(): Boolean? = capabilities[connection.id]?.takeIf {
    it.revision == connection.copy(lastConnected = 0, name = "", autoConnect = false).hashCode() && (it.supported || System.currentTimeMillis() - it.checkedAt < 600_000)
  }?.supported
  override suspend fun connectForStream(): Result<Unit> =
    if (supported() == true) api.connectForStream() else connect()
  override fun isConnected(): Boolean =
    dav.isConnected() || (supported() == true && api.isConnected())
  override suspend fun listFiles(path: String): Result<List<app.gyrolet.mpvrx.domain.network.NetworkFile>> {
    return listFiles(path, false)
  }
  override suspend fun listFiles(path: String, forceRefresh: Boolean): Result<List<app.gyrolet.mpvrx.domain.network.NetworkFile>> {
    val knownSupported = supported()
    // A forced tree walk probes once at the root even after a transient discovery failure.
    // On a plain DAV server keep the negative result for its descendants.
    if (knownSupported != false || (forceRefresh && NetworkPath.from(path).value == "/")) {
      val result = api.listFiles(path, forceRefresh)
      currentCoroutineContext().ensureActive()
      val error = result.exceptionOrNull()
      if (error is CancellationException) throw error
      if (capabilities.size > 128) capabilities.clear()
      // A missing/temporarily unavailable child is not evidence that a previously identified
      // OpenList server lost its API. Whole-tree refreshes encounter these independently.
      val apiSupported = result.isSuccess || knownSupported == true || supported() == true
      capabilities[connection.id] = Capability(connection.copy(lastConnected = 0, name = "", autoConnect = false).hashCode(), apiSupported, System.currentTimeMillis())
      app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("openlist.list", connection.id, path, "success=${result.isSuccess} items=${result.getOrNull()?.size ?: 0}")
      if (result.isSuccess) return result
      // On an already-identified OpenList server, a timeout reflects upstream slowness or rate
      // limiting; falling back to /dav hits the same backend with a second blocking request.
      if (knownSupported == true && error is java.io.InterruptedIOException) return result
    }
    currentCoroutineContext().ensureActive()
    app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("dav.list.fallback", connection.id, path)
    return dav.listFiles(path)
  }
  override val supportsSearch: Boolean get() = supported() != false
  override suspend fun searchFiles(path: String, query: String) =
    if (supported() != false) {
      api.searchFiles(path, query)
    } else {
      Result.failure(UnsupportedOperationException("Server search is unavailable"))
    }
  override suspend fun getThumbnailBytes(path: String) = if (supported() != false) api.getThumbnailBytes(path) else Result.success(null)
  override suspend fun getFileSize(path: String): Result<Long> {
    if (supported() != false) {
      val result = api.getFileSize(path)
      val size = result.getOrNull()
      app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("size.api", connection.id, path, "success=${size != null && size >= 0L}")
      if (size != null && size >= 0L) return result
    }
    app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("size.dav", connection.id, path)
    if (!dav.isConnected()) dav.connect()
    return dav.getFileSize(path)
  }
  override suspend fun getFileStream(path: String, offset: Long): Result<java.io.InputStream> {
    if (supported() == true) api.getFileStream(path, offset).let {
      app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("stream.api", connection.id, path, "success=${it.isSuccess} offset=$offset")
      if (it.isSuccess) return it
    }
    app.gyrolet.mpvrx.domain.cloud.CloudTrace.event("stream.dav", connection.id, path, "offset=$offset")
    return dav.getFileStream(path, offset)
  }
  override suspend fun disconnect() { try { api.disconnect() } finally { dav.disconnect() } }
}
