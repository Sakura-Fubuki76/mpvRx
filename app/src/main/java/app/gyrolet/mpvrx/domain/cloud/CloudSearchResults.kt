package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.network.NetworkPath

private fun cloudRelativeSearchTarget(path: String, basePath: String): String {
  val normalizedPath = NetworkPath.from(path).value
  val normalizedBase = NetworkPath.from(basePath).value
  return when {
    normalizedBase == "/" -> normalizedPath.removePrefix("/")
    normalizedPath.startsWith("$normalizedBase/") -> normalizedPath.removePrefix("$normalizedBase/")
    else -> normalizedPath.substringAfterLast('/')
  }
}

internal fun filterLocalCloudSearch(
  files: List<NetworkFile>,
  query: String,
  basePath: String = "/",
): List<NetworkFile> {
  val trimmed = query.trim()
  if (trimmed.isEmpty()) return emptyList()
  return files
    .filter { file ->
      file.name.contains(trimmed, ignoreCase = true) ||
        cloudRelativeSearchTarget(file.path, basePath).contains(trimmed, ignoreCase = true)
    }
    .distinctBy { NetworkPath.from(it.path).value }
}

/** An incomplete server index must not discard already known matches. Fresh API versions win. */
internal fun mergeCloudSearchResults(
  indexed: List<NetworkFile>,
  cached: List<NetworkFile>,
  query: String,
  basePath: String = "/",
): List<NetworkFile> =
  (indexed + filterLocalCloudSearch(cached, query, basePath))
    .distinctBy { NetworkPath.from(it.path).value }

/** Plain WebDAV or fallback to an existing local cache should not surface a remote-search error toast. */
internal fun shouldReportCloudSearchFailure(
  error: Throwable,
  hasLocalIndex: Boolean,
): Boolean = error !is UnsupportedOperationException && !hasLocalIndex
