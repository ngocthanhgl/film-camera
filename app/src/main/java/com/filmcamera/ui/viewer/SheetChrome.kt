package com.filmcamera.ui.viewer

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.filmcamera.R
import com.filmcamera.ui.AppIcon
import com.filmcamera.ui.AppIcons
import com.filmcamera.ui.IosSegmented
import com.filmcamera.ui.IosToggle
import com.filmcamera.ui.theme.bottomSystemInset
import kotlinx.coroutines.delay

/** Surface and type tokens for the iOS inset-grouped Develop sheet. */
object SheetTokens {
    val Page = Color(0xFF1C1C1E)
    val Card = Color(0xFF2C2C2E)
    val Control = Color(0xFF3A3A3C)
    val HighlightBorder = Color.White.copy(alpha = 0.12f)
    val MenuBorder = Color.White.copy(alpha = 0.10f)
    val Separator = Color.White.copy(alpha = 0.12f)
    val TextPrimary = Color.White
    val TextSecondary = Color.White.copy(alpha = 0.62f)
    val TextTertiary = Color.White.copy(alpha = 0.55f)
    val TextDisabled = Color.White.copy(alpha = 0.38f)
    val Destructive = Color(0xFFFF6B5E)
    val SliderTrackOff = Color(0xFF5A5A5E)
    val Scrim = Color.Black.copy(alpha = 0.45f)

    val Headline = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    val Body = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal)
    val Value = TextStyle(
        fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp, fontFeatureSettings = "tnum",
    )
    val Subhead = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
    val Footnote = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal)
    val FootnoteMedium = TextStyle(
        fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp,
    )
    val SegLabel = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
    val Caption2 = TextStyle(
        fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    )
}

/** Accent that stays legible (WCAG AA 4.5:1) as text on [surface]. */
@Composable
fun readableAccent(accent: Color, surface: Color = SheetTokens.Card): Color =
    Color(readableAccentArgb(accent.toArgb(), surface.toArgb()))

@Composable
fun SheetSeparator(modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().padding(start = 12.dp).height(0.5.dp).background(SheetTokens.Separator),
    )
}

/** Inset-grouped card: title + change summary header, chevron, optional ⓘ guide button. */
@Composable
fun SheetCard(
    title: String,
    summary: String,
    hasChanges: Boolean,
    expanded: Boolean,
    accent: Color,
    reduceMotion: Boolean,
    onToggle: () -> Unit,
    onInfo: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = if (reduceMotion) tween(0) else spring(dampingRatio = 0.8f, stiffness = 380f),
        label = "sheetCardChevron",
    )
    val reveal = remember { BringIntoViewRequester() }
    var wasExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        if (expanded && !wasExpanded) {
            delay(32)
            reveal.bringIntoView()
        }
        wasExpanded = expanded
    }
    val accentText = readableAccent(accent, SheetTokens.Card)
    val infoDesc = stringResource(R.string.sheet_about, title)
    Column(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (pressed) SheetTokens.Control else SheetTokens.Card),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).heightIn(min = 56.dp)
                    .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onToggle)
                    .semantics { contentDescription = "$title, $summary" }
                    .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = if (onInfo != null) 4.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        title, style = SheetTokens.Headline, color = SheetTokens.TextPrimary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        summary, style = SheetTokens.Footnote,
                        color = if (hasChanges) accentText else SheetTokens.TextSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                AppIcon(
                    AppIcons.ChevronDown, SheetTokens.TextSecondary,
                    Modifier.size(16.dp).graphicsLayer { rotationZ = chevronRotation },
                )
            }
            if (onInfo != null) {
                Box(
                    modifier = Modifier.size(48.dp).clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onInfo)
                        .semantics { contentDescription = infoDesc },
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(AppIcons.Info, SheetTokens.TextSecondary, Modifier.size(18.dp))
                }
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = if (reduceMotion) tween(0) else spring(dampingRatio = 0.9f, stiffness = 500f),
            ) + fadeIn(tween(if (reduceMotion) 0 else 120)),
            exit = shrinkVertically(tween(if (reduceMotion) 0 else 180)) + fadeOut(tween(if (reduceMotion) 0 else 90)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().bringIntoViewRequester(reveal).padding(bottom = 4.dp),
            ) { content() }
        }
    }
}

@Composable
fun SheetIntro(text: String) {
    Text(
        text, style = SheetTokens.Footnote, color = SheetTokens.TextSecondary,
        maxLines = 2, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 8.dp),
    )
}

