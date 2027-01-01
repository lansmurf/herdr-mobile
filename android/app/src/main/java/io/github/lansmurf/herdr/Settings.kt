package io.github.lansmurf.herdr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class SpaceLayout(val label: String, val hint: String) {
    Bottom("Bottom", "Full-width peer list with thumb-zone space grid at bottom"),
    Left("Left", "2-column split with space rail on the left"),
    Drill("Progressive", "Full-width spaces overview that drills into peers"),
}

enum class PeerDensity(val label: String, val hint: String) {
    Compact("Compact", "Names and status only, maximum tabs on screen"),
    Standard("Standard", "Names, status, and 1-sentence peer focus"),
    Detailed("Detailed", "Focus, last prompt, 4-line excerpt, helpers, and questions"),
}

enum class TextScale(val label: String, val bodySp: Float, val lineSp: Float) {
    Small("Small", 14.5f, 21f),
    Normal("Normal", 15.5f, 23f),
    Large("Large", 17f, 25f),
}

@Composable
fun SettingsSheet(nav: Navigator, updater: Updater, onManageSpaces: () -> Unit = {}, dismiss: () -> Unit) {
    Sheet(dismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Heading("Display")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Spaces layout")
                SegmentedRow(SpaceLayout.entries, nav.spaceLayout, { it.label }) { nav.updateSpaceLayout(it) }
                Text(nav.spaceLayout.hint, color = Dim, fontSize = 12.5.sp, lineHeight = 17.sp)
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).clip(RoundedCornerShape(10.dp))
                .background(Ink).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                .clickable { dismiss(); onManageSpaces() }
                .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.ViewAgenda, null, Modifier.size(18.dp), tint = Muted)
                Text("Manage spaces", Modifier.weight(1f), color = Paper, fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
                Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = Dim)
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Peer list")
                SegmentedRow(PeerDensity.entries, nav.density, { it.label }) { nav.updateDensity(it) }
                Text(nav.density.hint, color = Dim, fontSize = 12.5.sp, lineHeight = 17.sp)
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Reading size")
                SegmentedRow(TextScale.entries, nav.textScale, { it.label }) { nav.updateTextScale(it) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ToggleRow("Timestamps in peer list", nav.showTimestamps) { nav.updateTimestamps(it) }
                ToggleRow("Sticky prompt bar in chat", nav.showPromptAnchor) { nav.updatePromptAnchor(it) }
                ToggleRow("Quick return button", nav.showQuickReturn) { nav.updateQuickReturn(it) }
            }
            val detectedExtensions = nav.tree.value?.extensions.orEmpty()
            if (detectedExtensions.isNotEmpty()) {
                Rule()
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Caption("Extensions (auto-detected)")
                    if ("tasks" in detectedExtensions) {
                        ToggleRow("Tasks shelf", nav.showTasksExtension) { nav.updateTasksExtension(it) }
                    }
                    if ("captures" in detectedExtensions) {
                        ToggleRow("Cold captures", nav.showCapturesExtension) { nav.updateCapturesExtension(it) }
                    }
                }
            }
            Rule()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Caption("Herdr ${BuildConfig.VERSION_NAME}", Dim, Modifier.weight(1f))
                TextButton(onClick = { updater.checkBuild(); nav.refresh++ }) {
                    Text("Check updates")
                }
            }
        }
    }
}

@Composable
internal fun <T> SegmentedRow(options: List<T>, selected: T, label: (T) -> String, select: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Ink).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        options.forEach { option ->
            val active = option == selected
            Box(Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(8.dp))
                .background(if (active) Color(0xFF1E212B) else Color.Transparent)
                .clickable { select(option) }, contentAlignment = Alignment.Center) {
                Text(label(option), color = if (active) Paper else Muted, fontSize = 13.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).clickable { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Body, fontSize = 14.5.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
