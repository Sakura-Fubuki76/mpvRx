package app.gyrolet.mpvrx.ui.browser.networkstreaming

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.gyrolet.mpvrx.R
import app.gyrolet.mpvrx.domain.cloud.AnimeCreditKind
import app.gyrolet.mpvrx.domain.cloud.AnimeCreditSelection
import app.gyrolet.mpvrx.domain.cloud.AnimeSubject
import app.gyrolet.mpvrx.presentation.components.RemoteImage
import app.gyrolet.mpvrx.ui.utils.LocalBackStack
import app.gyrolet.mpvrx.ui.utils.navigateTo

private fun characterRoleOrder(role: String): Int {
  val normalized = role.trim().lowercase(java.util.Locale.ROOT)
  return when {
    normalized.contains("主角") || normalized == "main" -> 0
    normalized.contains("配角") || normalized == "supporting" -> 1
    normalized.contains("客串") || normalized == "guest" -> 2
    normalized.contains("闲角") || normalized.contains("閒角") || normalized == "extra" || normalized == "background" -> 3
    else -> 4
  }
}

@Composable
internal fun AnimeCreditsContent(subject: AnimeSubject) {
  val backstack = LocalBackStack.current
  val sortedCast = remember(subject.cast) {
    subject.cast.sortedBy { characterRoleOrder(it.role) }
  }
  val voices = remember(sortedCast) {
    sortedCast.flatMap { character -> character.actors.map { it to character.name } }
      .groupBy { it.first.id }.values.map { rows ->
        rows.first().first.copy(role = rows.map { it.second }.distinct().joinToString(" · "))
      }
  }
  Column(
    modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
    verticalArrangement = Arrangement.spacedBy(24.dp),
  ) {
    if (voices.isNotEmpty()) {
      CreditSection(title = stringResource(R.string.anime_voices)) {
        items(voices, key = { it.id }) { actor ->
          CreditItem(
            name = actor.name,
            role = actor.role,
            image = actor.image,
            portrait = false,
          ) {
            backstack.navigateTo(
              AnimeRelatedVideosScreen(
                AnimeCreditSelection(AnimeCreditKind.VOICE, actor.id, actor.name, actor.image),
              ),
            )
          }
        }
      }
    }
    if (sortedCast.isNotEmpty()) {
      CreditSection(title = stringResource(R.string.anime_characters)) {
        items(sortedCast, key = { it.id }) { character ->
          CreditItem(
            name = character.name,
            role = character.role,
            image = character.image,
            portrait = true,
          ) {
            backstack.navigateTo(
              AnimeRelatedVideosScreen(
                AnimeCreditSelection(AnimeCreditKind.CHARACTER, character.id, character.name, character.image),
              ),
            )
          }
        }
      }
    }
    if (subject.staff.isNotEmpty()) {
      CreditSection(title = stringResource(R.string.anime_staff)) {
        items(subject.staff, key = { it.id }) { person ->
          CreditItem(
            name = person.name,
            role = person.role,
            image = person.image,
            portrait = false,
          ) {
            backstack.navigateTo(
              AnimeRelatedVideosScreen(
                AnimeCreditSelection(AnimeCreditKind.STAFF, person.id, person.name, person.image),
              ),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun CreditSection(
  title: String,
  content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Text(
      text = title,
      modifier = Modifier.padding(horizontal = 24.dp),
      style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
      color = MaterialTheme.colorScheme.onSurface,
    )
    LazyRow(
      contentPadding = PaddingValues(horizontal = 24.dp),
      horizontalArrangement = Arrangement.spacedBy(14.dp),
      content = content,
    )
  }
}

@Composable
private fun CreditItem(
  name: String,
  role: String,
  image: String,
  portrait: Boolean = false,
  onClick: () -> Unit,
) {
  val frameShape = if (portrait) RoundedCornerShape(16.dp) else CircleShape
  val onSurface = MaterialTheme.colorScheme.onSurface
  val itemWidth = if (portrait) 104.dp else 96.dp
  Column(
    modifier = Modifier
      .width(itemWidth)
      .clip(RoundedCornerShape(16.dp))
      .clickable(onClick = onClick)
      .padding(vertical = 4.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Box(
      modifier = (if (portrait) Modifier.size(96.dp, 126.dp) else Modifier.size(84.dp))
        .clip(frameShape)
        .background(onSurface.copy(alpha = 0.08f))
        .border(1.dp, onSurface.copy(alpha = 0.14f), frameShape),
      contentAlignment = Alignment.Center,
    ) {
      if (image.isNotBlank()) {
        RemoteImage(
          url = image,
          contentDescription = name,
          modifier = Modifier.fillMaxSize(),
          contentScale = ContentScale.Crop,
          alignment = Alignment.TopCenter,
          fadeIn = true,
          maxDimensionPx = if (portrait) 512 else 256,
        )
        if (portrait) {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(28.dp)
              .align(Alignment.BottomCenter)
              .background(
                Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.10f))),
              ),
          )
        }
      } else {
        Text(
          text = name.take(1),
          style = MaterialTheme.typography.headlineSmall,
          color = onSurface.copy(alpha = 0.72f),
        )
      }
    }
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Text(
        text = name,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
        color = onSurface,
        maxLines = 2,
        textAlign = TextAlign.Center,
        overflow = TextOverflow.Ellipsis,
      )
      if (role.isNotBlank()) {
        Text(
          text = role,
          style = MaterialTheme.typography.bodySmall,
          color = onSurface.copy(alpha = 0.72f),
          maxLines = 2,
          textAlign = TextAlign.Center,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}
