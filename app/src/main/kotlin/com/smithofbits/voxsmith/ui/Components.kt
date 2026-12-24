package com.smithofbits.voxsmith.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** Filled, thumb-sized primary action. While loading it stays visually strong but ignores taps. */
@Composable
fun VoxPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: Glyph? = null,
    loading: Boolean = false,
    enabled: Boolean = true,
    minHeight: Dp = 56.dp,
    container: Color = MaterialTheme.colorScheme.primary,
    content: Color = MaterialTheme.colorScheme.onPrimary,
) {
    val cs = MaterialTheme.colorScheme
    val colors = ButtonDefaults.buttonColors(
        containerColor = container,
        contentColor = content,
        disabledContainerColor = if (loading) container.copy(alpha = 0.72f) else cs.onSurface.copy(alpha = 0.10f),
        disabledContentColor = if (loading) content.copy(alpha = 0.92f) else cs.onSurface.copy(alpha = 0.38f),
    )
    Button(
        onClick = onClick,
        enabled = enabled && !loading,
        modifier = modifier.heightIn(min = minHeight),
        shape = RoundedCornerShape(18.dp),
        colors = colors,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = content,
                strokeWidth = 2.2.dp,
            )
            Spacer(Modifier.width(10.dp))
        } else if (glyph != null) {
            VoxIcon(glyph, null, size = 19.dp, tint = LocalContentColor.current)
            Spacer(Modifier.width(10.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

/** Outlined secondary action with an optional tint for destructive or muted roles. */
@Composable
fun VoxSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: Glyph? = null,
    loading: Boolean = false,
    enabled: Boolean = true,
    minHeight: Dp = 52.dp,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    outlineColor: Color = MaterialTheme.colorScheme.outlineVariant,
) {
    val active = enabled && !loading
    OutlinedButton(
        onClick = onClick,
        enabled = active,
        modifier = modifier.heightIn(min = minHeight),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                loading -> contentColor.copy(alpha = 0.55f)
                enabled -> outlineColor
                else -> outlineColor.copy(alpha = 0.5f)
            },
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = if (loading) containerColor.copy(alpha = 0.9f) else containerColor.copy(alpha = 0.55f),
            disabledContentColor = if (loading) contentColor.copy(alpha = 0.9f) else contentColor.copy(alpha = 0.38f),
        ),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 13.dp),
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = contentColor,
                strokeWidth = 2.2.dp,
            )
            Spacer(Modifier.width(10.dp))
        } else if (glyph != null) {
            VoxIcon(glyph, null, size = 19.dp, tint = LocalContentColor.current)
            Spacer(Modifier.width(10.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

/** Square-touch-target icon action; [container] adds a tonal circular backing. */
@Composable
fun VoxIconButton(
    glyph: Glyph,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    container: Color? = null,
    size: Dp = 48.dp,
    iconSize: Dp = 21.dp,
) {
    val resolvedTint = if (enabled) tint else tint.copy(alpha = 0.38f)
    if (container != null) {
        Surface(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.size(size),
            shape = CircleShape,
            color = if (enabled) container else container.copy(alpha = 0.5f),
            contentColor = resolvedTint,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                VoxIcon(glyph, contentDescription, size = iconSize, tint = resolvedTint)
            }
        }
    } else {
        IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(size)) {
            VoxIcon(glyph, contentDescription, size = iconSize, tint = resolvedTint)
        }
    }
}

enum class BannerTone { Error, Warning, Info, Success }

/** Inline status, error, or guidance panel with an optional single action. */
@Composable
fun VoxBanner(
    tone: BannerTone,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    glyph: Glyph? = null,
    loading: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val vx = VoxTheme.colors
    val container: Color
    val content: Color
    val defaultGlyph: Glyph
    when (tone) {
        BannerTone.Error -> {
            container = cs.errorContainer
            content = cs.onErrorContainer
            defaultGlyph = Glyph.Warning
        }
        BannerTone.Warning -> {
            container = vx.warningContainer
            content = vx.onWarningContainer
            defaultGlyph = Glyph.Warning
        }
        BannerTone.Info -> {
            container = cs.primaryContainer
            content = cs.onPrimaryContainer
            defaultGlyph = Glyph.Info
        }
        BannerTone.Success -> {
            container = vx.successContainer
            content = vx.onSuccessContainer
            defaultGlyph = Glyph.Check
        }
    }
    val live = if (tone == BannerTone.Error || tone == BannerTone.Success) {
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    } else {
        Modifier
    }
    Surface(
        modifier = modifier.then(live),
        shape = RoundedCornerShape(18.dp),
        color = container,
        contentColor = content,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                if (loading) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(18.dp),
                        color = content,
                        strokeWidth = 2.2.dp,
                    )
                } else {
                    VoxIcon(
                        glyph = glyph ?: defaultGlyph,
                        contentDescription = null,
                        size = 19.dp,
                        tint = content,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, color = content)
                    if (message.isNotBlank()) {
                        Spacer(Modifier.height(3.dp))
                        Text(message, style = MaterialTheme.typography.bodyMedium, color = content)
                    }
                }
            }
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = onAction,
                    modifier = Modifier
                        .padding(start = 26.dp)
                        .heightIn(min = 40.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = content),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelLarge, color = content)
                    Spacer(Modifier.width(4.dp))
                    VoxIcon(Glyph.Chevron, null, size = 15.dp, tint = content)
                }
            }
        }
    }
}

