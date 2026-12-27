package com.mdblisthub.tv.ui.offline

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.mdblisthub.tv.R
import com.mdblisthub.tv.core.data.DataGraph
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.ui.component.LocalPosterRating
import com.mdblisthub.tv.core.ui.component.PosterActionOverlayHost
import com.mdblisthub.tv.core.ui.component.PosterCard
import com.mdblisthub.tv.core.ui.component.PosterCardAnchor
import com.mdblisthub.tv.core.ui.component.PosterOverlayAction
import com.mdblisthub.tv.core.ui.component.PosterOverlayRequest
import com.mdblisthub.tv.core.ui.theme.HubColors
import com.mdblisthub.tv.core.ui.theme.HubDimens
import com.mdblisthub.tv.core.ui.theme.HubTokens
import com.mdblisthub.tv.player.OfflineDownloads
import com.mdblisthub.tv.ui.hubViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class OfflineViewModel(private val graph: DataGraph) : ViewModel() {
    /** Null until the downloads have been read, so "none" is never shown early. */
    val movies: StateFlow<List<MediaItem>?> = OfflineDownloads.observeMovies()
        .map { movies ->
            movies.map {
                MediaItem(tmdbId = it.tmdbId, type = it.type, title = it.title, backdropUrl = it.backdropUrl)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun remove(movie: MediaItem) =
        OfflineDownloads.remove(graph.appContext, movie.type, movie.tmdbId, season = null, episode = null)
}

/** The films downloaded to this phone, and nothing that needs a network. */
@Composable
fun OfflineScreen(
    graph: DataGraph,
    onBack: () -> Unit,
    onPlay: (MediaItem) -> Unit,
    onOpenTitle: (MediaItem) -> Unit,
) {
    val viewModel = hubViewModel { OfflineViewModel(graph) }
    val movies by viewModel.movies.collectAsStateWithLifecycle()
    val playLabel = stringResource(R.string.media_options_play)
    val infoLabel = stringResource(R.string.media_options_info)
    val removeLabel = stringResource(R.string.detail_offline_remove)

    // A tap offers to play rather than opening the title: with no network its
    // page may have nothing to show, while the film itself is right here.
    val showOptions: (MediaItem, PosterCardAnchor) -> Unit = { item, anchor ->
        PosterActionOverlayHost.show(
            PosterOverlayRequest(
                anchor = anchor,
                title = item.title,
                actions = listOf(
                    PosterOverlayAction(playLabel, Icons.Default.PlayArrow) { onPlay(item) },
                    PosterOverlayAction(infoLabel, Icons.Default.Info) { onOpenTitle(item) },
                    PosterOverlayAction(
                        label = removeLabel,
                        icon = Icons.Default.Delete,
                        isDestructive = true,
                        onSelected = { viewModel.remove(item) },
                    ),
                ),
            ),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(HubColors.Background)
            .padding(horizontal = HubDimens.ScreenPaddingHorizontal)
            .padding(top = HubDimens.ScreenPaddingVertical),
        verticalArrangement = Arrangement.spacedBy(HubDimens.RowSpacing),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundIconButton(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                label = stringResource(R.string.player_back),
                onClick = onBack,
            )
            Text(
                text = stringResource(R.string.offline_title),
                style = MaterialTheme.typography.headlineSmall,
                color = HubColors.Text,
            )
        }

        val shown = movies
        if (shown?.isEmpty() == true) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.offline_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = HubColors.TextDim,
                )
            }
        } else if (shown != null) {
            CompositionLocalProvider(
                LocalPosterRating provides remember(graph) { graph.media::observeHomeRating },
            ) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(HubDimens.PosterWidth),
                    verticalArrangement = Arrangement.spacedBy(HubDimens.RowSpacing),
                    horizontalArrangement = Arrangement.spacedBy(HubDimens.CardSpacing),
                    contentPadding = PaddingValues(bottom = HubTokens.Size.contentBottomClearance),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(shown, key = { it.key }) { item ->
                        PosterCard(
                            item = item,
                            onClick = {},
                            onClickWithAnchor = { anchor -> showOptions(item, anchor) },
                            onLongClick = { anchor -> showOptions(item, anchor) },
                        )
                    }
                }
            }
        }
    }
}

/** Home's way into [OfflineScreen]. */
@Composable
fun OfflineButton(onClick: () -> Unit, modifier: Modifier = Modifier) = RoundIconButton(
    icon = Icons.Rounded.SaveAlt,
    label = stringResource(R.string.offline_title),
    onClick = onClick,
    modifier = modifier,
    ring = 2.dp,
)

@Composable
private fun RoundIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    ring: Dp = 1.dp,
) {
    Box(
        modifier = modifier
            .size(HubTokens.Size.touchTarget)
            .clip(CircleShape)
            .background(HubColors.Surface.copy(alpha = HubTokens.Opacity.glassStrong))
            .border(ring, if (ring > 1.dp) HubColors.TextDim else HubColors.Border, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = HubColors.Text)
    }
}
