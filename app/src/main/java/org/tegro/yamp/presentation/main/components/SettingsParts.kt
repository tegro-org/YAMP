package org.tegro.yamp.presentation.main.components

import androidx.compose.material.icons.rounded.GraphicEq
import org.tegro.yamp.domain.repository.SettingsRepository
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.material.icons.rounded.People
import org.tegro.yamp.presentation.account.AccountEntry
import org.tegro.yamp.presentation.common.ProviderBadge
import org.tegro.yamp.presentation.sources.LocalDeviceMark
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.tegro.yamp.presentation.common.DeveloperTag
import org.tegro.yamp.presentation.common.PlusMissingLine
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.tegro.yamp.presentation.hifi.HiFiDialogActionKind
import org.tegro.yamp.presentation.hifi.HiFiDialogAction
import org.tegro.yamp.presentation.hifi.HiFiAlertDialog
import org.tegro.yamp.R
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiSegmented
import org.tegro.yamp.presentation.hifi.HiFiSlider
import org.tegro.yamp.presentation.hifi.HiFiType
import org.tegro.yamp.presentation.hifi.IconPlaque
import org.tegro.yamp.utils.DisplayScale
import java.util.Locale
import kotlin.math.roundToInt

// The rows, cards and controls of the settings sheet.

internal fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024) String.format(Locale.forLanguageTag("ru"), "%.1f ГБ", mb / 1024) else String.format(Locale.forLanguageTag("ru"), "%.0f МБ", mb)
}

@Composable
internal fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    HiFiAlertDialog(
        onDismissRequest = onDismiss,
        title = title,
        content = { Text(text, color = HiFi.TextSecondary, fontSize = 15.sp) },
        confirm = { HiFiDialogAction(confirm, onConfirm, HiFiDialogActionKind.Danger) },
        dismiss = { HiFiDialogAction(stringResource(R.string.settings_cancel), onDismiss, HiFiDialogActionKind.Quiet) }
    )
}

@Composable
internal fun ColumnScope.SettingsGroup(title: String?, content: @Composable ColumnScope.() -> Unit) {
    if (title != null) {
        Text(
            title.uppercase(),
            style = HiFiType.SectionCaps.copy(fontSize = 12.sp),
            modifier = Modifier.padding(start = 16.dp, top = 22.dp, bottom = 8.dp)
        )
    } else {
        Spacer(Modifier.height(18.dp))
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Color.White.copy(alpha = 0.05f))
            .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.03f), Color.Transparent))),
        content = content
    )
}

@Composable
internal fun SettingsRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    onClick: (() -> Unit)?,
    subtitle: String? = null,
    value: String? = null,
    danger: Boolean = false,
    chevron: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    /** A long explanation (a hint of several clauses) asks for more lines than the usual three. */
    subtitleMaxLines: Int = 3
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 14.dp, end = if (trailing != null) 8.dp else 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconPlaque(icon, size = 32.dp, danger = danger)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = if (danger) HiFi.Danger else Color.White, fontSize = 16.sp, fontWeight = if (danger) FontWeight.SemiBold else FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = HiFi.TextTertiary, fontSize = 13.sp, lineHeight = 17.sp, maxLines = subtitleMaxLines, overflow = TextOverflow.Ellipsis)
        }
        if (value != null) {
            Spacer(Modifier.width(8.dp))
            Text(value, color = HiFi.TextTertiary, fontSize = 15.sp, maxLines = 1)
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
        if (chevron) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = Color.White.copy(alpha = 0.45f), modifier = Modifier.size(20.dp))
        }
    }
}

/** The Settings entry's title (D117): the one account's name, or "Accounts" for any other number. */
@Composable
internal fun accountsTitle(entries: List<AccountEntry>): String = entries.singleOrNull()?.name ?: stringResource(R.string.accounts_title)

/** Its second line: the one account's Plus state, server or sources, or how many accounts there are. */
@Composable
internal fun accountsSummary(entries: List<AccountEntry>, developerMode: Boolean): String {
    // Accounts that must sign in again come first (D126, canvas `sa-accounts`)
    val needSignIn = lockedAmong(entries)
    if (needSignIn > 0) return pluralStringResource(R.plurals.accounts_need_sign_in, needSignIn, needSignIn)
    val only = entries.singleOrNull() ?: return pluralStringResource(R.plurals.accounts_count, entries.size, entries.size)
    only.local?.let { return it.sub }
    only.jellyfin?.let { row -> return if ("Jellyfin" in row.sub) row.sub else listOf("Jellyfin", row.sub).filter(String::isNotBlank).joinToString(" · ") }
    val account = only.yandex
    return stringResource(
        when {
            account?.plusMissing == true -> if (developerMode) R.string.account_plus_dev_tag else R.string.plus_missing
            account?.hasPlus == true -> R.string.settings_account_plus
            else -> R.string.settings_account_no_plus
        }
    )
}

/** How many of [entries] must sign in again (D126). */
@Composable
private fun lockedAmong(entries: List<AccountEntry>): Int {
    val locked = org.tegro.yamp.presentation.account.LocalSignInAgain.current?.locked.orEmpty()
    return entries.count { it.key in locked }
}

