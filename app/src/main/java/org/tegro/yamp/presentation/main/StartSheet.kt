package org.tegro.yamp.presentation.main

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tegro.yamp.R
import org.tegro.yamp.data.player.StartAnswer
import org.tegro.yamp.data.player.StartChoice
import org.tegro.yamp.data.player.StartQuestion
import org.tegro.yamp.data.player.StartWhy
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.presentation.account.AccountChips
import org.tegro.yamp.presentation.account.AccountMark
import org.tegro.yamp.presentation.account.AccountTag
import org.tegro.yamp.presentation.catalog.Cover
import org.tegro.yamp.presentation.common.CoversOf
import org.tegro.yamp.presentation.hifi.HiFi
import org.tegro.yamp.presentation.hifi.HiFiTextAction
import org.tegro.yamp.presentation.hifi.MenuSheet
import org.tegro.yamp.presentation.hifi.MenuSheetHeader
import org.tegro.yamp.presentation.hifi.MenuSheetLayout

/**
 * "Ask before playing" (docs/ask-before-playing.md, D125; canvas section 27): the sheet over whatever was tapped. It has
 * no timeout and no default; Cancel, Back and a tap outside change nothing.
 */
@Composable
internal fun StartQuestionSheet(
    question: StartQuestion,
    tags: List<AccountTag>,
    onAccount: (AccountId) -> Unit,
    onChoose: (AccountId, StartChoice) -> Unit,
    onCancel: () -> Unit
) {
    MenuSheet(onDismiss = onCancel) { layout -> StartQuestionContent(layout, question, tags, onAccount, onChoose, onCancel) }
}

@Composable
internal fun ColumnScope.StartQuestionContent(
    layout: MenuSheetLayout,
    question: StartQuestion,
    tags: List<AccountTag>,
    onAccount: (AccountId) -> Unit,
    onChoose: (AccountId, StartChoice) -> Unit,
    onCancel: () -> Unit
) {
    val request = question.request
    val option = question.option
    val song = request.song
    val several = question.options.size > 1
    val title = song?.title ?: request.name ?: stringResource(R.string.start_songs)
    val subtitle = when {
        several -> pluralStringResource(R.plurals.start_results_of, question.options.size, question.options.size)
        song != null -> listOfNotNull(song.artists.joinToString { it.name }.ifBlank { null }, song.album?.title?.ifBlank { null }).joinToString(" · ")
        else -> pluralStringResource(R.plurals.queue_tracks, option.count, option.count)
    }
    CoversOf(option.account) {
        MenuSheetHeader(
            layout, title, account = null,
            cover = { Cover((song ?: request.lists.first().tracks.firstOrNull())?.cover?.key, Icons.Rounded.MusicNote, RoundedCornerShape(12.dp), 56.dp) },
            subtitle = { Text(subtitle, color = HiFi.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        )
    }
    val elsewhere = option.answer as? StartAnswer.Elsewhere
    if (question.accountsOnly && several) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            question.options.forEach { offered ->
                val tag = tags.firstOrNull { it.key == offered.account.value }
                SheetRow(
                    icon = { if (tag != null) AccountMark(tag, 32.dp) },
                    text = tag?.name ?: offered.account.id,
                    note = pluralStringResource(R.plurals.queue_tracks, offered.count, offered.count)
                ) { onChoose(offered.account, StartChoice.Play) }
            }
        }
    } else {
        if (several) {
            AccountChips(
                tags = question.options.mapNotNull { offered -> tags.firstOrNull { it.key == offered.account.value } },
                selected = question.chosen.value,
                onSelect = { onAccount(AccountId(it)) },
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp)
            )
        }
        if (elsewhere != null) {
            Text(
                stringResource(whyText(elsewhere.why)), color = HiFi.Warning, fontSize = 14.sp,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 6.dp)
            )
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            when (val answer = option.answer) {
                StartAnswer.Play -> SheetRow(
                    Icons.Rounded.PlayArrow, stringResource(R.string.start_play),
                    pluralStringResource(R.plurals.queue_tracks, option.count, option.count)
                ) { onChoose(option.account, StartChoice.Play) }
                is StartAnswer.Here -> {
                    SheetRow(
                        Icons.Rounded.PlayArrow, stringResource(R.string.start_play_now),
                        if (song != null) stringResource(R.string.start_play_now_song)
                        else pluralStringResource(R.plurals.start_play_now_list, option.count, option.count)
                    ) { onChoose(option.account, StartChoice.PlayNow) }
                    SheetRow(
                        Icons.Rounded.SwapHoriz, stringResource(R.string.start_replace, answer.queue.name),
                        pluralStringResource(
                            if (song != null) R.plurals.start_replace_song else R.plurals.start_replace_list,
                            answer.queue.size, answer.queue.size
                        )
                    ) { onChoose(option.account, StartChoice.Replace) }
                }
                is StartAnswer.Elsewhere -> answer.queues.forEach { queue ->
                    SheetRow(
                        Icons.AutoMirrored.Rounded.PlaylistPlay, stringResource(R.string.start_play_in, queue.name),
                        stringResource(R.string.start_play_in_note, queue.size)
                    ) { onChoose(option.account, StartChoice.PlayIn(queue.queueId)) }
                }
            }
        }
        // It stays in place under the scrolling queue rows
        if (elsewhere != null) {
            HorizontalDivider(color = HiFi.Hairline)
            SheetRow(
                Icons.Rounded.Add, stringResource(R.string.start_new_queue),
                if (song != null) stringResource(R.string.start_new_queue_song)
                else request.name?.let { stringResource(R.string.start_new_queue_named, it) }
            ) { onChoose(option.account, StartChoice.NewQueue) }
        }
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), contentAlignment = Alignment.CenterEnd) {
        HiFiTextAction(stringResource(R.string.queue_cancel), onCancel)
    }
}

private fun whyText(why: StartWhy): Int = when (why) {
    StartWhy.STATION -> R.string.start_why_station
    StartWhy.WAVE -> R.string.start_why_wave
    StartWhy.RADIO -> R.string.start_why_radio
    StartWhy.MIX -> R.string.start_why_mix
    StartWhy.OTHER_MUSIC -> R.string.start_why_other
    StartWhy.BLOCKED -> R.string.start_why_blocked
}

@Composable
private fun SheetRow(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, note: String?, onClick: () -> Unit) =
    SheetRow({ Icon(icon, contentDescription = null, tint = Color.White.copy(alpha = 0.75f)) }, text, note, onClick)

@Composable
private fun SheetRow(icon: @Composable () -> Unit, text: String, note: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        icon()
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(text, fontSize = 16.sp, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (note != null) Text(note, fontSize = 13.sp, color = HiFi.TextTertiary)
        }
    }
}
