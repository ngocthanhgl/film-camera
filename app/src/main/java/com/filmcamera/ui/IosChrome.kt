package com.filmcamera.ui

import android.provider.Settings
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.filmcamera.data.Prefs
import com.filmcamera.domain.Film
import com.filmcamera.ui.theme.FilmTokens

/** Shared iOS-style chrome for Roll / Settings / Photo detail. One accent: last-used film. */

val GlassColor: Color = Color(0xFF1C1C1E).copy(alpha = 0.85f)
val GlassBorder: Color = Color.White.copy(alpha = 0.12f)
val HairlineColor: Color = Color.White.copy(alpha = 0.08f)
val Muted55: Color = Color.White.copy(alpha = 0.55f)

@Composable
fun lastFilmAccent(): Color {
    val context = LocalContext.current
    Prefs.init(context)
    val id = Prefs.lastFilmId
    val film = Film.entries.firstOrNull { it.profileId == id } ?: Film.PORTRA_400
    return Color(film.accentArgb)
}

/** Reduce-motion from system animator scale (read once per composition entry). */
@Composable
fun rememberReduceMotionFromSettings(): Boolean {
    val context = LocalContext.current
    return remember {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
}

fun Modifier.glass(shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(20.dp)): Modifier =
    this.clip(shape).background(GlassColor).border(1.dp, GlassBorder, shape)

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(0.5.dp).background(HairlineColor))
}

/**
 * The app's single icon pack: Lucide (ISC License, https://lucide.dev) — 2px rounded-cap
 * stroke outline icons in the SF Symbols visual language. Actual SF Symbols are Apple
 * proprietary (unsuitable to bundle in a GPL Android build), so Lucide is the open
 * equivalent. Only the glyphs the app uses are vendored (res/drawable/ic_lucide_*.xml,
 * drawn from the upstream SVGs); every screen renders through [AppIcon] so all icons
 * share identical stroke weight, caps and tint behaviour. To add a glyph: vendor its
 * SVG path data as a new ic_lucide_*.xml with the same stroke attributes and add it here.
 */
object AppIcons {
    val Back = com.filmcamera.R.drawable.ic_lucide_chevron_left
    val ChevronRight = com.filmcamera.R.drawable.ic_lucide_chevron_right
    val ChevronDown = com.filmcamera.R.drawable.ic_lucide_chevron_down
    val Check = com.filmcamera.R.drawable.ic_lucide_check
    val Info = com.filmcamera.R.drawable.ic_lucide_info
    val Settings = com.filmcamera.R.drawable.ic_lucide_settings
    val Share = com.filmcamera.R.drawable.ic_lucide_share
    val Compare = com.filmcamera.R.drawable.ic_lucide_compare
    val Redevelop = com.filmcamera.R.drawable.ic_lucide_redevelop
    val Delete = com.filmcamera.R.drawable.ic_lucide_delete
    val Camera = com.filmcamera.R.drawable.ic_lucide_camera
    val Film = com.filmcamera.R.drawable.ic_lucide_film
    val Aperture = com.filmcamera.R.drawable.ic_lucide_aperture
    val Zap = com.filmcamera.R.drawable.ic_lucide_zap
    val Grid = com.filmcamera.R.drawable.ic_lucide_layout_grid
    val Layers = com.filmcamera.R.drawable.ic_lucide_layers
    val Search = com.filmcamera.R.drawable.ic_lucide_search
    val X = com.filmcamera.R.drawable.ic_lucide_x
    val Ellipsis = com.filmcamera.R.drawable.ic_lucide_ellipsis
}

/** One Lucide glyph, tinted. Size comes from [modifier] (default 22dp). */
@Composable
fun AppIcon(resId: Int, tint: Color, modifier: Modifier = Modifier) {
    androidx.compose.material3.Icon(
        painter = androidx.compose.ui.res.painterResource(resId),
        contentDescription = null,
        tint = tint,
        modifier = modifier.size(22.dp),
    )
}

/** Centred chevron-back button (48dp). */
@Composable
fun BackChevron(onClick: () -> Unit, description: String) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(AppIcons.Back, Color.White, Modifier.size(22.dp))
    }
}

/**
 * Shared top bar: back chevron left (48dp), centred title, optional trailing slot.
 * Status-bar/cutout inset respected via top padding computed by caller screen root.
 */
