package com.cordiact.app.experience.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.cordiact.app.experience.GlyphName
import com.cordiact.app.experience.settings.components.SettingsCard
import com.cordiact.app.experience.settings.components.SettingsGroup
import com.cordiact.app.experience.settings.components.SettingsRow
import com.cordiact.app.experience.settings.components.SettingsSectionLabel
import com.cordiact.core.plugin.ExtensionPackageSettingsPage
import com.cordiact.interaction.WorkspaceClientContributions
import com.cordiact.app.plugin.AndroidPackageSettings
import com.cordiact.core.plugin.ExtensionPackageRecord
import com.cordiact.core.plugin.ExtensionPackageSetting
import com.cordiact.core.plugin.WorkspaceExtensionPackages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

@Composable
internal fun WorkspacePackageSettingsEntries(
    pages: List<WorkspaceClientContributions.SettingsPage>,
    enabled: Boolean,
    managePackages: () -> Unit,
    openDescription: (WorkspaceClientContributions.SettingsPage) -> Unit,
) {
    // The protected built-in row is never constructed by a package or replaced by its title.
    SettingsSectionLabel("内置管理")
    SettingsGroup {
        SettingsRow(SettingsRoute.WORKSPACE_PACKAGES.title, "导入、启停和管理已安装的声明包", GlyphName.Folder, enabled, managePackages)
    }
    if (pages.isNotEmpty()) {
        SettingsSectionLabel("第三方插件说明")
        SettingsGroup {
            pages.forEach { page -> key(page.ownerPluginId) {
                SettingsRow(page.description.title, page.ownerPluginId, GlyphName.Info, enabled) {
                    openDescription(page)
                }
            } }
        }
    }
}

/** Only literal text goes into this renderer. There are no routes, runtime calls or actions. */
@Composable
internal fun WorkspacePackageDescription(ownerPluginId: String, description: ExtensionPackageSettingsPage) {
    SettingsCard {
        SelectionContainer {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("第三方插件 · $ownerPluginId", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium)
                Text(description.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                Text(description.description)
                description.rows.forEach { row ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(row.label, style = MaterialTheme.typography.labelLarge)
                        Text(row.value)
                    }
                }
            }
        }
    }
}

@Composable
internal fun WorkspacePackageFields(
    page: WorkspaceExtensionPackages.Page,
    publication: WorkspaceClientContributions.SettingsPage,
    settings: AndroidPackageSettings,
) {
    var record by remember(page, publication) { mutableStateOf<ExtensionPackageRecord?>(null) }
    var values by remember(page, publication) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var saving by remember(page, publication) { mutableStateOf(false) }
    var error by remember(page, publication) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(page, publication) {
        try {
            val loaded = runInterruptible(Dispatchers.IO) {
                val current = page.settingsRecord(publication.ownerPluginId.removePrefix("pkg."), publication.sha256, publication.isCurrent)
                current to settings.read(current)
            }
            record = loaded.first
            values = loaded.second
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "无法读取插件设置"
        }
    }
    fun save(field: ExtensionPackageSetting, value: String) {
        val current = record ?: return
        if (saving || value == values[field.id]) return
        val change = try {
            page.approveSetting(current, field.id, value, publication.isCurrent, settings::write)
        } catch (_: Exception) {
            error = "插件已变更或当前工作区不可写"
            return
        }
        saving = true
        error = null
        scope.launch {
            try {
                values = runInterruptible(Dispatchers.IO) { change.commit(); settings.read(current) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法确认设置已保存，请重新打开插件设置"
                record = null
            } finally {
                saving = false
            }
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    SettingsCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            publication.description.fields.forEach { field ->
                key(field.id) {
                    val value = values[field.id] ?: field.default
                    when (field) {
                        is ExtensionPackageSetting.Toggle -> Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(field.label, Modifier.weight(1f))
                            Switch(checked = value == "true", onCheckedChange = { save(field, it.toString()) },
                                enabled = record != null && !saving)
                        }
                        is ExtensionPackageSetting.Choice -> Column {
                            Text(field.label)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                field.options.forEach { option ->
                                    FilterChip(selected = option == value, onClick = { save(field, option) },
                                        label = { Text(option) }, enabled = record != null && !saving)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
