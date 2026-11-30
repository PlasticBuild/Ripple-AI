package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.DialogBackdropBlur

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.interfaceShape
import com.plasticbuild.ripple.ui.theme.interfaceSurface

/** Shows the actual pending image; inspecting it never moves it into sent history. */
@Composable
internal fun PendingChatAttachments(attachments: List<LumoAttachment>, enabled: Boolean,
    text: Color, gradient: Brush, outline: Color, remove: (LumoAttachment) -> Unit) =
    PendingChatAttachments(attachments, enabled, text, gradient, outline, remove, modify = null)

@Composable
internal fun PendingChatAttachments(attachments: List<LumoAttachment>, enabled: Boolean,
    text: Color, gradient: Brush, outline: Color, remove: (LumoAttachment) -> Unit,
    modify: ((LumoAttachment, Int) -> Unit)?) {
    var inspecting by remember { mutableStateOf<LumoAttachment?>(null) }
    val classic = LocalInterfaceTheme.current == ThemeStyle.CLASSIC
    val cardShape = interfaceShape(14.dp)
    val material = if (classic) Modifier.clip(RoundedCornerShape(14.dp)).background(gradient)
        .border(1.dp, outline, RoundedCornerShape(14.dp))
    else Modifier.interfaceSurface(cardShape, InterfaceProminence.CONTENT)
    val preview = inspecting?.takeIf { candidate -> attachments.any { it === candidate } }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        attachments.forEach { attachment -> key(attachment) {
            val image = attachment.images.firstOrNull()?.preview?.takeUnless { it.isRecycled }
            Row(Modifier.widthIn(max = 280.dp).heightIn(min = 64.dp).then(material),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(64.dp).clickable(role = Role.Button, onClickLabel = "Preview unsent ${attachment.name}") {
                    inspecting = attachment
                }.padding(4.dp), contentAlignment = Alignment.Center) {
                    if (image != null) Image(image.asImageBitmap(), "Preview unsent ${attachment.name}",
                        Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.Fit)
                    else Icon(Icons.Default.InsertDriveFile, "Preview unsent ${attachment.name}", Modifier.size(28.dp), tint = text)
                }
                Column(Modifier.weight(1f,fill=false).padding(vertical=6.dp)) {
                    Text(attachment.name, color=text,maxLines=2,overflow=TextOverflow.Ellipsis)
                    Text("Unsent · tap to preview",color=text.copy(alpha=.7f),style=MaterialTheme.typography.labelSmall)
                    if (modify != null && attachment.pdf == null && attachment.images.size == 1)
                        TextButton(onClick = { modify(attachment, 0) }, enabled = enabled) { Text("Modify with Lumo", color = text) }
                }
                IconButton(onClick = { if (inspecting === attachment) inspecting = null; remove(attachment) },
                    enabled = enabled, modifier=Modifier.size(48.dp)) {
                    Icon(Icons.Default.Close,"Remove unsent ${attachment.name}",Modifier.size(20.dp),tint=text)
                }
            }
        } }
    }
    if (preview != null) Dialog(onDismissRequest = { inspecting=null }, properties=DialogProperties(usePlatformDefaultWidth=false)) {
        DialogBackdropBlur()
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),contentAlignment=Alignment.Center) {
            Surface(Modifier.widthIn(max=640.dp).fillMaxWidth().heightIn(max=maxHeight)
                .then(if(classic)Modifier else Modifier.interfaceSurface(24.dp,InterfaceProminence.PANEL)),shape=interfaceShape(24.dp),
                color=if(classic)MaterialTheme.colorScheme.surface.copy(alpha=.96f) else Color.Transparent) {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("Unsent · ${preview.name}",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium,
                            maxLines=2,overflow=TextOverflow.Ellipsis)
                        IconButton(onClick={inspecting=null}) { Icon(Icons.Default.Close,"Close attachment preview") }
                    }
                    Column(Modifier.weight(1f,fill=false).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        preview.images.forEachIndexed { index, item ->
                            item.preview?.takeUnless { it.isRecycled }?.let { bitmap ->
                                Image(bitmap.asImageBitmap(),"Unsent image ${index+1}",Modifier.fillMaxWidth()
                                    .heightIn(max=480.dp).aspectRatio(bitmap.width.toFloat()/bitmap.height.coerceAtLeast(1)),contentScale=ContentScale.Fit)
                            }
                            if (modify != null && preview.pdf == null) TextButton(onClick = { inspecting = null; modify(preview, index) }, enabled = enabled) {
                                Text("Modify with Lumo")
                            }
                        }
                        preview.text?.let { Text(it.take(4000)) }
                    }
                    TextButton(onClick={inspecting=null;remove(preview)},enabled=enabled,modifier=Modifier.align(Alignment.End)) {
                        Text("Remove unsent attachment")
                    }
                }
            }
        }
    }
}
