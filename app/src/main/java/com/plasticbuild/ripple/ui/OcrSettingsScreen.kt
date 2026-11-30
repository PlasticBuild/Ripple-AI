package com.plasticbuild.ripple.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.*
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.ocr.TesseractEngine
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OcrSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("OcrSettings", Context.MODE_PRIVATE)

    var currentLang by remember { mutableStateOf(prefs.getString("selected_lang", "eng") ?: "eng") }
    var availableModels by remember { mutableStateOf(TesseractEngine.getAvailableModels(context)) }
    var isNoteVisible by remember { mutableStateOf(prefs.getBoolean("ocr_note_dismissed", false).not()) }
    val uriHandler = LocalUriHandler.current

    androidx.activity.compose.BackHandler(onBack = onBack)

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            TesseractEngine.importModel(context, uri) { success, msg ->
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                if (success) {
                    availableModels = TesseractEngine.getAvailableModels(context)
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_ocr_settings), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                )
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { filePickerLauncher.launch("*/*") },
                icon = { Icon(Icons.Default.Add, contentDescription = stringResource(R.string.cd_import_model)) },
                text = { Text(stringResource(R.string.btn_import_model)) }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(bottom = 80.dp)
        ) {
            item { OcrProfileChoices() }
            item {
                if (isNoteVisible) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        ),
                        shape = RoundedCornerShape(24.dp)
                    ) {
                        Box(modifier = Modifier.padding(16.dp)) {
                            Column(modifier = Modifier.fillMaxWidth().padding(end = 32.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.title_language_models_guide),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                                
                                Spacer(modifier = Modifier.height(8.dp))
                                
                                Text(
                                    text = "Choose a bundled OCR profile above, or import a local .traineddata language file below. Imported files stay on this device.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            
                            IconButton(
                                onClick = {
                                    isNoteVisible = false
                                    prefs.edit().putBoolean("ocr_note_dismissed", true).apply()
                                },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(24.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.cd_dismiss),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            item {
                Text(
                    text = stringResource(R.string.title_installed_models),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }

            items(availableModels) { lang ->
                val isSelected = lang == currentLang || lang == "eng" && currentLang == "auto"
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isSelected) 
                            MaterialTheme.colorScheme.primaryContainer 
                        else 
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                    )
                ) {
                    ListItem(
                        headlineContent = { Text(if(lang == "eng" || lang == "auto") "Automatic" else lang.uppercase(), fontWeight = FontWeight.Bold) },
                        supportingContent = { Text(if(lang == "eng" || lang == "auto") "Recognize bundled languages automatically" else "$lang.traineddata", style = MaterialTheme.typography.labelSmall) },
                        leadingContent = {
                            Icon(
                                Icons.Default.Translate, 
                                contentDescription = null,
                                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        trailingContent = {
                            if (isSelected) {
                                Icon(
                                    Icons.Default.CheckCircle, 
                                    contentDescription = stringResource(R.string.cd_selected), 
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        },
                        modifier = Modifier.clickable {
                            currentLang = lang
                            prefs.edit().putString("selected_lang", lang).apply()
                        },
                        colors = ListItemDefaults.colors(
                            containerColor = Color.Transparent,
                            headlineColor = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            supportingColor = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                }
            }
        }
    }
}

@Composable
internal fun OcrProfileChoices() {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(com.plasticbuild.ripple.OcrProfiles.selected(context)) }
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("OCR performance", style = MaterialTheme.typography.titleMedium)
        listOf(
            Triple("auto", "Auto · recommended", "Starts with Balanced; may add Quality when the available local readers and scan evidence support it."),
            Triple("balanced", "Balanced", "Multilingual hybrid recognition and word highlights, including additional bundled script readers."),
            Triple("quality", "Quality", "Balanced plus additional bundled Tesseract readers. Language support depends on the available recognition data; slower and uses more memory.")
        ).forEach { (id, title, description) ->
            Row(Modifier.fillMaxWidth().clickable {
                com.plasticbuild.ripple.OcrProfiles.select(context, id); selected = id
            }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected == id, onClick = null)
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text(title)
                    Text(description, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Text("Runs on the next scan, entirely offline. Auto keeps Balanced when evidence is uncertain or an additional reader is unavailable. Quality is slower and is not an accuracy guarantee. Imported custom readers below are separate.", style = MaterialTheme.typography.bodySmall)
    }
}
