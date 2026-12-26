package app.gyrolet.mpvrx.domain.cloud

import app.gyrolet.mpvrx.database.entities.PlaybackStateEntity
import app.gyrolet.mpvrx.domain.network.NetworkFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeResumeTest {
  private fun file(path: String) = NetworkFile(path.substringAfterLast('/'), path, 1, false)
  private val episodes = (1..3).map { file("/Anime/$it.mkv") }

  @Test fun latestEpisodeWinsOverEarlierPartialEpisodes() {
    assertEquals(episodes[2], animeResumeFile(episodes,
      listOf("/Other/1.mkv", episodes[2].path, episodes[0].path), { true }, { false }))
  }

  @Test fun watchedFlagDoesNotOverrideExplicitLastPlayedEpisode() {
    assertEquals(episodes[1], animeResumeFile(episodes, listOf(episodes[1].path), { false }, { true }))
  }

  @Test fun removedFilesAndExtrasDoNotReplaceARegularEpisode() {
    assertEquals(episodes[1], animeResumeFile(episodes,
      listOf("/Anime/deleted.mkv", "/Anime/Extra/PV.mkv", episodes[1].path), { false }, { false }))
  }

  @Test fun historyMatchesNormalizedPathsAndReturnsCurrentMetadata() {
    val current = file("/Anime//2.mkv").copy(durationMs = 120_000)
    assertEquals(current, animeResumeFile(listOf(current), listOf("/Anime/2.mkv"), { false }, { false }))
  }

  @Test fun absentHistoryFallsBackToPartialThenUnwatchedThenFirstEpisode() {
    assertEquals(episodes[1], animeResumeFile(episodes, emptyList(), { it == episodes[1] }, { false }))
    assertEquals(episodes[2], animeResumeFile(episodes, emptyList(), { false }, { it != episodes[2] }))
    assertEquals(episodes[0], animeResumeFile(episodes, emptyList(), { false }, { true }))
    assertNull(animeResumeFile(emptyList(), listOf("/Anime/1.mkv"), { true }, { false }))
  }

  @Test fun searchMatchesOriginalTitlesAliasesTagsCastAndStaff() {
    val subject = AnimeSubject(
      id = 42,
      name = "葬送のフリーレン",
      chineseName = "葬送的芙莉莲",
      aliases = listOf("Frieren: Beyond Journey's End"),
      tags = listOf("奇幻", "治愈"),
      cast = listOf(
        AnimeCast(1, "芙莉莲", actors = listOf(AnimePerson(10, "种崎敦美"))),
      ),
      staff = listOf(AnimePerson(20, "斋藤圭一郎", role = "导演")),
    )
    assertTrue(animeGroupMatchesQuery("/Anime/Frieren", "Frieren", episodes, subject, "フリーレン"))
    assertTrue(animeGroupMatchesQuery("/Anime/Frieren", "Frieren", episodes, subject, "Beyond Journey"))
    assertTrue(animeGroupMatchesQuery("/Anime/Frieren", "Frieren", episodes, subject, "治愈"))
    assertTrue(animeGroupMatchesQuery("/Anime/Frieren", "Frieren", episodes, subject, "种崎敦美"))
    assertTrue(animeGroupMatchesQuery("/Anime/Frieren", "Frieren", episodes, subject, "斋藤圭一郎"))
    assertFalse(animeGroupMatchesQuery("/Anime/Frieren", "Frieren", episodes, subject, "机甲"))
  }

  @Test fun togglingWatchedPreservesSavedTrackAndSpeedPreferences() {
    val existing = PlaybackStateEntity(
      mediaTitle = "net:1:/Anime/1.mkv",
      lastPosition = 320,
      playbackSpeed = 1.25,
      sid = 3,
      secondarySid = 4,
      subDelay = 200,
      subSpeed = 1.0,
      aid = 2,
      audioDelay = 0,
      timeRemaining = 1120,
      hasBeenWatched = false,
      hasManualAudioSelection = true,
      manualAudioId = 2,
      hasManualSubtitleSelection = true,
      manualSid = 3,
      manualSecondarySid = 4,
    )
    val watched = animePlaybackStateForWatched("net:1:/Anime/1.mkv", existing, 1440, watched = true)
    assertTrue(watched.hasBeenWatched)
    assertEquals(1440, watched.lastPosition)
    assertEquals(0, watched.timeRemaining)
    assertEquals(1.25, watched.playbackSpeed, 0.001)
    assertEquals(3, watched.manualSid)
    assertEquals(2, watched.manualAudioId)

    val unwatched = animePlaybackStateForWatched("net:1:/Anime/1.mkv", watched, 1440, watched = false)
    assertFalse(unwatched.hasBeenWatched)
    assertEquals(0, unwatched.lastPosition)
    assertEquals(1440, unwatched.timeRemaining)
    assertEquals(3, unwatched.sid)
    assertEquals(4, unwatched.secondarySid)
  }

  @Test fun scaledImageDimensionsPreserveAspectRatioWithoutUpscaling() {
    assertEquals(533 to 800, app.gyrolet.mpvrx.presentation.components.scaledImageDimensions(2000, 3000, 800))
    assertEquals(800 to 450, app.gyrolet.mpvrx.presentation.components.scaledImageDimensions(1920, 1080, 800))
    assertEquals(600 to 800, app.gyrolet.mpvrx.presentation.components.scaledImageDimensions(600, 800, 800))
    assertEquals(400 to 600, app.gyrolet.mpvrx.presentation.components.scaledImageDimensions(400, 600, 800))
  }
}
