package com.smithofbits.voxsmith.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smithofbits.voxsmith.network.Session

/**
 * Session browser shown after a saved connection is ready. Each row carries the title,
 * directory, and project id; the selected session keeps a persistent primary border and badge.
 */
@Composable
fun SessionsScreen(
    sessions: List<Session>,
    selected: Session?,
    busy: Boolean,
    error: String?,
    more: Boolean,
    origin: String,
    username: String,
    callActive: Boolean,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onSelect: (Session) -> Unit,
    onOpenSettings: () -> Unit,
    onResumeSelected: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val host = origin.trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .trimEnd('/')
        .ifBlank { "Saved server" }
    val selectedMissing = selected != null && sessions.none { it.id == selected.id }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(cs.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        LazyColumn(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .fillMaxHeight(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "topbar") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    VoxMark(size = 36.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Voxsmith", style = MaterialTheme.typography.headlineSmall, color = cs.onSurface)
                    Spacer(Modifier.weight(1f))
                    VoxIconButton(
                        glyph = Glyph.Sliders,
                        contentDescription = "Connection and voice settings",
                        onClick = onOpenSettings,
                        container = cs.surfaceContainerHigh,
                    )
                }
            }

            item(key = "header") {
                Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(Modifier.weight(1f)) {
                            SectionLabel("Sessions")
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "Choose a session.",
                                style = MaterialTheme.typography.headlineLarge,
                                color = cs.onBackground,
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                VoxIcon(
                                    glyph = Glyph.Lock,
                                    contentDescription = null,
                                    size = 13.dp,
                                    tint = cs.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "$host · $username",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = when {
                                    busy && sessions.isEmpty() -> "Connecting…"
                                    sessions.isEmpty() -> "No sessions loaded"
                                    sessions.size == 1 -> "1 session available"
                                    else -> "${sessions.size} sessions available"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        if (busy) {
                            Box(
                                modifier = Modifier
                                    .padding(top = 22.dp)
                                    .size(48.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp),
                                    color = cs.primary,
                                    strokeWidth = 2.4.dp,
                                )
                            }
                        } else {
                            VoxIconButton(
                                glyph = Glyph.Refresh,
                                contentDescription = "Refresh sessions",
                                onClick = onRefresh,
                                enabled = !callActive,
                                container = cs.surfaceContainerHigh,
                                modifier = Modifier.padding(top = 22.dp),
                            )
                        }
                    }
                }
            }

            if (callActive) {
                item(key = "ending") {
                    VoxBanner(
                        tone = BannerTone.Info,
                        title = "Ending the current call…",
                        message = "Wait a moment before choosing another session.",
                        loading = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (error != null) {
                item(key = "error") {
                    VoxBanner(
                        tone = BannerTone.Error,
                        title = if (sessions.isEmpty()) "Couldn't load sessions" else "Refresh failed",
                        message = error,
                        actionLabel = "Retry",
                        onAction = onRefresh,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (selectedMissing && selected != null) {
                item(key = "pinned") {
                    SelectedSessionStrip(
                        session = selected,
                        enabled = !callActive,
                        onClick = onResumeSelected,
                    )
                }
            }

            if (sessions.isEmpty()) {
                item(key = "empty") {
                    when {
                        busy -> SessionsLoadingCard()
                        error != null -> SessionsUnavailableCard()
                        else -> SessionsEmptyCard(busy = busy, onRefresh = onRefresh)
                    }
                }
            } else {
                items(items = sessions, key = { it.id }) { session ->
                    SessionCard(
                        session = session,
                        isSelected = session.id == selected?.id,
                        enabled = !callActive,
                        onClick = { onSelect(session) },
                    )
                }
                item(key = "footer") {
                    if (more) {
                        VoxSecondaryButton(
                            text = if (busy) "Loading more…" else "Load more sessions",
                            onClick = onLoadMore,
                            loading = busy,
                            enabled = !callActive,
                            glyph = if (busy) null else Glyph.ChevronDown,
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        )
                    } else {
                        Text(
                            text = if (sessions.size == 1) {
                                "1 session · end of list"
                            } else {
                                "${sessions.size} sessions · end of list"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionCard(
    session: Session,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                selected = isSelected
                role = Role.Button
            },
        shape = RoundedCornerShape(20.dp),
        color = if (isSelected) cs.surfaceContainerLowest else cs.surfaceContainerLow,
        border = BorderStroke(
            width = if (isSelected) 2.dp else 1.dp,
            color = if (isSelected) cs.primary else cs.outlineVariant.copy(alpha = 0.75f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = session.title.ifBlank { "Untitled session" },
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    VoxIcon(
                        glyph = Glyph.Folder,
                        contentDescription = null,
                        size = 15.dp,
                        tint = cs.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = session.directory.ifBlank { "No directory" },
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        ),
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Spacer(Modifier.height(9.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Project",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(7.dp))
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier.widthIn(max = 190.dp),
                    ) {
                        Text(
                            text = session.projectId.ifBlank { "—" },
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            if (isSelected) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = cs.primary,
                ) {
                    Row(
                        modifier = Modifier.padding(start = 8.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        VoxIcon(Glyph.Check, null, size = 13.dp, tint = cs.onPrimary)
                        Spacer(Modifier.width(4.dp))
                        Text("Selected", style = MaterialTheme.typography.labelSmall, color = cs.onPrimary)
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(cs.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    VoxIcon(Glyph.Chevron, null, size = 16.dp, tint = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun SelectedSessionStrip(
    session: Session,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { role = Role.Button },
        shape = RoundedCornerShape(18.dp),
        color = cs.primaryContainer,
        contentColor = cs.onPrimaryContainer,
        border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.55f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(cs.primary.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                VoxIcon(Glyph.Check, null, size = 18.dp, tint = cs.onPrimaryContainer)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = "SELECTED SESSION",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                    color = cs.onPrimaryContainer.copy(alpha = 0.8f),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = session.title.ifBlank { "Untitled session" },
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.onPrimaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "Open call page",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onPrimaryContainer.copy(alpha = 0.85f),
                )
            }
            Spacer(Modifier.width(8.dp))
            VoxIcon(Glyph.Chevron, null, size = 18.dp, tint = cs.onPrimaryContainer)
        }
    }
}

@Composable
private fun SessionsLoadingCard() {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.7f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                color = cs.primary,
                strokeWidth = 2.6.dp,
            )
            Spacer(Modifier.height(16.dp))
            Text("Loading sessions…", style = MaterialTheme.typography.titleMedium, color = cs.onSurface)
            Spacer(Modifier.height(6.dp))
            Text(
                "Checking your saved connection and fetching recent sessions from the server.",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun SessionsUnavailableCard() {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.7f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            VoxMark(size = 52.dp)
            Spacer(Modifier.height(16.dp))
            Text("No sessions to show", style = MaterialTheme.typography.headlineSmall, color = cs.onSurface)
            Spacer(Modifier.height(8.dp))
            Text(
                "Sessions appear here once Voxsmith can reach your server. Retry above, or open connection settings from the top right.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun SessionsEmptyCard(
    busy: Boolean,
    onRefresh: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.7f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            VoxMark(size = 56.dp)
            Spacer(Modifier.height(18.dp))
            Text("No sessions yet", style = MaterialTheme.typography.headlineSmall, color = cs.onSurface)
            Spacer(Modifier.height(8.dp))
            Text(
                "Start a session on your OpenCode server, then refresh this list. If you just connected, give the server a moment.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(18.dp))
            VoxSecondaryButton(
                text = "Refresh",
                onClick = onRefresh,
                glyph = Glyph.Refresh,
                enabled = !busy,
                modifier = Modifier.widthIn(max = 220.dp).fillMaxWidth(),
            )
        }
    }
}