@Composable
fun IosTopBar(
    onBack: () -> Unit,
    backDescription: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Box(modifier = Modifier.fillMaxWidth().height(56.dp)) {
        BackChevron(onClick = onBack, description = backDescription)
        Box(
            modifier = Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = 64.dp),
            contentAlignment = Alignment.Center,
        ) { content() }
        if (trailing != null) {
            Box(modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp)) { trailing() }
        }
    }
}

/** Centred title text (Caveat) with optional muted subtitle line. */
@Composable
fun TopBarTitle(title: String, subtitle: String? = null) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = title,
            fontFamily = FilmTokens.displayFont(),
            color = Color.White,
            fontSize = 21.sp,
            maxLines = 1,
            softWrap = false,
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = FilmTokens.DataTextStyle,
                color = Muted55,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** iOS toggle: 51×31dp, track #39393D off / accent on, white thumb, spring slide. */
@Composable
fun IosToggle(
    checked: Boolean,
    accent: Color,
    reduceMotion: Boolean,
    description: String,
    interactive: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 2.dp,
        animationSpec = if (reduceMotion) tween(100) else spring(dampingRatio = 1f, stiffness = 420f),
        label = "iosToggle",
    )
    val base = if (interactive) {
        Modifier
            .size(width = 51.dp, height = 31.dp)
            .clip(RoundedCornerShape(50))
            .background(if (checked) accent else Color(0xFF39393D))
            .clickable { onChange(!checked) }
            .semantics {
                contentDescription = description
                this.toggleableState = androidx.compose.ui.state.ToggleableState(checked)
                role = Role.Switch
            }
    } else {
        // Caller owns the clickable row and semantics.
        Modifier
            .size(width = 51.dp, height = 31.dp)
            .clip(RoundedCornerShape(50))
            .background(if (checked) accent else Color(0xFF39393D))
    }
    Box(modifier = base) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset(x = thumbOffset.coerceIn(2.dp, 22.dp))
                .size(27.dp)
                .background(Color.White, CircleShape),
        )
    }
}

/** Full-width two-way segmented control with sliding accent highlight (spring, no relayout of labels). */
@Composable
fun IosSegmented(
    options: List<String>,
    selected: Int,
    accent: Color,
    reduceMotion: Boolean,
    description: String,
    trackColor: Color = GlassColor,
    borderColor: Color = GlassBorder,
    labelStyle: androidx.compose.ui.text.TextStyle = FilmTokens.DataTextStyle,
    unselectedColor: Color = Muted55,
    onSelect: (Int) -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(50))
            .background(trackColor)
            .then(if (borderColor != Color.Transparent) Modifier.border(1.dp, borderColor, RoundedCornerShape(50)) else Modifier)
            .semantics { contentDescription = description },
    ) {
        val sel = selected.coerceIn(0, (options.size - 1).coerceAtLeast(0))
        // Inset pill (4dp all around, lens-capsule language): the selected
        // segment floats inside the track instead of bleeding to its edges.
        val segW = (maxWidth - 8.dp) / options.size
        val offset by animateDpAsState(
            targetValue = 4.dp + segW * sel,
            animationSpec = if (reduceMotion) tween(100) else spring(dampingRatio = 0.75f, stiffness = 320f),
            label = "segmentSlide",
        )
        Box(
            modifier = Modifier
                .offset(x = offset, y = 4.dp)
                .width(segW)
                .height(40.dp)
                .clip(RoundedCornerShape(50))
                .background(accent),
        )
        Row(modifier = Modifier.matchParentSize().padding(horizontal = 4.dp)) {
            options.forEachIndexed { index, label ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clickable { onSelect(index) }
                        .semantics {
                            contentDescription = label
                            this.selected = index == sel
                            role = Role.Tab
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = labelStyle,
                        color = if (index == sel) Color.Black else unselectedColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
    }
}

/** Viewer toolbar glyphs, all from the Lucide pack (see [AppIcons]). */
enum class ToolbarGlyph { SHARE, COMPARE, REDEVELOP, DELETE, INFO }

@Composable
fun ToolbarGlyphIcon(glyph: ToolbarGlyph, tint: Color, modifier: Modifier = Modifier) {
    val resId = when (glyph) {
        ToolbarGlyph.SHARE -> AppIcons.Share
        ToolbarGlyph.COMPARE -> AppIcons.Compare
        ToolbarGlyph.REDEVELOP -> AppIcons.Redevelop
        ToolbarGlyph.DELETE -> AppIcons.Delete
        ToolbarGlyph.INFO -> AppIcons.Info
    }
    AppIcon(resId, tint, modifier)
}
