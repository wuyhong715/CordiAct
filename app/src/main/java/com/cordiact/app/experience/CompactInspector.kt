package com.cordiact.app.experience

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cordiact.app.experience.model.ToolActivity
import com.cordiact.app.experience.model.ToolPhase
import com.cordiact.app.remote.*

@Composable
internal fun CompactInspector(
    step: ToolActivity, onClose: () -> Unit, modifier: Modifier = Modifier,
    onSettings: ((String?) -> Unit)? = null, card: com.cordiact.interaction.ToolResultCard? = null,
    components: @Composable () -> Unit = {},
) {
    val preview = step.forToolInspector()
    val clipboard = LocalClipboardManager.current
    val colors = MaterialTheme.colorScheme
    var tab by remember(step.id) { mutableIntStateOf(0) } // 0: 概览, 1: 输入参数, 2: 返回内容
    val statusText = when (step.phase) {
        ToolPhase.SUCCEEDED -> "完成"
        ToolPhase.FAILED -> "失败"
        ToolPhase.RUNNING -> "执行中"
        ToolPhase.INTERRUPTED -> "中断"
    }
    val statusColor = when (step.phase) {
        ToolPhase.FAILED -> colors.error
        ToolPhase.RUNNING -> colors.primary
        else -> colors.onSurfaceVariant
    }
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        // Landscape: a side panel beside the transcript instead of a sheet squeezed into 360dp of height.
        val side = maxWidth > maxHeight && maxWidth >= 600.dp
        val maxSheet = if (side) maxHeight else maxHeight * .46f
        Surface(
            (if (side) Modifier.align(Alignment.CenterEnd).width(minOf(420.dp, maxWidth * .45f)).fillMaxHeight()
            else Modifier.fillMaxWidth()).heightIn(max = maxSheet).padding(horizontal = 8.dp, vertical = 4.dp).testTag("tool-inspector"),
            shape = RoundedCornerShape(20.dp),
            shadowElevation = 2.dp,
            color = colors.surface,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Column {
                PeekHandle(onClose)
                components()
                Row(Modifier.padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(statusColor))
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(step.name, style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(statusText, step.durationMillis?.let { com.cordiact.app.experience.model.durationLabel(it) }).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor,
                        )
                    }
                    IconButton(onClick = { clipboard.setText(AnnotatedString(listOf(preview.arguments, preview.summary.orEmpty()).filter { it.isNotBlank() }.joinToString("\n\n"))) }) {
                        AppGlyph(GlyphName.Copy, "复制工具详情", modifier = Modifier.size(17.dp))
                    }
                    IconButton(onClick = onClose) { AppGlyph(GlyphName.Close, "关闭工具详情", modifier = Modifier.size(17.dp)) }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("概览", "输入参数", "返回内容").forEachIndexed { idx, label ->
                        val active = tab == idx
                        Surface(
                            onClick = { tab = idx },
                            shape = CircleShape,
                            color = if (active) colors.onSurface else colors.surfaceContainerLow,
                        ) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) colors.surface else colors.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                if (step.phase == ToolPhase.FAILED && onSettings != null) {
                    val link = when {
                        step.name.startsWith("ssh_") -> "settings://ssh"
                        step.name.startsWith("termux_") -> "settings://connections/termux"
                        step.name.startsWith("browser_") -> "settings://connections/browser"
                        step.name.startsWith("mcp") || step.name.startsWith("mcp_") -> "settings://mcp"
                        step.name in setOf("root_exec", "shizuku_exec", "priv_exec", "priv_shell", "priv_root") -> "settings://connections/privilege"
                        step.name in setOf("take_screenshot", "read_window_tree", "click_node", "tap", "swipe", "set_text", "scroll", "global_action") -> "settings://connections/screen"
                        step.name.startsWith("web_") || step.name == "search_web" -> "settings://search"
                        else -> null
                    }
                    TextButton(onClick = { onSettings(link) }, modifier = Modifier.padding(horizontal = 12.dp)) { Text("前往设置检查连接与权限") }
                }
                SelectionContainer(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        when (tab) {
                            0 -> {
                                if (card != null) ToolResultCardView(card)
                                if (card == null || preview.provenance?.packageSha256 != null) Text(
                                    preview.summary?.takeIf { it.isNotBlank() } ?: "工具尚未返回可显示摘要",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurface,
                                )
                                if (preview.arguments.isNotBlank()) {
                                    Text("调用参数预览", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                                    Text(
                                        preview.arguments.take(360),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        lineHeight = 18.sp,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                            1 -> {
                                Text(
                                    preview.arguments.ifBlank { "无输入参数" },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                )
                            }
                            else -> {
                                Text(
                                    preview.summary?.ifBlank { "工具尚未返回内容" } ?: "工具尚未返回内容",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PeekHandle(onDismiss: () -> Unit) {
    var distance by remember { mutableFloatStateOf(0f) }
    Box(
        Modifier.fillMaxWidth().height(28.dp)
            .pointerInput(onDismiss) {
                detectVerticalDragGestures(
                    onDragStart = { distance = 0f },
                    onDragEnd = { if (distance > 24.dp.toPx()) onDismiss() },
                    onVerticalDrag = { change, amount -> distance += amount; change.consume() },
                )
            }
            .semantics { contentDescription = "下滑关闭面板" },
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.width(28.dp).height(3.dp).background(MaterialTheme.colorScheme.outlineVariant, CircleShape)) }
}
