package org.tegro.yamp.presentation.player

import org.tegro.yamp.domain.queue.service
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material.icons.rounded.Sensors
import org.tegro.yamp.presentation.hifi.HiFiLinkBadge
import org.tegro.yamp.utils.cover
import org.tegro.yamp.utils.CoverSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardDoubleArrowRight
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil3.request.crossfade
import org.tegro.yamp.presentation.hifi.hifiAnodized
import org.tegro.yamp.presentation.hifi.hifiGlass
import org.tegro.yamp.presentation.hifi.hifiRecessed
import org.tegro.yamp.presentation.hifi.hifiSoftShadow
import org.tegro.yamp.utils.toCoverUrl
import androidx.compose.animation.togetherWith
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.min
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import org.tegro.yamp.R
import org.tegro.yamp.domain.media.Track
import org.tegro.yamp.presentation.common.artistAlbumLine
import org.tegro.yamp.presentation.common.artistNames
import org.tegro.yamp.presentation.common.autoScrollTitle
import org.tegro.yamp.presentation.common.coverUri
import org.tegro.yamp.presentation.common.id
import org.tegro.yamp.presentation.common.isRadio
import org.tegro.yamp.data.player.SleepTimerState
import org.tegro.yamp.presentation.hifi.GlassCircleButton
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiDialogDefaults
import org.tegro.yamp.presentation.hifi.HiFiMotion
import org.tegro.yamp.presentation.hifi.HiFiTimeline
import org.tegro.yamp.presentation.hifi.LocalHiFiLite
import org.tegro.yamp.presentation.hifi.TimelineMath
import org.tegro.yamp.presentation.player.components.RadioCoverCard
import org.tegro.yamp.utils.LocalStreamQuality

internal val CoverShape = RoundedCornerShape(24.dp)
private val PlateFill = Color(0x6B080A14)

/** A new track slides a quarter of the way in from the side it came from and fades in; instant in lite mode. */
internal fun trackChange(direction: Int, lite: Boolean): ContentTransform =
    if (lite) {
        EnterTransition.None togetherWith ExitTransition.None
    } else {
        (slideInHorizontally(HiFiMotion.large()) { it * direction / 4 } + fadeIn(HiFiMotion.standard())) togetherWith
            (slideOutHorizontally(HiFiMotion.standard()) { -it * direction / 4 } + fadeOut(HiFiMotion.quick()))
    }

// --- Header -----------------------------------------------------------------------------------------

@Composable
internal fun PlayerHeader(
    sourceLabel: String,
    isRadio: Boolean,
    sleepTimer: SleepTimerState?,
    onCollapse: () -> Unit,
    onQueue: () -> Unit,
    onSleepTimer: (Int) -> Unit,
    onSleepAtEndOfTrack: () -> Unit,
    onCancelSleepTimer: () -> Unit
) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
    // On a narrow phone (360 dp) the balancing space would leave the caption too little room for both words
    val balanced = maxWidth >= 350.dp
    Row(
        modifier = Modifier.fillMaxWidth().height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        GlassCircleButton(onClick = onCollapse, contentDescription = stringResource(R.string.cd_svernut_pleer), size = 44.dp) {
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, tint = Color.White, modifier = Modifier.size(28.dp))
        }
        // Balances the two buttons on the right, so the caption stays in the middle
        if (balanced) Spacer(Modifier.width(44.dp))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.full_player_seychas_igraet),
                color = Color.White.copy(alpha = 0.66f),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.14.em,
                maxLines = 1
            )
            if (sourceLabel.isNotEmpty()) {
                Text(
                    text = sourceLabel,
                    color = Color.White.copy(alpha = 0.88f),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        SleepTimerButton(sleepTimer, onSleepTimer, onSleepAtEndOfTrack, onCancelSleepTimer)
        if (isRadio) {
            Spacer(Modifier.width(44.dp))
        } else {
            GlassCircleButton(onClick = onQueue, contentDescription = stringResource(R.string.cd_ochered), size = 44.dp) {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = Color.White, modifier = Modifier.size(21.dp))
            }
        }
    }
    }
}

