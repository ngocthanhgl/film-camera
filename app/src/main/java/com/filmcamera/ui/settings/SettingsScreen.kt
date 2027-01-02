package com.filmcamera.ui.settings

import android.content.Intent
import android.net.Uri
import android.widget.Toast

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.filmcamera.R
import com.filmcamera.data.Prefs
import com.filmcamera.data.UpdateChecker
import com.filmcamera.data.UpdateInfo
import com.filmcamera.domain.GridType
import com.filmcamera.engine.EngineMode
import com.filmcamera.engine.displayLabel
import com.filmcamera.ui.IosSegmented
import com.filmcamera.ui.IosToggle
import com.filmcamera.ui.IosTopBar
import com.filmcamera.ui.Muted55
import com.filmcamera.ui.glass
import com.filmcamera.ui.lastFilmAccent
import com.filmcamera.ui.rememberReduceMotionFromSettings
import com.filmcamera.ui.theme.FilmTokens
import com.filmcamera.ui.theme.bottomSystemInset
import com.filmcamera.ui.theme.topSystemInset

/**
 * Settings — iOS-style grouped inset cards, one accent (last-used film), no Material chrome.
 * Order: Output, Camera, Viewfinder, About.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LocalContextGetResourceValueCall")
@Composable
fun SettingsScreen(onBack: () -> Unit, onGridChanged: (GridType) -> Unit = {}) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    Prefs.init(context)
    val accent = lastFilmAccent()
    val reduceMotion = rememberReduceMotionFromSettings()
    var keepDng by remember { mutableStateOf(Prefs.keepDng) }
    var engineMode by remember { mutableStateOf(Prefs.engineMode) }
    var gamut by remember { mutableStateOf(Prefs.gamut) }
    var haptics by remember { mutableStateOf(Prefs.haptics) }
    var exportDng by remember { mutableStateOf(Prefs.exportDng) }
    var exportDebugBundle by remember { mutableStateOf(Prefs.exportDebugBundle) }
    var saveState by remember { mutableStateOf(Prefs.saveState) }
    var shutterKeyIndex by remember {
        mutableStateOf(listOf("OFF", "VOLUME_UP", "VOLUME_DOWN").indexOf(Prefs.shutterVolumeKey).coerceAtLeast(0))
    }
    var grid by remember { mutableStateOf(Prefs.grid) }
    var showLicenses by remember { mutableStateOf(false) }
    var showGridPicker by remember { mutableStateOf(false) }
    var updateChecking by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    val updateScope = rememberCoroutineScope()
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
    }
    val displayFont = FilmTokens.displayFont()
    fun tick() { if (Prefs.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
    fun checkForUpdates() {
        if (updateChecking) return
        tick()
        updateChecking = true
        updateScope.launch {
            val result = withContext(Dispatchers.IO) { UpdateChecker.checkForUpdate(version) }
            updateChecking = false
            result.fold(
                onSuccess = { info ->
                    if (info != null) {
                        updateInfo = info
                    } else {
                        Toast.makeText(
                            context,
                            context.getString(R.string.update_up_to_date, version),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
                onFailure = { e ->
                    Toast.makeText(
                        context,
                        e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.update_check_failed),
                        Toast.LENGTH_LONG,
                    ).show()
                },
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(FilmTokens.Bg)
            .padding(top = topSystemInset()),
    ) {
        IosTopBar(onBack = onBack, backDescription = stringResource(R.string.back_action)) {
            Text(stringResource(R.string.settings_title), fontFamily = displayFont, color = Color.White, fontSize = 28.sp)
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            IosGroup(stringResource(R.string.output_section), displayFont) {
                IosRow(label = "Engine", last = false) {
                    IosSegmented(
                        options = EngineMode.entries.map { it.displayLabel() },
                        selected = engineMode.ordinal,
                        accent = accent,
                        reduceMotion = reduceMotion,
                        description = "Engine",
                    ) { index ->
                        engineMode = EngineMode.entries[index.coerceIn(0, EngineMode.entries.lastIndex)]
                        Prefs.engineMode = engineMode
                        tick()
                    }
                }
                IosFooter("Digital looks are independent simulations inspired by digital film-simulation cameras; not affiliated with Fujifilm")
                IosSeparator()
                IosRow(label = "Colour space", last = false) {
                    IosSegmented(
                        options = listOf("sRGB", "Display P3"),
                        selected = gamut,
                        accent = accent,
                        reduceMotion = reduceMotion,
                        description = "Colour space",
                    ) { index -> gamut = index; Prefs.gamut = index; tick() }
                }
                IosSeparator()
                IosValueRow("Output format", "JPEG")
                IosSeparator()
                IosToggleRow(
                    label = "Keep RAW (DNG)", checked = keepDng, accent = accent,
                    reduceMotion = reduceMotion, hapticsOn = Prefs.haptics, onTick = { tick() },
                ) {
                    keepDng = it
                    Prefs.keepDng = it
                    com.filmcamera.diagnostics.CrashReporter.diag(context, "settings: keepRaw=$it")
                }
                IosFooter("Turn on before shooting to re-develop photos on another film later")
                IosSeparator()
                IosToggleRow(
                    label = "Export RAW next to photo", checked = exportDng, accent = accent,
                    reduceMotion = reduceMotion, hapticsOn = Prefs.haptics, onTick = { tick() },
                ) { exportDng = it; Prefs.exportDng = it }
                IosFooter("Also copies the RAW next to the photo so you can share or calibrate from it")
                IosSeparator()
                IosToggleRow(
                    label = "Export debug bundle", checked = exportDebugBundle, accent = accent,
                    reduceMotion = reduceMotion, hapticsOn = Prefs.haptics, onTick = { tick() },
                ) {
                    exportDebugBundle = it
                    Prefs.exportDebugBundle = it
                }
                IosFooter("Copies the full-size DNG, native decode/timing JSON, and develop manifest beside each JPEG in DCIM/FilmCamera. Turn off to stop exporting; delete those files there to remove existing bundles.")
            }

            IosGroup(stringResource(R.string.camera_section), displayFont) {
                IosToggleRow(
                    label = "Haptics", checked = haptics, accent = accent,
                    reduceMotion = reduceMotion, hapticsOn = true, onTick = {},
                ) { haptics = it; Prefs.haptics = it }
                IosSeparator()
                IosToggleRow(
                    label = stringResource(R.string.save_state), checked = saveState, accent = accent,
                    reduceMotion = reduceMotion, hapticsOn = Prefs.haptics, onTick = { tick() },
                ) { on ->
                    saveState = on
                    Prefs.saveState = on
                    if (!on) Prefs.clearSessionState()
                }
                IosFooter(stringResource(R.string.save_state_subtitle))
                IosSeparator()
                IosRow(label = "Shutter button", last = false) {
                    IosSegmented(
                        options = listOf("Off", "Volume up", "Volume down"),
                        selected = shutterKeyIndex,
                        accent = accent,
                        reduceMotion = reduceMotion,
                        description = "Shutter button",
                    ) { index ->
                        shutterKeyIndex = index
                        Prefs.shutterVolumeKey = listOf("OFF", "VOLUME_UP", "VOLUME_DOWN")[index.coerceIn(0, 2)]
                        tick()
                    }
                }
                IosFooter("The chosen volume key takes a photo while the camera screen is open, without changing the volume.")
            }

            IosGroup(stringResource(R.string.viewfinder_section), displayFont) {
                val gridLabels = mapOf(
                    GridType.OFF to "Off", GridType.THIRDS to "Thirds", GridType.GOLDEN to "Golden",
                    GridType.GRID_4X4 to "4×4", GridType.CROSSHAIR to "Cross",
                )
                val current = runCatching { GridType.valueOf(grid) }.getOrDefault(GridType.OFF)
                IosChevronRow(label = "Grid", value = gridLabels[current] ?: "Off") { showGridPicker = true }
            }

            IosGroup(stringResource(R.string.about_section), displayFont) {
                IosValueRow("Version", version)
                IosSeparator()
                IosValueRow("Developed by", "ngocthanhgl")
                IosSeparator()
                IosChevronRow(
                    label = stringResource(R.string.check_for_updates),
                    value = if (updateChecking) stringResource(R.string.update_checking) else null,
                ) {
                    if (!updateChecking) checkForUpdates()
                }
                IosSeparator()
                IosChevronRow(stringResource(R.string.open_source_licenses), value = null) { showLicenses = !showLicenses }
                if (showLicenses) {
                    Text(
                        stringResource(R.string.licenses_text),
                        color = Color.White.copy(alpha = 0.72f),
                        style = FilmTokens.CaptionStyle.copy(lineHeight = 20.sp),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }

            Box(modifier = Modifier.padding(bottom = bottomSystemInset()))
        }
    }

    androidx.activity.compose.BackHandler(enabled = updateInfo != null) { updateInfo = null }
    androidx.activity.compose.BackHandler(enabled = showGridPicker) { showGridPicker = false }

    updateInfo?.let { info ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable { updateInfo = null },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 40.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFF1C1C1E))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {}
                    .padding(20.dp),
            ) {
                Text(
                    stringResource(R.string.update_available_title),
                    color = Color.White,
                    style = FilmTokens.BodyStyle,
                    maxLines = 1,
                )
                Text(
                    stringResource(R.string.update_available_message, info.tagName.removePrefix("v")),
                    color = Muted55,
                    style = FilmTokens.CaptionStyle,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.later),
                        color = accent,
                        modifier = Modifier.clickable { updateInfo = null }.padding(12.dp),
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        stringResource(R.string.view_release),
                        color = accent,
                        modifier = Modifier
                            .clickable {
                                updateInfo = null
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.htmlUrl)))
                                }.onFailure {
                                    Toast.makeText(
                                        context,
                                        R.string.update_open_failed,
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                            .padding(start = 8.dp, top = 12.dp, bottom = 12.dp, end = 12.dp),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    if (showGridPicker) {
        Box(
            modifier = Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable { showGridPicker = false },
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .background(Color(0xFF1C1C1E))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {}
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).padding(bottom = 10.dp)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.3f)),
                )
                val entries = listOf(
                    GridType.OFF to "Off", GridType.THIRDS to "Thirds", GridType.GOLDEN to "Golden",
                    GridType.GRID_4X4 to "4×4", GridType.CROSSHAIR to "Cross",
                )
                entries.forEach { (type, label) ->
                    val selected = grid == type.name
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .clickable {
                                grid = type.name; Prefs.grid = type.name
                                runCatching { onGridChanged(type) }
                                tick()
                                showGridPicker = false
                            }
                            .semantics { contentDescription = label },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, color = Color.White, style = FilmTokens.BodyStyle, modifier = Modifier.weight(1f),
                            maxLines = 1, softWrap = false)
                        if (selected) CheckGlyph(accent)
                    }
                }
                Box(modifier = Modifier.padding(bottom = bottomSystemInset()))
            }
        }
    }
}

@Composable
private fun CheckGlyph(accent: Color) {
    com.filmcamera.ui.AppIcon(com.filmcamera.ui.AppIcons.Check, accent, Modifier.size(20.dp))
}

@Composable
private fun IosGroup(title: String, font: androidx.compose.ui.text.font.FontFamily, content: @Composable () -> Unit) {
    Column {
        Text(
            title.uppercase(),
            fontFamily = font,
            color = Muted55,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            maxLines = 1, softWrap = false,
        )
        Column(
            modifier = Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp)),
        ) { content() }
    }
}

@Composable
private fun IosSeparator() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp)
            .height(0.5.dp)
            .background(Color.White.copy(alpha = 0.08f)),
    )
}

@Composable
private fun IosFooter(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.55f),
        style = FilmTokens.DataTextStyle,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
        maxLines = 2,
    )
}

@Composable
private fun IosRow(label: String, last: Boolean, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(label, color = Color.White, style = FilmTokens.BodyStyle, maxLines = 1, softWrap = false)
        Box(modifier = Modifier.padding(top = 8.dp)) { content() }
    }
}

@Composable
private fun IosToggleRow(
    label: String,
    checked: Boolean,
    accent: Color,
    reduceMotion: Boolean,
    hapticsOn: Boolean,
    onTick: () -> Unit,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White, style = FilmTokens.BodyStyle, modifier = Modifier.weight(1f),
            maxLines = 1, softWrap = false)
        IosToggle(
            checked = checked, accent = accent, reduceMotion = reduceMotion, description = label,
        ) { v -> onChange(v); onTick() }
    }
}

@Composable
private fun IosValueRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White, style = FilmTokens.BodyStyle, modifier = Modifier.weight(1f),
            maxLines = 1, softWrap = false)
        Text(value, color = Muted55, style = FilmTokens.DataTextStyle, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun IosChevronRow(label: String, value: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp)
            .clickable(onClick = onClick)
            .semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White, style = FilmTokens.BodyStyle, modifier = Modifier.weight(1f),
            maxLines = 1, softWrap = false)
        if (value != null) {
            Text(value, color = Muted55, style = FilmTokens.DataTextStyle, maxLines = 1, softWrap = false,
                modifier = Modifier.padding(end = 4.dp))
        }
        com.filmcamera.ui.AppIcon(com.filmcamera.ui.AppIcons.ChevronRight, Muted55, Modifier.size(14.dp))
    }
}