/**
 * The accounts' entry on the Settings root (D117): one account by its name and avatar (else its provider's icon), any
 * other number as "Accounts" with a neutral one. It reads the account list only, never the queue.
 */
@Composable
internal fun AccountCard(entries: List<AccountEntry>, developerMode: Boolean, onClick: () -> Unit) {
    val only = entries.singleOrNull()
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(60.dp)
                .clip(CircleShape)
                .background(Brush.verticalGradient(HiFi.MetalEdge))
                .padding(2.dp)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(HiFi.SteelLight, HiFi.SteelDark))),
            contentAlignment = Alignment.Center
        ) {
            when {
                only == null -> Icon(Icons.Rounded.People, contentDescription = null, tint = Color.White, modifier = Modifier.size(30.dp))
                only.local != null -> LocalDeviceMark(56.dp)
                else -> {
                    ProviderBadge(only.provider, size = 30.dp)
                    val avatarUrl = only.yandex?.avatarUrl
                    if (!avatarUrl.isNullOrBlank()) {
                        AsyncImage(model = avatarUrl, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().clip(CircleShape))
                    }
                }
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(accountsTitle(entries), color = Color.White, fontSize = 19.sp, lineHeight = 23.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (only?.yandex?.plusMissing == true) {
                if (developerMode) DeveloperTag(Modifier.padding(top = 2.dp)) else PlusMissingLine()
            } else {
                Text(accountsSummary(entries, developerMode), color = if (lockedAmong(entries) > 0) HiFi.Warning else HiFi.TextSecondary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = Color.White.copy(alpha = 0.45f), modifier = Modifier.size(20.dp))
    }
}

/** A transition length for display: "Off" at 0, else seconds with a half-second step ("1.5 s"). */
@Composable
internal fun transitionLengthLabel(ms: Int): String =
    when {
        ms <= 0 -> stringResource(R.string.settings_duration_off)
        ms % 1000 == 0 -> stringResource(R.string.settings_duration_seconds, ms / 1000)
        else -> stringResource(R.string.settings_duration_seconds_half, ms / 1000)
    }

/** One transition length slider (crossfade, play/pause, seek): 0 = off, half-second steps up to [maxMs]. */
@Composable
internal fun TransitionLengthRow(title: String, ms: Int, maxMs: Int, onChange: (Int) -> Unit) {
    val step = SettingsRepository.TRANSITION_STEP_MS
    var value by remember(ms) { mutableFloatStateOf(ms.toFloat()) }
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconPlaque(Icons.Rounded.SwapHoriz, size = 32.dp)
            Spacer(Modifier.width(12.dp))
            Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(
                transitionLengthLabel(value.roundToInt()),
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        }
        HiFiSlider(
            value = value,
            onValueChange = { value = it },
            onValueChangeFinished = { onChange(value.roundToInt()) },
            valueRange = 0f..maxMs.toFloat(),
            steps = maxMs / step - 1
        )
    }
}

/** For a device that plays FLAC in silence: the app cannot hear that by itself, so the user chooses. */
@Composable
internal fun SoundQualityRow(compatible: Boolean, onChange: (Boolean) -> Unit) {
    SegmentedRow(Icons.Rounded.GraphicEq, stringResource(R.string.settings_sound_quality)) {
        HiFiSegmented(
            options = listOf(stringResource(R.string.settings_sound_max), stringResource(R.string.settings_sound_compatible)),
            selectedIndex = if (compatible) 1 else 0,
            onSelect = { onChange(it == 1) },
            fontSize = 13.sp
        )
        Spacer(Modifier.height(10.dp))
        Text(
            stringResource(if (compatible) R.string.settings_sound_compatible_note else R.string.settings_sound_max_note),
            color = HiFi.TextSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
    }
}

@Composable
internal fun SegmentedRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    hint: String? = null,
    control: @Composable () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconPlaque(icon, size = 32.dp)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                if (hint != null) Text(hint, color = HiFi.TextSecondary, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
        control()
    }
}

/** Below this width of its row, the cache size options are set in 12 sp instead of 13. */
private val NARROW_SIZE_ROW = 320.dp

/** The string that says what a Playback cache size means in tracks and hours (~10 MB a track, precision is not the point). */
internal fun playbackCacheEstimateRes(sizeMb: Int): Int = when (sizeMb) {
    0 -> R.string.settings_playback_cache_estimate_off
    1024 -> R.string.settings_playback_cache_estimate_1
    5120 -> R.string.settings_playback_cache_estimate_5
    10240 -> R.string.settings_playback_cache_estimate_10
    20480 -> R.string.settings_playback_cache_estimate_20
    else -> R.string.settings_playback_cache_unlimited_hint
}

/** The label of a Playback cache size: Off, N GB, Unlimited. */
@Composable
internal fun playbackCacheLabel(sizeMb: Int): String = when (sizeMb) {
    0 -> stringResource(R.string.settings_playback_cache_off)
    SettingsRepository.UNLIMITED_CACHE_MB -> stringResource(R.string.settings_playback_cache_unlimited)
    else -> stringResource(R.string.settings_playback_cache_gb, sizeMb / 1024)
}

/** The Playback cache size row's segment label: as [playbackCacheLabel], but Unlimited is «∞» (the word is too long for a segment). */
@Composable
private fun playbackCacheSegmentLabel(sizeMb: Int): String =
    if (sizeMb == SettingsRepository.UNLIMITED_CACHE_MB) "\u221E" else playbackCacheLabel(sizeMb)

/**
 * The Playback cache (docs/playback-cache.md, canvas board 15): its size (Off · 1 · 5 · 10 · 20 GB · Unlimited), what
 * that means in tracks and hours, how full it is, a way to empty it (the whole cache of every account, never downloads)
 * and the mobile-data note. One cache for every provider.
 */
@Composable
internal fun PlaybackCacheRows(sizeMb: Int, onSizeChange: (Int) -> Unit, usedBytes: Long, onClear: () -> Unit) {
    val sizes = SettingsRepository.STREAM_CACHE_SIZES_MB
    val unlimited = sizeMb == SettingsRepository.UNLIMITED_CACHE_MB
    val labels = sizes.map { playbackCacheSegmentLabel(it) }
    val descriptions = sizes.map { playbackCacheLabel(it) }
    val selected = sizes.indexOf(sizeMb).coerceAtLeast(0)
    SegmentedRow(Icons.Rounded.SwapVert, stringResource(R.string.settings_playback_cache_size)) {
        Text(stringResource(R.string.settings_playback_cache_hint), color = HiFi.TextSecondary, fontSize = 13.sp, lineHeight = 18.sp)
        Spacer(Modifier.height(12.dp))
        // Six options in Russian on a ~360 dp screen (a foldable's cover) need a smaller type to stay one row
        BoxWithConstraints {
            HiFiSegmented(
                options = labels,
                selectedIndex = selected,
                onSelect = { onSizeChange(sizes[it]) },
                fontSize = if (maxWidth < NARROW_SIZE_ROW) 12.sp else 13.sp,
                fitContent = true,
                descriptions = descriptions
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            stringResource(playbackCacheEstimateRes(sizeMb)),
            color = Color.White.copy(alpha = 0.86f),
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            lineHeight = 20.sp
        )
        if (sizeMb != 0) {
            if (!unlimited) {
                val fraction = (usedBytes.toFloat() / (sizeMb * 1024f * 1024f)).coerceIn(0f, 1f)
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color.Black.copy(alpha = 0.45f))) {
                    Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(Brush.verticalGradient(listOf(HiFi.Paper, HiFi.SteelEdge))))
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (unlimited) stringResource(R.string.settings_playback_cache_used_unlimited, formatSize(usedBytes))
                else stringResource(R.string.settings_playback_cache_used, formatSize(usedBytes), labels[selected]),
                color = HiFi.TextSecondary,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        }
    }
    if (sizeMb != 0) {
        SettingsRow(
            icon = Icons.Rounded.DeleteOutline,
            title = stringResource(R.string.settings_playback_cache_clear),
            chevron = false,
            onClick = null,
            trailing = {
                TextButton(onClick = onClear) {
                    Text(stringResource(R.string.settings_clear), color = HiFi.Danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
    Text(
        stringResource(R.string.settings_playback_cache_note),
        color = HiFi.TextTertiary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 12.dp)
    )
}

/** UI scale for screens whose reported density is wrong (dense car head units); applied in MainActivity. */
@Composable
internal fun UiScaleRow(auto: Boolean, onAutoChange: (Boolean) -> Unit, manualScale: Float, onManualChange: (Float) -> Unit) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val info = remember(resources) { DisplayScale.analyze(resources.displayMetrics) }
    Column(Modifier.fillMaxWidth().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconPlaque(Icons.Rounded.Fullscreen, size = 32.dp)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.settings_ui_scale_title), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            val percent = ((if (auto) info.autoScale else manualScale) * 100).roundToInt()
            Text("$percent%", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(12.dp))
        HiFiSegmented(
            options = listOf(stringResource(R.string.settings_ui_scale_auto), stringResource(R.string.settings_ui_scale_manual)),
            selectedIndex = if (auto) 0 else 1,
            onSelect = { onAutoChange(it == 0) }
        )
        Spacer(Modifier.height(10.dp))
        if (auto) {
            val physical = if (info.physicalDpi > 0) info.physicalDpi.toString() else "—"
            Text(
                stringResource(R.string.settings_ui_scale_auto_info, info.widthPx, info.heightPx, info.reportedDpi, physical, (info.autoScale * 100).roundToInt()),
                color = HiFi.TextTertiary,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        } else {
            var value by remember(manualScale) { mutableFloatStateOf(manualScale) }
            Text(
                stringResource(R.string.settings_ui_scale_manual_value, (value * 100).roundToInt(), (info.reportedDpi * value).roundToInt()),
                color = HiFi.TextTertiary,
                fontSize = 13.sp
            )
            HiFiSlider(value = value, onValueChange = { value = it }, onValueChangeFinished = { onManualChange(value) }, valueRange = 0.5f..2.0f, steps = 29)
        }
    }
}