@Composable
fun SheetFooter(text: String, accent: Boolean = false, accentText: Color = SheetTokens.TextSecondary) {
    Text(
        text, style = SheetTokens.Footnote,
        color = if (accent) accentText else SheetTokens.TextSecondary,
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
    )
}

/** Uppercase iOS group header; draws the inset hairline above every group after the first. */
@Composable
fun SheetGroupHeader(text: String, first: Boolean = false) {
    if (!first) SheetSeparator()
    Text(
        text.uppercase(), style = SheetTokens.FootnoteMedium, color = SheetTokens.TextSecondary,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 4.dp),
    )
}

/** 6dp accent dot marking a changed control. */
@Composable
fun ChangedDot(color: Color) {
    Box(Modifier.size(6.dp).clip(CircleShape).background(color))
}

/** Right-aligned value readout; when changed it becomes a 48dp tap target that resets to default. */
@Composable
fun SheetValueText(
    valueText: String,
    changed: Boolean,
    accentText: Color,
    resetDescription: String?,
    onReset: (() -> Unit)?,
) {
    if (changed && onReset != null) {
        Box(
            modifier = Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onReset)
                .then(
                    if (resetDescription != null) {
                        Modifier.semantics { contentDescription = resetDescription }
                    } else Modifier
                )
                .padding(start = 8.dp),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Text(valueText, style = SheetTokens.Value, color = accentText, maxLines = 1, softWrap = false)
        }
    } else {
        Text(
            valueText, style = SheetTokens.Value,
            color = if (changed) accentText else SheetTokens.TextSecondary,
            maxLines = 1, softWrap = false,
        )
    }
}

fun Modifier.chevronRotation(up: Boolean): Modifier = graphicsLayer { rotationZ = if (up) 180f else 0f }

/** Plain 48dp row: optional tap action, value readout (tap-to-reset when changed), chevron. */
@Composable
fun SheetRow(
    label: String,
    valueText: String,
    accentText: Color,
    modifier: Modifier = Modifier,
    changed: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailingChevron: Boolean = false,
    chevronUp: Boolean = false,
    showDivider: Boolean = true,
    showDot: Boolean = changed,
    resetDescription: String? = null,
    onReset: (() -> Unit)? = null,
) {
    Column(modifier.fillMaxWidth()) {
        if (showDivider) SheetSeparator()
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (changed && showDot) {
                ChangedDot(accentText)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                label, style = SheetTokens.Body,
                color = if (changed) accentText else SheetTokens.TextPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            SheetValueText(valueText, changed, accentText, resetDescription, onReset)
            if (trailingChevron) {
                Spacer(Modifier.width(6.dp))
                AppIcon(
                    AppIcons.ChevronDown,
                    if (changed) accentText else SheetTokens.TextSecondary,
                    Modifier.size(16.dp).chevronRotation(chevronUp),
                )
            }
        }
    }
}

/** Whole-row toggleable switch (48dp row, non-interactive 51×31 switch visual). */
@Composable
fun SheetToggleRow(
    label: String,
    checked: Boolean,
    accent: Color,
    accentText: Color,
    reduceMotion: Boolean,
    description: String,
    modifier: Modifier = Modifier,
    changed: Boolean = false,
    showDivider: Boolean = true,
    showDot: Boolean = changed,
    onCheckedChange: (Boolean) -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        if (showDivider) SheetSeparator()
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
                .semantics { contentDescription = description }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (changed && showDot) {
                ChangedDot(accentText)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                label, style = SheetTokens.Body,
                color = if (changed) accentText else SheetTokens.TextPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            IosToggle(
                checked = checked, accent = accent, reduceMotion = reduceMotion,
                description = description, onChange = onCheckedChange, interactive = false,
            )
        }
    }
}

/** 48dp circular − / + stepper glyph. */
@Composable
fun SheetStepGlyph(symbol: String, description: String, accentText: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier.size(48.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            symbol, color = accentText, maxLines = 1, softWrap = false,
            style = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
        )
    }
}

