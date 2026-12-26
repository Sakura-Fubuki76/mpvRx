package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.database.entities.PlaybackStateEntity
import app.gyrolet.mpvrx.domain.network.NetworkFile
import app.gyrolet.mpvrx.domain.network.NetworkPath

/** History is newest first and already scoped to the storage. Match actual files, not episode numbers. */
internal fun animeResumeFile(
  files: List<NetworkFile>,
  recentPaths: List<String>,
  isPartial: (NetworkFile) -> Boolean,
  isWatched: (NetworkFile) -> Boolean,
): NetworkFile? {
  val byPath = files.associateBy { NetworkPath.from(it.path).value }
  return recentPaths.firstNotNullOfOrNull { byPath[NetworkPath.from(it).value] }
    ?: files.firstOrNull { isPartial(it) && !isWatched(it) }
    ?: files.firstOrNull { !isWatched(it) }
    ?: files.firstOrNull()
}

/** Matches an anime library group against path, filenames, titles, aliases, tags, cast, and staff. */
internal fun animeGroupMatchesQuery(
  path: String,
  groupQuery: String?,
  files: List<NetworkFile>,
  subject: AnimeSubject?,
  query: String,
): Boolean {
  val needle = query.trim()
  if (needle.isEmpty()) return true
  if (path.contains(needle, ignoreCase = true)) return true
  if (groupQuery?.contains(needle, ignoreCase = true) == true) return true
  if (files.any { it.name.contains(needle, ignoreCase = true) }) return true
  if (subject == null) return false
  if (subject.title.contains(needle, ignoreCase = true)) return true
  if (subject.name.contains(needle, ignoreCase = true)) return true
  if (subject.chineseName.contains(needle, ignoreCase = true)) return true
  if (subject.aliases.any { it.contains(needle, ignoreCase = true) }) return true
  if (subject.tags.any { it.contains(needle, ignoreCase = true) }) return true
  if (subject.cast.any { cast ->
      cast.name.contains(needle, ignoreCase = true) ||
        cast.actors.any { it.name.contains(needle, ignoreCase = true) }
    }
  ) return true
  if (subject.staff.any { it.name.contains(needle, ignoreCase = true) }) return true
  return false
}

/**
 * Produces an updated [PlaybackStateEntity] toggling watched status while preserving any
 * previously saved audio/subtitle/speed preferences on the episode.
 */
internal fun animePlaybackStateForWatched(
  identity: String,
  existing: PlaybackStateEntity?,
  durationSeconds: Int,
  watched: Boolean,
): PlaybackStateEntity {
  val safeDuration = durationSeconds.coerceAtLeast(0)
  val base = existing ?: PlaybackStateEntity(
    mediaTitle = identity,
    lastPosition = 0,
    playbackSpeed = 1.0,
    sid = -1,
    subDelay = 0,
    subSpeed = 1.0,
    aid = -1,
    audioDelay = 0,
    timeRemaining = safeDuration,
  )
  return if (watched) {
    base.copy(
      hasBeenWatched = true,
      lastPosition = if (safeDuration > 0) safeDuration else base.lastPosition,
      timeRemaining = 0,
    )
  } else {
    val total = safeDuration.takeIf { it > 0 } ?: (base.lastPosition + base.timeRemaining).coerceAtLeast(0)
    base.copy(
      hasBeenWatched = false,
      lastPosition = 0,
      timeRemaining = total,
    )
  }
}