@Composable
fun SectionLabel(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    Text(
        text = text.uppercase(Locale.ROOT),
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.5.sp),
        color = color,
    )
}

@Composable
fun VoxDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    )
}

/** Single-choice pill tabs. Selection is drawn with the ember primary and announced as a radio group. */
@Composable
fun ChoiceTabs(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(cs.surfaceContainerHigh)
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (selected) {
                            if (enabled) cs.primary else cs.primary.copy(alpha = 0.55f)
                        } else {
                            Color.Transparent
                        },
                    )
                    .selectable(
                        selected = selected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(index) },
                    )
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = when {
                        selected -> if (enabled) cs.onPrimary else cs.onPrimary.copy(alpha = 0.8f)
                        enabled -> cs.onSurfaceVariant
                        else -> cs.onSurfaceVariant.copy(alpha = 0.55f)
                    },
                    maxLines = 1,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Outlined input with Voxsmith's rounded, paper-on-ink styling. */
@Composable
fun VoxTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    supporting: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    maxLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        textStyle = MaterialTheme.typography.bodyLarge,
        label = { Text(label, style = MaterialTheme.typography.labelLarge) },
        placeholder = placeholder?.let { hint -> { Text(hint, style = MaterialTheme.typography.bodyLarge) } },
        trailingIcon = trailingIcon,
        supportingText = supporting?.let { help -> { Text(help, style = MaterialTheme.typography.bodySmall) } },
        isError = isError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = maxLines,
        shape = RoundedCornerShape(16.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = cs.onSurface,
            unfocusedTextColor = cs.onSurface,
            disabledTextColor = cs.onSurface.copy(alpha = 0.62f),
            focusedContainerColor = cs.surfaceContainerLow,
            unfocusedContainerColor = cs.surfaceContainerLow,
            disabledContainerColor = cs.surfaceContainerLow.copy(alpha = 0.6f),
            errorContainerColor = cs.surfaceContainerLow,
            cursorColor = cs.primary,
            errorCursorColor = cs.error,
            focusedBorderColor = cs.primary,
            unfocusedBorderColor = cs.outlineVariant,
            disabledBorderColor = cs.outlineVariant.copy(alpha = 0.55f),
            errorBorderColor = cs.error,
            focusedLabelColor = cs.primary,
            unfocusedLabelColor = cs.onSurfaceVariant,
            disabledLabelColor = cs.onSurfaceVariant.copy(alpha = 0.65f),
            errorLabelColor = cs.error,
            focusedPlaceholderColor = cs.onSurfaceVariant.copy(alpha = 0.7f),
            unfocusedPlaceholderColor = cs.onSurfaceVariant.copy(alpha = 0.7f),
            disabledPlaceholderColor = cs.onSurfaceVariant.copy(alpha = 0.45f),
            focusedSupportingTextColor = cs.onSurfaceVariant,
            unfocusedSupportingTextColor = cs.onSurfaceVariant,
            disabledSupportingTextColor = cs.onSurfaceVariant.copy(alpha = 0.6f),
            errorSupportingTextColor = cs.error,
            focusedTrailingIconColor = cs.onSurfaceVariant,
            unfocusedTrailingIconColor = cs.onSurfaceVariant,
            disabledTrailingIconColor = cs.onSurfaceVariant.copy(alpha = 0.45f),
            errorTrailingIconColor = cs.error,
        ),
    )
}
