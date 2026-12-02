package eu.kanade.presentation.manga.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.domain.manga.duplicate.DuplicateMatchReason
import eu.kanade.domain.manga.duplicate.SmartDuplicateMatch
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowForward
import mihon.icons.materialsymbols.automirroredrounded.ChromeReaderMode
import mihon.icons.materialsymbols.rounded.CollectionsBookmark
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Material 3 notice pill displayed on MangaScreen when the opened title matches an entry
 * already saved in the user's library or previously read under the same or alternate title.
 */
@Composable
fun DuplicateNoticePill(
    matches: List<SmartDuplicateMatch>,
    onOpenManga: (Long) -> Unit,
    onShowAllMatches: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val topMatch = matches.firstOrNull() ?: return
    val isInLibrary = topMatch.isInLibrary

    val containerColor = if (isInLibrary) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (isInLibrary) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val badgeBgColor = if (isInLibrary) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f)
    }
    val badgeTextColor = if (isInLibrary) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.secondary
    }

    val reasonLabel = when (topMatch.primaryReason) {
        DuplicateMatchReason.TRACKER_ID -> stringResource(MR.strings.duplicate_reason_tracker)
        DuplicateMatchReason.EXACT_TITLE -> stringResource(MR.strings.duplicate_reason_exact_title)
        DuplicateMatchReason.ALT_TITLE_DESCRIPTION,
        DuplicateMatchReason.ALT_TITLE_ONLINE,
        -> stringResource(MR.strings.duplicate_reason_alt_title)
        DuplicateMatchReason.FUZZY_TITLE -> stringResource(MR.strings.duplicate_reason_fuzzy_title)
        DuplicateMatchReason.COVER_ART -> stringResource(MR.strings.duplicate_reason_cover)
        DuplicateMatchReason.SYNOPSIS_SIMILARITY -> stringResource(MR.strings.duplicate_reason_synopsis)
    }

    val progressText = when {
        topMatch.readCount > 0L && topMatch.chapterCount > 0L -> stringResource(
            MR.strings.duplicate_notice_chapters_read,
            topMatch.readCount.toInt(),
            topMatch.chapterCount.toInt(),
        )
        topMatch.chapterCount > 0L -> stringResource(
            MR.strings.duplicate_notice_chapters_total,
            topMatch.chapterCount.toInt(),
        )
        else -> null
    }

    val extraCountText = if (matches.size > 1) {
        stringResource(MR.strings.duplicate_notice_more_matches, matches.size - 1)
    } else {
        null
    }

    val subtitle = listOfNotNull(
        topMatch.manga.title,
        topMatch.sourceName.takeIf { it.isNotBlank() },
        progressText,
        extraCountText,
    ).joinToString(" · ")

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable {
                if (matches.size > 1) {
                    onShowAllMatches()
                } else {
                    onOpenManga(topMatch.manga.id)
                }
            },
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(badgeBgColor),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (isInLibrary) {
                        MaterialSymbols.Rounded.CollectionsBookmark
                    } else {
                        MaterialSymbols.AutoMirroredRounded.ChromeReaderMode
                    },
                    contentDescription = null,
                    tint = badgeTextColor,
                    modifier = Modifier.size(18.dp),
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (isInLibrary) {
                                MR.strings.duplicate_notice_in_library
                            } else {
                                MR.strings.duplicate_notice_previously_read
                            },
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = CircleShape,
                        color = badgeBgColor,
                        contentColor = badgeTextColor,
                    ) {
                        Text(
                            text = reasonLabel,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.82f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(modifier = Modifier.width(MaterialTheme.padding.small))

            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable { onOpenManga(topMatch.manga.id) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(MR.strings.duplicate_notice_open),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Icon(
                        imageVector = MaterialSymbols.AutoMirroredRounded.ArrowForward,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}