/** Label + value row above a slider, slider slot, optional tick labels. */
@Composable
fun SheetSliderBlock(
    label: String,
    valueText: String,
    changed: Boolean,
    accentText: Color,
    defaultText: String,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
    showDivider: Boolean = true,
    showDot: Boolean = changed,
    ticks: List<String>? = null,
    slider: @Composable () -> Unit,
) {
    val resetDesc = stringResource(R.string.sheet_reset_value, label, defaultText)
    Column(modifier.fillMaxWidth()) {
        if (showDivider) SheetSeparator()
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                .heightIn(min = if (changed) 48.dp else 24.dp)
                .padding(top = if (changed) 0.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (changed && showDot) {
                ChangedDot(accentText)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                label, style = SheetTokens.Body,
                color = if (changed) accentText else SheetTokens.TextPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            SheetValueText(valueText, changed, accentText, resetDesc, onReset)
        }
        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) { slider() }
        if (ticks != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                for (tick in ticks) {
                    Text(tick, style = SheetTokens.Caption2, color = SheetTokens.TextSecondary, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/** Label row above an IosSegmented control, restyled for inset-grouped cards. */
@Composable
fun SheetSegmentedBlock(
    label: String,
    options: List<String>,
    selected: Int,
    accent: Color,
    accentText: Color,
    reduceMotion: Boolean,
    description: String,
    modifier: Modifier = Modifier,
    changed: Boolean = false,
    showDot: Boolean = changed,
    showDivider: Boolean = true,
    onSelect: (Int) -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        if (showDivider) SheetSeparator()
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (changed && showDot) {
                ChangedDot(accentText)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                label, style = SheetTokens.Body,
                color = if (changed) accentText else SheetTokens.TextPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Box(modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
            IosSegmented(
                options = options, selected = selected, accent = accent,
                reduceMotion = reduceMotion, description = description, onSelect = onSelect,
                trackColor = SheetTokens.Control, borderColor = Color.Transparent,
                labelStyle = SheetTokens.SegLabel, unselectedColor = SheetTokens.TextSecondary,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// iOS-style anchored menu (replaces Material DropdownMenu inside the sheet)
// ---------------------------------------------------------------------------

data class IosMenuItem(
    val title: String,
    val subtitle: String? = null,
    val destructive: Boolean = false,
    val enabled: Boolean = true,
    val checked: Boolean = false,
    val dividerBefore: Boolean = false,
    val onSelect: () -> Unit,
)

private class SheetMenuPositionProvider(
    private val alignEnd: Boolean,
    private val gapPx: Int,
    private val marginPx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val w = popupContentSize.width
        val h = popupContentSize.height
        val rawX = if (alignEnd) anchorBounds.right - w else anchorBounds.left
        val maxX = maxOf(marginPx, windowSize.width - w - marginPx)
        val x = rawX.coerceIn(marginPx, maxX)
        val below = anchorBounds.bottom + gapPx
        val above = anchorBounds.top - gapPx - h
        val maxY = maxOf(marginPx, windowSize.height - h - marginPx)
        val y = if (below + h <= windowSize.height - marginPx || above < marginPx) {
            below.coerceIn(marginPx, maxY)
        } else {
            above.coerceIn(marginPx, maxY)
        }
        return IntOffset(x, y)
    }
}

/** Anchor content + popup menu sized to the anchor, clamped 240–320dp, flipping above when needed. */
@Composable
fun SheetMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    items: List<IosMenuItem>,
    accent: Color,
    modifier: Modifier = Modifier,
    alignEnd: Boolean = false,
    minWidth: Dp = 240.dp,
    maxWidth: Dp = 320.dp,
    content: @Composable () -> Unit,
) {
    var anchorWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    Box(modifier.onGloballyPositioned { anchorWidthPx = it.size.width }) {
        content()
        if (expanded && items.isNotEmpty()) {
            val widthDp = if (anchorWidthPx == 0) {
                minWidth
            } else {
                with(density) { anchorWidthPx.toDp() }.coerceIn(minWidth, maxWidth)
            }
            val provider = remember(alignEnd, density) {
                SheetMenuPositionProvider(
                    alignEnd = alignEnd,
                    gapPx = with(density) { 4.dp.roundToPx() },
                    marginPx = with(density) { 8.dp.roundToPx() },
                )
            }
            Popup(
                popupPositionProvider = provider,
                onDismissRequest = onDismiss,
                properties = PopupProperties(focusable = true),
            ) {
                Column(
                    modifier = Modifier
                        .width(widthDp)
                        .heightIn(max = 360.dp)
                        .shadow(16.dp, RoundedCornerShape(14.dp))
                        .clip(RoundedCornerShape(14.dp))
                        .background(SheetTokens.Card)
                        .border(0.5.dp, SheetTokens.MenuBorder, RoundedCornerShape(14.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                ) {
                    items.forEachIndexed { index, item ->
                        if (index > 0 && item.dividerBefore) {
                            Box(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                                    .height(0.5.dp).background(SheetTokens.Separator),
                            )
                        }
                        val titleColor = when {
                            !item.enabled -> SheetTokens.TextDisabled
                            item.destructive -> SheetTokens.Destructive
                            else -> SheetTokens.TextPrimary
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(enabled = item.enabled, role = Role.Button) { item.onSelect() }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    item.title, style = SheetTokens.Body, color = titleColor,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                if (item.subtitle != null) {
                                    Text(
                                        item.subtitle, style = SheetTokens.Footnote,
                                        color = SheetTokens.TextSecondary,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 1.dp),
                                    )
                                }
                            }
                            if (item.checked) {
                                Spacer(Modifier.width(12.dp))
                                AppIcon(AppIcons.Check, accent, Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Custom alert and control guide sheet (no Material dialogs inside the sheet)
// ---------------------------------------------------------------------------

@Composable
fun IosAlert(
    title: String,
    message: String,
    confirmLabel: String,
    dismissLabel: String,
    confirmDestructive: Boolean,
    cancelTint: Color,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler { onDismiss() }
    Box(
        modifier = Modifier.fillMaxSize().background(SheetTokens.Scrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp).widthIn(min = 270.dp, max = 320.dp)
                .shadow(20.dp, RoundedCornerShape(14.dp))
                .clip(RoundedCornerShape(14.dp))
                .background(SheetTokens.Card)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
        ) {
            Text(
                title, style = SheetTokens.Headline, color = SheetTokens.TextPrimary,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp),
            )
            Text(
                message, style = SheetTokens.Footnote, color = SheetTokens.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            )
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(SheetTokens.Separator))
            Row(Modifier.fillMaxWidth().height(48.dp)) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Button, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        dismissLabel, style = SheetTokens.Body.copy(fontWeight = FontWeight.SemiBold),
                        color = cancelTint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
                Box(Modifier.width(0.5.dp).fillMaxHeight().background(SheetTokens.Separator))
                Box(
                    modifier = Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Button, onClick = onConfirm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        confirmLabel, style = SheetTokens.Body,
                        color = if (confirmDestructive) SheetTokens.Destructive else cancelTint,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
            }
        }
    }
}

data class GuideEntry(val label: String, val value: String, val default: String, val help: String)

data class GuideContent(val title: String, val subtitle: String, val entries: List<GuideEntry>)

/** Bottom-sheet guide listing the controls of one card with value / default and help. */
@Composable
fun ControlGuideSheet(content: GuideContent, accentText: Color, onDismiss: () -> Unit) {
    BackHandler { onDismiss() }
    Box(
        modifier = Modifier.fillMaxSize().background(SheetTokens.Scrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onDismiss() },
    ) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            val maxSheetHeight = maxHeight * 0.75f
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = maxSheetHeight)
                    .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .background(SheetTokens.Page)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {}
                    .padding(bottom = bottomSystemInset()),
            ) {
                Box(
                    Modifier.padding(top = 8.dp).align(Alignment.CenterHorizontally)
                        .size(width = 36.dp, height = 4.dp).clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.30f)),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 20.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        content.title, style = SheetTokens.Headline, color = SheetTokens.TextPrimary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier.height(48.dp).clip(RoundedCornerShape(50))
                            .clickable(role = Role.Button, onClick = onDismiss)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(stringResource(R.string.sheet_guide_done), style = SheetTokens.Subhead, color = accentText, maxLines = 1)
                    }
                }
                if (content.subtitle.isNotBlank()) {
                    Text(
                        content.subtitle, style = SheetTokens.Footnote, color = SheetTokens.TextSecondary,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
                    )
                }
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                ) {
                    content.entries.forEachIndexed { index, entry ->
                        if (index > 0) {
                            Box(
                                Modifier.fillMaxWidth().padding(horizontal = 20.dp)
                                    .height(0.5.dp).background(SheetTokens.Separator),
                            )
                        }
                        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    entry.label, style = SheetTokens.Body, color = SheetTokens.TextPrimary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    "${entry.value} / ${entry.default}", style = SheetTokens.Footnote,
                                    color = SheetTokens.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 150.dp),
                                )
                            }
                            Text(
                                entry.help, style = SheetTokens.Footnote, color = SheetTokens.TextSecondary,
                                maxLines = 3, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}
