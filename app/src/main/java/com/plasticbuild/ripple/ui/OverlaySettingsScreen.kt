/*
 * Copyright (C) 2025 AKS-Labs
 */

package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.ContextCompat
import android.os.Build
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.res.stringResource
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.data.*

@Composable
fun OverlayEditor(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val manager = remember(context) { OverlayConfigurationManager(context) }
    var config by remember { mutableStateOf(manager.getConfig()) }
    val palette = rememberOverlayPalette(context)
    var launchDelayText by remember(context) { mutableStateOf(com.plasticbuild.ripple.OverlayLaunchDelay.read(context).toString()) }
    val enteredDelay = launchDelayText.toIntOrNull()
    val delayValid = enteredDelay != null && enteredDelay in com.plasticbuild.ripple.OverlayLaunchDelay.MIN_MS..com.plasticbuild.ripple.OverlayLaunchDelay.MAX_MS
    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "overlay_config") config = manager.getConfig()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun update(next: OverlayConfig) { config = next; manager.saveConfig(next) }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = launchDelayText,
                onValueChange = { if (it.length <= 4 && it.all { char -> char in '0'..'9' }) launchDelayText = it },
                label = { Text("Long-press launch delay (ms)") },
                supportingText = { Text("200–2000 ms · Applies to all overlays") },
                isError = launchDelayText.isNotEmpty() && !delayValid,
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
            TextButton(enabled = delayValid, onClick = {
                enteredDelay?.let { com.plasticbuild.ripple.OverlayLaunchDelay.save(context, it) }
            }) { Text("Apply") }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Overlays", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { update(config.copy(segments = config.segments + manager.newSegment(), activeSegmentIndex = config.segments.size)) }) {
                Icon(Icons.Default.Add, contentDescription = null)
                Text("Add overlay")
            }
        }
        if (config.segments.isEmpty()) Text("Add an overlay to choose an activation area.")
        config.segments.forEachIndexed { index, segment ->
            SegmentEditorItem(index, segment, palette, config.activeSegmentIndex == index,
                onExpandToggle = { update(config.copy(activeSegmentIndex = if(config.activeSegmentIndex == index) -1 else index)) },
                onUpdate = { next -> update(config.copy(segments = config.segments.toMutableList().apply { set(index, next) })) },
                onDelete = { update(config.copy(segments = config.segments.toMutableList().apply { removeAt(index) }, activeSegmentIndex = -1)) })
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
fun OverlaySettingsScreen(onBack: () -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        TextButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null); Text("Back") }
        OverlayEditor()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SegmentEditorItem(
    index: Int,
    segment: OverlaySegment,
    overlayPalette: List<Color>,
    isExpanded: Boolean,
    onExpandToggle: () -> Unit,
    onUpdate: (OverlaySegment) -> Unit,
    onDelete: () -> Unit
) {
    var showGestureDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val targetSize = remember(configuration, segment.targetScreen, segment.targetOrientation) { com.plasticbuild.ripple.OverlayRules.targetSize(context, segment.targetScreen, segment.targetOrientation) }
    val maxWidth = targetSize[0].coerceAtLeast(10).toFloat()
    val maxHeight = targetSize[1].coerceAtLeast(10).toFloat()
    val density = com.plasticbuild.ripple.OverlayRules.targetDensity(context, segment.targetScreen, segment.targetOrientation)
        .takeIf { it.isFinite() && it > 0f } ?: 1f
    // Show the same projected geometry as the live window. Editing any dimension
    // rebases all four values together, rather than relabelling old-screen pixels.
    val editSegment = com.plasticbuild.ripple.ActivationGeometry.rebase(segment, maxWidth.toInt(), maxHeight.toInt(), density)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha=0.3f)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable { onExpandToggle() }
            ) {
                Icon(
                    imageVector = Icons.Default.Layers,
                    contentDescription = null,
                    tint = overlayPalette[index % overlayPalette.size],
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { com.plasticbuild.ripple.OverlayNameView(it, false) },
                    update = { it.bind(segment.customName, segment.targetScreen, segment.targetOrientation, { name -> onUpdate(segment.copy(customName = name)) }, onExpandToggle) },
                    modifier = Modifier.weight(1f)
                )
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { com.plasticbuild.ripple.OverlayNameView(it, true) },
                    update = { it.bind(segment.customName, segment.targetScreen, segment.targetOrientation, { name -> onUpdate(segment.copy(customName = name)) }, onExpandToggle) },
                    modifier = Modifier.size(48.dp)
                )
                
                IconButton(onClick = onDelete) {
                     Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.cd_delete), tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                }
                Icon(
                    if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null
                )
            }
            
            if (isExpanded) {
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { com.plasticbuild.ripple.TargetSettings(it) },
                    update = { view -> view.bind(segment.targetScreen, segment.targetOrientation, segment.ruleReferenceWidth, segment.ruleReferenceHeight, segment.toolbarWidthDp, segment.toolbarPortraitWidthDp) { values ->
                        val next = if (values[0] != segment.targetScreen || values[1] != segment.targetOrientation)
                            com.plasticbuild.ripple.ActivationGeometry.rebase(segment, values[2], values[3],
                                com.plasticbuild.ripple.OverlayRules.targetDensity(context, values[0], values[1])) else segment
                        onUpdate(next.copy(targetScreen = values[0], targetOrientation = values[1], toolbarWidthDp = values[4], toolbarPortraitWidthDp = values[5]))
                    } }, modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(16.dp))

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Allow over navigation area", style = MaterialTheme.typography.labelLarge)
                        Text("Off keeps the full activation area above navigation buttons and the bottom system-gesture area. On uses your saved position, including navigation overlap; Android may intercept gestures there. On navigation buttons, quick taps perform Home, Back or Recents and holding runs this overlay’s action. Double/triple-tap actions do not apply on navigation buttons.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = segment.coverNavigationButtons,
                        onCheckedChange = { onUpdate(segment.copy(coverNavigationButtons = it)) })
                }
                Text("The colored preview shows the effective touch area. With this option off, it moves above navigation when needed; your saved dimensions and position stay unchanged.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.height(16.dp))
                
                Text(stringResource(R.string.label_x_position, editSegment.xOffset), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = editSegment.xOffset.toFloat().coerceIn(0f, maxWidth),
                    onValueChange = { onUpdate(editSegment.copy(xOffset = it.toInt())) },
                    valueRange = 0f..maxWidth
                )
                
                Text(stringResource(R.string.label_y_position, editSegment.yOffset), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = editSegment.yOffset.toFloat().coerceIn(0f, maxHeight),
                    onValueChange = { onUpdate(editSegment.copy(yOffset = it.toInt())) },
                    valueRange = 0f..maxHeight
                )
                
                Text(stringResource(R.string.label_width, editSegment.width), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = editSegment.width.toFloat().coerceIn(10f, maxWidth),
                    onValueChange = { onUpdate(editSegment.copy(width = it.toInt())) },
                    valueRange = 10f..maxWidth
                )
                
                Text(stringResource(R.string.label_height, kotlin.math.round(editSegment.height / density).toInt()), style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = (editSegment.height / density).coerceIn(10f, 100f),
                    onValueChange = { onUpdate(com.plasticbuild.ripple.ActivationGeometry.withHeight(editSegment,
                        kotlin.math.round(it), maxWidth.toInt(), maxHeight.toInt(), density)) },
                    valueRange = 10f..100f,
                    modifier = Modifier.testTag("activation-height-dp")
                )

                
                Spacer(modifier = Modifier.height(16.dp))
                Divider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=0.1f))
                Spacer(modifier = Modifier.height(12.dp))
                
                // Gestures
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { showGestureDialog = true },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.TouchApp, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                         Text(stringResource(R.string.section_gestures), fontWeight = FontWeight.Bold)
                         Text(stringResource(R.string.gestures_subtitle), style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    Icon(Icons.Default.ArrowForwardIos, contentDescription = null, modifier = Modifier.size(16.dp))
                }
                
                Spacer(modifier = Modifier.height(8.dp))
                
                // Gesture Summary (first 2 non-none)
                Column {
                    segment.gestures.entries.filter { it.value != ActionType.NONE }.take(3).forEach {
                        Text(
                            "${it.key.getFriendlyName(context)}: ${it.value.getFriendlyName(context)}", 
                            style = MaterialTheme.typography.bodySmall, 
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
    
    if (showGestureDialog) {
        GestureConfigDialog(
            segment = segment,
            onDismiss = { showGestureDialog = false },
            onUpdate = onUpdate
        )
    }
}

@Composable
fun GestureConfigDialog(
    segment: OverlaySegment,
    onDismiss: () -> Unit,
    onUpdate: (OverlaySegment) -> Unit
) {
    var showAppPicker by remember { mutableStateOf<GestureType?>(null) }
    val context = LocalContext.current
    
    if (showAppPicker != null) {
        AppPickerDialog(
            onDismiss = { showAppPicker = null },
            onAppSelected = { pkg -> 
                 val gesture = showAppPicker!!
                 val newGestures = segment.gestures.toMutableMap()
                 newGestures[gesture] = ActionType.OPEN_APP
                 
                 val newData = segment.gestureData.toMutableMap()
                 newData[gesture] = pkg
                 
                 onUpdate(segment.copy(gestures = newGestures, gestureData = newData))
                 showAppPicker = null
            }
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false) // Allow full width control
    ) {
        DialogBackdropBlur()
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp) // Screen padding
                .fillMaxHeight(0.85f)
        ) {
            Column(
                modifier = Modifier.padding(24.dp).verticalScroll(rememberScrollState())
            ) {
                Text(stringResource(R.string.title_configure_gestures), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(16.dp))
                
                (listOf(GestureType.LONG_PRESS) + GestureType.entries.filter { it != GestureType.LONG_PRESS }).forEach { gesture ->
                    val currentAction = segment.gestures[gesture] ?: ActionType.NONE
                    var showPicker by remember { mutableStateOf(false) }
                    
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Text(
                            gesture.getFriendlyName(context),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp)
                        )
                        
                        Surface(
                            onClick = { showPicker = true },
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val actionIcon = getActionIcon(currentAction)
                                Icon(actionIcon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(modifier = Modifier.width(12.dp))
                                
                                var label = currentAction.getFriendlyName(context)
                                if (currentAction == ActionType.OPEN_APP) {
                                    val pkg = segment.gestureData[gesture]
                                    val unknownApp = stringResource(R.string.unknown_app)
                                    val appName = runCatching {
                                        val info = context.packageManager.getApplicationInfo(pkg ?: "", 0)
                                        context.packageManager.getApplicationLabel(info).toString()
                                    }.getOrDefault(pkg ?: unknownApp)
                                    label = stringResource(R.string.label_open_app, appName)
                                }
                                
                                Text(
                                    label, 
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1, 
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                
                                Icon(Icons.AutoMirrored.Filled.ArrowForwardIos, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
                            }
                        }
                    }

                    if (showPicker) {
                        ActionPickerDialog(
                            currentAction = currentAction,
                            onDismiss = { showPicker = false },
                            onActionSelected = { action ->
                                if (action == ActionType.OPEN_APP) {
                                    showAppPicker = gesture
                                } else {
                                    val newGestures = segment.gestures.toMutableMap()
                                    newGestures[gesture] = action
                                    onUpdate(segment.copy(gestures = newGestures))
                                }
                                showPicker = false
                            }
                        )
                    }
                }
                
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(stringResource(R.string.btn_close))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionPickerDialog(
    currentAction: ActionType,
    onDismiss: () -> Unit,
    onActionSelected: (ActionType) -> Unit
) {
    val context = LocalContext.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        DialogBackdropBlur()
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp)
                .fillMaxHeight(0.8f)
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text(stringResource(R.string.title_select_action), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(16.dp))
                
                androidx.compose.foundation.lazy.LazyColumn(modifier = Modifier.weight(1f)) {
                    items(ActionType.values().size) { index ->
                        val action = ActionType.values()[index]
                        val isSelected = action == currentAction
                        
                        Surface(
                            onClick = { onActionSelected(action) },
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    getActionIcon(action), 
                                    contentDescription = null, 
                                    modifier = Modifier.size(24.dp),
                                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.width(16.dp))
                                Text(
                                    action.getFriendlyName(context),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                )
                                if (isSelected) {
                                    Spacer(modifier = Modifier.weight(1f))
                                    Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
                
                Spacer(modifier = Modifier.height(16.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.btn_cancel))
                }
            }
        }
    }
}

fun getActionIcon(action: ActionType): ImageVector = when (action) {
    ActionType.NONE -> Icons.Default.Block
    ActionType.SCREENSHOT -> Icons.Default.Screenshot
    ActionType.FLASHLIGHT -> Icons.Default.FlashlightOn
    ActionType.HOME -> Icons.Default.Home
    ActionType.BACK -> Icons.Default.ArrowBack
    ActionType.RECENTS -> Icons.Default.History
    ActionType.LOCK_SCREEN -> Icons.Default.Lock
    ActionType.OPEN_NOTIFICATIONS -> Icons.Default.Notifications
    ActionType.OPEN_QUICK_SETTINGS -> Icons.Default.Settings
    ActionType.CTS_LENS -> Icons.Default.Search
    ActionType.CTS_MULTI -> Icons.Default.TravelExplore
    ActionType.SPLIT_SCREEN -> Icons.Default.VerticalSplit
    ActionType.OPEN_APP -> Icons.Default.Apps
    ActionType.SCROLL_TOP -> Icons.Default.VerticalAlignTop
    ActionType.SCROLL_BOTTOM -> Icons.Default.VerticalAlignBottom
    ActionType.SCREEN_OFF -> Icons.Default.PowerSettingsNew
    ActionType.CTS_AUTO -> Icons.Default.SettingsSuggest
    ActionType.TOGGLE_AUTO_ROTATE -> Icons.Default.ScreenRotation
    ActionType.MEDIA_PLAY_PAUSE -> Icons.Default.PlayArrow
    ActionType.MEDIA_NEXT -> Icons.Default.SkipNext
    ActionType.MEDIA_PREVIOUS -> Icons.Default.SkipPrevious
}

@Composable
fun AppPickerDialog(onDismiss: () -> Unit, onAppSelected: (String) -> Unit) {
    val context = LocalContext.current
    data class AppItem(val label: String, val packageName: String)
    
    // Full list
    var allApps by remember { mutableStateOf<List<AppItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    
    // Search
    var searchQuery by remember { mutableStateOf("") }
    
    // Filtered list
    val filteredApps = remember(allApps, searchQuery) {
        if (searchQuery.isEmpty()) allApps
        else allApps.filter { 
            it.label.contains(searchQuery, ignoreCase = true) || 
            it.packageName.contains(searchQuery, ignoreCase = true) 
        }
    }
    
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val pm = context.packageManager
            val allPackages = pm.getInstalledPackages(0)
            val list = allPackages.mapNotNull { pkg ->
                val intent = pm.getLaunchIntentForPackage(pkg.packageName)
                if (intent != null) {
                    val label = pkg.applicationInfo?.loadLabel(pm).toString()
                    AppItem(label, pkg.packageName)
                } else null
            }.sortedBy { it.label.lowercase() }
            
            allApps = list
            isLoading = false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        DialogBackdropBlur()
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp)
                .fillMaxHeight(0.85f)
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text(stringResource(R.string.title_select_app), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(16.dp))
                
                // Search Bar
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.hint_search_apps)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp)
                )
                
                Spacer(modifier = Modifier.height(12.dp))
                
                if (isLoading) {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                         CircularProgressIndicator()
                    }
                } else {
                    androidx.compose.foundation.lazy.LazyColumn(modifier = Modifier.weight(1f)) {
                        items(filteredApps.size) { index ->
                            val app = filteredApps[index]
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onAppSelected(app.packageName) }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // App Icon using AndroidView for performance (avoids Bitmap conversion lag in Compose)
                                androidx.compose.ui.viewinterop.AndroidView(
                                    factory = { ctx ->
                                        android.widget.ImageView(ctx).apply {
                                            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                                        }
                                    },
                                    update = { imageView ->
                                        // Load icon
                                        try {
                                            val icon = context.packageManager.getApplicationIcon(app.packageName)
                                            imageView.setImageDrawable(icon)
                                        } catch (e: Exception) {
                                            imageView.setImageResource(android.R.drawable.sym_def_app_icon)
                                        }
                                    },
                                    modifier = Modifier.size(40.dp)
                                )
                                
                                Spacer(modifier = Modifier.width(16.dp))
                                
                                Column {
                                    Text(app.label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                    Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Divider(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha=0.5f))
                        }
                    }
                }
            }
        }
    }
}
@Composable
fun rememberOverlayPalette(context: Context): List<Color> {
    val colors = MaterialTheme.colorScheme
    return remember(colors.primary, colors.secondary, colors.tertiary) {
        listOf(colors.primary, colors.secondary, colors.tertiary)
    }
}