/** Moon button with the sleep timer choices (15/30/45/60 min, end of track, off); anodized while set. */
@Composable
private fun SleepTimerButton(
    state: SleepTimerState?,
    onMinutes: (Int) -> Unit,
    onEndOfTrack: () -> Unit,
    onCancel: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .size(44.dp)
                .then(if (state != null) Modifier.hifiAnodized(CircleShape) else Modifier.hifiGlass(CircleShape))
                .clickable(role = Role.Button) { expanded = true },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Bedtime,
                contentDescription = stringResource(R.string.cd_sleep_timer),
                tint = Color.White,
                modifier = Modifier.size(20.dp)
            )
        }
        val appDensity = androidx.compose.ui.platform.LocalDensity.current
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = RoundedCornerShape(18.dp),
            containerColor = HiFiDialogDefaults.Container,
            border = androidx.compose.foundation.BorderStroke(1.dp, HiFiDialogDefaults.Rim)
        ) {
        org.tegro.yamp.presentation.hifi.AppScale(appDensity) {
            val colors = MenuDefaults.itemColors(textColor = Color.White)
            for (minutes in listOf(15, 30, 45, 60)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sleep_minutes, minutes)) },
                    onClick = { expanded = false; onMinutes(minutes) },
                    colors = colors
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sleep_end_of_track)) },
                onClick = { expanded = false; onEndOfTrack() },
                colors = colors
            )
            if (state != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sleep_off), color = HiFi.Danger) },
                    onClick = { expanded = false; onCancel() },
                    colors = colors
                )
            }
        }
}
    }
}

/** "Сон через 12 мин" / "Сон в конце трека"; refreshes every 15 s while a timer runs. */
@Composable
internal fun SleepTimerCaption(state: SleepTimerState?) {
    if (state == null) return
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(state) {
        while (true) {
            now = android.os.SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(15_000L)
        }
    }
    val text = if (state.atEndOfTrack || state.endsAtElapsedMs == null) {
        stringResource(R.string.sleep_caption_end_of_track)
    } else {
        val minutes = ((state.endsAtElapsedMs - now + 59_999L) / 60_000L).coerceAtLeast(1L).toInt()
        stringResource(R.string.sleep_caption_minutes, minutes)
    }
    Text(
        text = text,
        color = Color.White.copy(alpha = 0.80f),
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
    )
}

// --- Cover ------------------------------------------------------------------------------------------

/** The cover, as large as fits; swipe it left / right for the next / previous track. */
@Suppress("ModifierParameter")
@Composable
internal fun PlayerCover(
    track: Track,
    direction: Int,
    isPlaying: Boolean,
    coverModifier: Modifier,
    /** The simple swipe of a [plainSwipe] cover, shared with the area around it. */
    swipe: PlainSwipe,
    /** The swipe with neighbour covers (Phase 11-a, C); a [plainSwipe] cover is a [SwipeableCover] instead. */
    carousel: CoverCarouselState,
    plainSwipe: Boolean,
    modifier: Modifier
) {
    val context = LocalContext.current
    val lite = LocalHiFiLite.current
    // Subtle "breathing" while music plays; read in the layer, never recomposes
    val breath: State<Float>? = if (isPlaying && !lite && !track.isRadio) {
        rememberInfiniteTransition(label = "cover_breath").animateFloat(
            initialValue = 1f,
            targetValue = 1.035f,
            animationSpec = infiniteRepeatable(tween(6000, easing = LinearEasing), RepeatMode.Reverse),
            label = "cover_scale"
        )
    } else null
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val side = min(min(maxWidth, maxHeight), 440.dp)
        val body: @Composable BoxScope.() -> Unit = {
            if (track.isRadio) {
                RadioCoverCard(
                    coverUrl = track.coverUri.toCoverUrl(CoverSize.Large) ?: "",
                    stationName = track.title,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(coverModifier)
                        .hifiSoftShadow(CoverShape, 30.dp, Color.Black.copy(alpha = 0.55f))
                        .clip(CoverShape)
                        .background(HiFi.Placeholder)
                ) {
                    // A new track's cover slides in from the side it came from, inside the same frame; not when the swipe has
                    // just brought this very cover in (the overlay's neighbour was already there)
                    AnimatedContent(
                        targetState = track,
                        contentKey = { it.id },
                        transitionSpec = {
                            if (carousel.swallowsSlide(targetState)) EnterTransition.None togetherWith ExitTransition.None
                            else trackChange(direction, lite)
                        },
                        label = "cover_change"
                    ) { shown ->
                        AsyncImage(
                            model = ImageRequest.Builder(context).cover(shown.coverUri, CoverSize.Large, org.tegro.yamp.presentation.common.LocalCoverOwner.current).crossfade(true).build(),
                            contentDescription = stringResource(R.string.cd_oblozhka),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    val s = breath?.value ?: 1f
                                    scaleX = s
                                    scaleY = s
                                }
                        )
                    }
                    CoverGloss(Modifier.fillMaxSize())
                }
            }
            // A station's cover has "В эфире" in this corner
            HiFiLinkBadge(Modifier.align(if (track.isRadio) Alignment.TopEnd else Alignment.TopStart).padding(14.dp), height = 30.dp)
        }
        if (plainSwipe) SwipeableCover(swipe, Modifier.size(side), body)
        else CarouselCover(carousel, { neighbour, faceModifier -> PortraitNeighbourFace(neighbour, faceModifier) }, Modifier.size(side), body)
    }
}

/** Gloss from the top-left and a hairline rim over a portrait cover. */
@Composable
private fun CoverGloss(modifier: Modifier) {
    Spacer(
        modifier.drawWithCache {
            val gloss = Brush.linearGradient(
                0f to Color.White.copy(alpha = 0.20f),
                0.4f to Color.Transparent,
                start = Offset(size.width * 0.33f, 0f),
                end = Offset(size.width * 0.67f, size.height)
            )
            val r = CornerRadius(24.dp.toPx())
            onDrawBehind {
                drawRect(gloss)
                drawRoundRect(Color.White.copy(alpha = 0.10f), cornerRadius = r, style = Stroke(1.dp.toPx()))
            }
        }
    )
}

/** A swipe's neighbour in the portrait cover's look (decorative: no description); [track] null = the loading placeholder. */
@Composable
private fun PortraitNeighbourFace(track: org.tegro.yamp.domain.media.Track?, modifier: Modifier) {
    if (track == null) {
        CoverLoadingCard(CoverShape, modifier.hifiSoftShadow(CoverShape, 30.dp, Color.Black.copy(alpha = 0.55f)))
        return
    }
    val context = LocalContext.current
    Box(modifier.hifiSoftShadow(CoverShape, 30.dp, Color.Black.copy(alpha = 0.55f)).clip(CoverShape).background(HiFi.Placeholder)) {
        AsyncImage(
            model = ImageRequest.Builder(context).cover(track.coverUri, CoverSize.Large, org.tegro.yamp.presentation.common.LocalCoverOwner.current).crossfade(true).build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        CoverGloss(Modifier.fillMaxSize())
    }
}

/**
 * The plain swipe (lite mode, a station, no Plus), hoisted to the player so that a drag on the cover and one anywhere beside
 * it do the same: the cover follows the finger, and released past [SWIPE_SKIP_PX] it skips — to the right for the previous
 * track, to the left for the next.
 */
@androidx.compose.runtime.Stable
internal class PlainSwipe(private val onPrevious: () -> Unit, private val onNext: () -> Unit) {
    /** How far the finger has taken the cover. */
    var offsetPx by androidx.compose.runtime.mutableFloatStateOf(0f)
        private set

    val target = SwipeTarget(
        start = {},
        dragBy = { offsetPx = (offsetPx + it).coerceIn(-SWIPE_MAX_PX, SWIPE_MAX_PX) },
        release = {
            if (offsetPx > SWIPE_SKIP_PX) onPrevious() else if (offsetPx < -SWIPE_SKIP_PX) onNext()
            offsetPx = 0f
        },
        cancel = { offsetPx = 0f }
    )
}

@Composable
internal fun rememberPlainSwipe(onPrevious: () -> Unit, onNext: () -> Unit): PlainSwipe {
    val previous by rememberUpdatedState(onPrevious)
    val next by rememberUpdatedState(onNext)
    return remember { PlainSwipe({ previous() }, { next() }) }
}

/** The cover of the plain swipe: it moves by [swipe] and springs back. The portrait and the wide layouts share it. */
@Composable
internal fun SwipeableCover(swipe: PlainSwipe, modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    val shownSwipe by animateFloatAsState(swipe.offsetPx, spring(stiffness = Spring.StiffnessMedium), label = "swipe_offset")
    Box(
        modifier
            .graphicsLayer { translationX = shownSwipe }
            .pointerInput(swipe) { detectPlayerSwipe { swipe.target } },
        content = content
    )
}

/** How far the cover is dragged sideways to skip, and the most it follows the finger. */
internal const val SWIPE_SKIP_PX = 150f
private const val SWIPE_MAX_PX = 400f

// --- Title, quality, timeline ------------------------------------------------------------------------

@Composable
internal fun TitleRow(
    track: Track,
    direction: Int,
    compact: Boolean,
    onAddToPlaylist: () -> Unit,
    onTrackWave: (() -> Unit)? = null,
    waveActive: Boolean = true
) {
    val lite = LocalHiFiLite.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AnimatedContent(
            targetState = track,
            contentKey = { it.id },
            transitionSpec = { trackChange(direction, lite) },
            label = "title_change",
            modifier = Modifier.weight(1f)
        ) { track ->
        Column(Modifier.fillMaxWidth()) {
            Text(
                text = track.title.ifEmpty { stringResource(R.string.bez_nazvaniya) },
                color = Color.White,
                fontSize = if (compact) 22.sp else 26.sp,
                lineHeight = if (compact) 28.sp else 32.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.02).em,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                softWrap = false,
                modifier = Modifier.fillMaxWidth().autoScrollTitle()
            )
            Text(
                text = track.artistAlbumLine.ifEmpty { stringResource(if (track.isRadio) R.string.car_source_radio else R.string.player_unknown_artist) },
                color = Color.White.copy(alpha = 0.70f),
                fontSize = if (compact) 15.sp else 17.sp,
                lineHeight = 22.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        }
        if (!track.isRadio && track.ref.service != org.tegro.yamp.domain.account.Provider.LOCAL) {
            GlassCircleButton(
                onClick = onAddToPlaylist,
                contentDescription = stringResource(R.string.track_context_menu_dobavit_v_pleylist),
                size = 44.dp
            ) {
                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
            }
            if (onTrackWave != null) {
                Spacer(Modifier.width(10.dp))
                // D54: a wave by this track on My Wave, "Start radio" on any other queue
                GlassCircleButton(
                    onClick = onTrackWave,
                    contentDescription = stringResource(if (waveActive) R.string.wave_by_track_cd else R.string.radio_start),
                    size = 44.dp
                ) {
                    Icon(if (waveActive) Icons.Rounded.Waves else Icons.Rounded.Sensors, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}

/** The real stream quality in a recessed chip; a tap explains what plays and what the server offered. */
@Composable
internal fun QualityChip(isRadio: Boolean, onClick: () -> Unit) {
    val text = if (isRadio) stringResource(R.string.full_player_fm_stereo_128_kbps) else LocalStreamQuality.current
    // The chip's height is kept while the quality is not known yet
    if (text == null) {
        Spacer(Modifier.height(28.dp))
        return
    }
    Box(
        modifier = Modifier
            .height(28.dp)
            .hifiRecessed(14.dp)
            .clip(CircleShape)
            .then(if (isRadio) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.quality_details_title), onClick = onClick))
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text.uppercase(),
            color = Color.White.copy(alpha = 0.80f),
            fontSize = 11.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.12.em,
            maxLines = 1
        )
    }
}

@Composable
internal fun PlayerTimeline(
    progress: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    /** The car layout scales the timeline and its times up (canvas `plc-*`); the phone keeps 1 and 13 sp. */
    unit: androidx.compose.ui.unit.Dp = 1.dp,
    timeSize: androidx.compose.ui.unit.TextUnit = 13.sp
) {
    var scrub by remember(durationMs) { mutableStateOf<Float?>(null) }
    Column(Modifier.fillMaxWidth()) {
        val aux = LocalPlaybackAux.current
        HiFiTimeline(progress, durationMs, isPlaying, onSeek, unit = unit, height = 44f, onScrub = { scrub = it }, buffered = aux.buffered, seekLock = aux.seekLock)
        TimeReadout(progress, durationMs, scrub, timeSize)
    }
}

/** "1:22 … −3:24": recomposes once a second (or with the finger), not with every progress tick. */
@Composable
private fun TimeReadout(progress: () -> Long, durationMs: Long, scrub: Float?, size: androidx.compose.ui.unit.TextUnit = 13.sp) {
    val currentProgress by rememberUpdatedState(progress)
    val second by remember(durationMs, scrub) {
        derivedStateOf { (scrub?.let { TimelineMath.seekPosition(it, durationMs) } ?: currentProgress()) / 1000L }
    }
    val (elapsed, remaining) = TimelineMath.readout(second * 1000L, durationMs)
    val color by animateColorAsState(
        if (scrub != null) Color.White.copy(alpha = 0.95f) else Color.White.copy(alpha = 0.62f),
        HiFiMotion.quick(),
        label = "time_color"
    )
    Row(Modifier.fillMaxWidth().offset(y = (-4).dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(elapsed, color = color, fontSize = size, lineHeight = (size.value + 3f).sp, fontWeight = FontWeight.SemiBold, style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
        Text(remaining, color = color, fontSize = size, lineHeight = (size.value + 3f).sp, fontWeight = FontWeight.SemiBold, style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
    }
}

// --- "Далее" plate -----------------------------------------------------------------------------------

/**
 * The next song's title behind a » that says "next" (no caption): one line, ellipsis. Shared by the phone plate and the
 * wide layouts' row.
 */
@Composable
internal fun NextTitleLine(title: String, fontSize: androidx.compose.ui.unit.TextUnit, lineHeight: androidx.compose.ui.unit.TextUnit, iconSize: androidx.compose.ui.unit.Dp) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Rounded.KeyboardDoubleArrowRight,
            contentDescription = stringResource(R.string.car_next),
            tint = Color.White.copy(alpha = 0.62f),
            modifier = Modifier.size(iconSize)
        )
        Spacer(Modifier.width(iconSize / 4))
        Text(
            text = title,
            color = Color.White,
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

/** What plays next, on a glass plate: "» title" over the artist; information only — a tap opens the queue. */
@Composable
internal fun NextPlate(next: Track, onClick: () -> Unit) {
    val context = LocalContext.current
    val title = next.title.ifEmpty { stringResource(R.string.bez_nazvaniya) }
    val artist = next.artistNames
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(PlateFill)
            .drawWithCache {
                val r = CornerRadius(20.dp.toPx())
                val highlight = Brush.verticalGradient(0f to Color.White.copy(alpha = 0.22f), 0.08f to Color.White.copy(alpha = 0.12f), 1f to Color.White.copy(alpha = 0.12f))
                onDrawBehind { drawRoundRect(highlight, cornerRadius = r, style = Stroke(1.dp.toPx())) }
            }
            .clickable(onClickLabel = stringResource(R.string.cd_ochered), role = Role.Button, onClick = onClick)
            .padding(start = 10.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context).cover(next.coverUri, CoverSize.Small, org.tegro.yamp.presentation.common.LocalCoverOwner.current).crossfade(true).build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White.copy(alpha = 0.08f))
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
        )
        Column(Modifier.weight(1f)) {
            NextTitleLine(title, fontSize = 15.sp, lineHeight = 20.sp, iconSize = 18.dp)
            if (artist.isNotEmpty()) {
                Text(
                    text = artist,
                    color = Color.White.copy(alpha = 0.70f),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Icon(
            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.6f),
            modifier = Modifier.size(20.dp)
        )
    }
}
