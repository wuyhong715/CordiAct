package com.cordiact.app.linux

import android.content.Context
import com.cordiact.core.automation.AutomationCapabilities
import com.cordiact.core.automation.AutomationPlugins
import com.cordiact.core.jobs.JobRegistry
import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxNetworkPolicy
import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxWorkspace
import com.cordiact.core.linux.LinuxWorkspaceProfile
import com.cordiact.core.linux.LinuxWorkspaceState
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDataClass
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolDefinitionRegistry
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolExecutionAction
import com.cordiact.core.tool.ToolExecutionBackend
import com.cordiact.core.tool.ToolExecutionInputKind
import com.cordiact.core.tool.ToolExecutionMetadata
import com.cordiact.core.tool.ToolExecutionPrivilege
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.tool.ToolValueType
import org.json.JSONArray

private const val STATUS_TIMEOUT = 5_000L
private const val EXEC_TIMEOUT = 6 * 60 * 60 * 1000L

fun registerLinuxTools(
    registry: ToolDefinitionRegistry,
    context: Context,
    plugin: LinuxPlugin,
    catalog: LinuxWorkspaceCatalog,
    workspaceExists: (String) -> Boolean,
    jobs: JobRegistry,
) {
    registry.unregister("linux_status")
    registry.unregister("linux_workspace_create")
    registry.unregister("linux_exec")
    registry.register(statusTool(plugin, catalog))
    registry.register(createWorkspaceTool(plugin, catalog, workspaceExists))
    registry.register(execTool(context, plugin, catalog, workspaceExists, jobs))
}

private fun statusTool(plugin: LinuxPlugin, catalog: LinuxWorkspaceCatalog) = ToolDefinition(
    descriptor = ToolDescriptor(
        id = "linux_status", name = "linux_status",
        description = "Inspect the built-in Linux runtime and the current workspace binding.",
        inputSchema = ToolInputSchema(), ownerPluginId = AutomationPlugins.LINUX,
        defaultEnabled = true, requiredCapabilities = emptySet(), timeoutMs = STATUS_TIMEOUT, concurrencySafe = true,
    ),
    executor = { context, _ ->
        val status = plugin.status()
        val workspace = catalog.get(context.workspaceId)
        ToolResult(mapOf(
            "ok" to ToolValue.BooleanValue(true),
            "runtime" to ToolValue.StringValue(status.kind.name.lowercase()),
            "available" to ToolValue.BooleanValue(status.available),
            "launcher_available" to ToolValue.BooleanValue(status.launcherAvailable),
            "rootfs_count" to ToolValue.NumberValue(status.rootfsCount.toDouble()),
            "reason" to ToolValue.StringValue(status.reason),
            "workspace_state" to (workspace?.let { ToolValue.StringValue(it.state.name.lowercase()) } ?: ToolValue.NullValue),
        ))
    },
)

private fun createWorkspaceTool(plugin: LinuxPlugin, catalog: LinuxWorkspaceCatalog, workspaceExists: (String) -> Boolean) = ToolDefinition(
    descriptor = ToolDescriptor(
        id = "linux_workspace_create", name = "linux_workspace_create",
        description = "Install and bind a verified Linux rootfs to an existing CordiAct workspace.",
        inputSchema = ToolInputSchema(parameters = listOf(
            ToolParameter("workspace_id", ToolValueType.STRING, true, "Existing CordiAct workspace id."),
            ToolParameter("rootfs_id", ToolValueType.STRING, true, "Signed rootfs id."),
            ToolParameter("rootfs_version", ToolValueType.STRING, true, "Rootfs version."),
            ToolParameter("abi", ToolValueType.STRING, true, "arm64-v8a or x86_64."),
            ToolParameter("sha256", ToolValueType.STRING, true, "Lowercase SHA-256 of the rootfs."),
            ToolParameter("size_bytes", ToolValueType.INTEGER, true, "Verified rootfs size."),
        )),
        ownerPluginId = AutomationPlugins.LINUX, defaultEnabled = true,
        requiredCapabilities = setOf(AutomationCapabilities.LINUX_EXEC), timeoutMs = EXEC_TIMEOUT, concurrencySafe = false,
    ),
    executor = { _, args ->
        val workspaceId = args.string("workspace_id") ?: return@ToolDefinition error("missing_arg", "workspace_id is required")
        if (!workspaceExists(workspaceId)) return@ToolDefinition error("unknown_workspace", "Workspace does not exist or is archived")
        val manifest = runCatching {
            LinuxRootfsManifest(
                args.string("rootfs_id") ?: error("rootfs_id is required"),
                args.string("rootfs_version") ?: error("rootfs_version is required"),
                args.string("abi") ?: error("abi is required"),
                args.string("sha256") ?: error("sha256 is required"),
                args.long("size_bytes") ?: error("size_bytes is required"),
            )
        }.getOrElse { return@ToolDefinition error("invalid_rootfs", it.message ?: "Invalid rootfs manifest") }
        val profile = LinuxWorkspaceProfile(workspaceId, LinuxRuntimeKind.PROOT, manifest, LinuxNetworkPolicy.OFF)
        val installing = LinuxWorkspace(workspaceId, profile, LinuxWorkspaceState.INSTALLING)
        return@ToolDefinition try {
            val ready = plugin.runtime.install(profile, manifest)
            catalog.put(ready)
            ToolResult(mapOf("ok" to ToolValue.BooleanValue(true), "workspace_id" to ToolValue.StringValue(workspaceId), "state" to ToolValue.StringValue(ready.state.name.lowercase())))
        } catch (failure: Exception) {
            catalog.put(installing.copy(state = LinuxWorkspaceState.FAILED, diagnostic = failure.message))
            error("linux_install_failed", failure.message ?: "Linux rootfs installation failed")
        }
    },
)

private fun execTool(context: Context, plugin: LinuxPlugin, catalog: LinuxWorkspaceCatalog, workspaceExists: (String) -> Boolean, jobs: JobRegistry) = ToolDefinition(
    descriptor = ToolDescriptor(
        id = "linux_exec", name = "linux_exec",
        description = "Run an argv JSON array inside the current CordiAct Linux workspace.",
        inputSchema = ToolInputSchema(parameters = listOf(
            ToolParameter("command", ToolValueType.STRING, true, "JSON argv array, for example [\"sh\",\"-lc\",\"pwd\"]."),
            ToolParameter("cwd", ToolValueType.STRING, false, "Absolute path inside the workspace."),
            ToolParameter("timeout_ms", ToolValueType.INTEGER, false, "Execution timeout."),
            ToolParameter("background", ToolValueType.BOOLEAN, false, "Run as a durable local job."),
        )),
        ownerPluginId = AutomationPlugins.LINUX, defaultEnabled = true,
        requiredCapabilities = setOf(AutomationCapabilities.LINUX_EXEC), timeoutMs = EXEC_TIMEOUT, concurrencySafe = false,
        execution = ToolExecutionMetadata(listOf(ToolExecutionAction(
            action = "exec", backend = ToolExecutionBackend.LINUX,
            inputKind = ToolExecutionInputKind.COMMAND, inputParameter = "command",
            cwdParameter = "cwd", privilege = ToolExecutionPrivilege.STANDARD,
            dataClasses = setOf(ToolDataClass.SHELL_COMMAND),
        ))),
    ),
    executor = { invocation, args ->
        val workspaceId = invocation.workspaceId
        if (!workspaceExists(workspaceId)) return@ToolDefinition error("unknown_workspace", "Workspace does not exist or is archived")
        val workspace = catalog.get(workspaceId) ?: return@ToolDefinition error("linux_workspace_unconfigured", "Create a Linux workspace binding first")
        val argv = runCatching {
            val json = JSONArray(args.string("command") ?: error("command is required"))
            (0 until json.length()).map { json.getString(it) }
        }.getOrElse { return@ToolDefinition error("invalid_argv", it.message ?: "command must be a JSON argv array") }
        val command = runCatching { LinuxCommandSpec(argv, args.string("cwd") ?: "/workspace", timeoutMillis = args.long("timeout_ms") ?: 30_000L) }
            .getOrElse { return@ToolDefinition error("invalid_command", it.message ?: "Invalid Linux command") }
        val session = runCatching { plugin.runtime.start(workspace) }.getOrElse { return@ToolDefinition error("linux_unavailable", it.message ?: "Linux runtime unavailable") }
        if (args.boolean("background") == true) {
            val handle = LinuxCommandJobExecutor(context, jobs).submit(workspaceId, invocation.sessionId ?: "ephemeral", session, command)
            return@ToolDefinition ToolResult(mapOf("ok" to ToolValue.BooleanValue(true), "job_id" to ToolValue.StringValue(handle.id), "state" to ToolValue.StringValue("running")))
        }
        try {
            val result = session.execute(command)
            ToolResult(mapOf("ok" to ToolValue.BooleanValue(result.isSuccess), "exit_code" to (result.exitCode?.let { ToolValue.NumberValue(it.toDouble()) } ?: ToolValue.NullValue), "stdout" to ToolValue.StringValue(result.stdout), "stderr" to ToolValue.StringValue(result.stderr), "timed_out" to ToolValue.BooleanValue(result.timedOut), "truncated" to ToolValue.BooleanValue(result.truncated)))
        } finally { session.stop() }
    },
)

private fun ToolArguments.string(name: String): String? = (values[name] as? ToolValue.StringValue)?.value
private fun ToolArguments.long(name: String): Long? = (values[name] as? ToolValue.NumberValue)?.value?.toLong()
private fun ToolArguments.boolean(name: String): Boolean? = (values[name] as? ToolValue.BooleanValue)?.value

private fun error(code: String, message: String) = ToolResult(mapOf("ok" to ToolValue.BooleanValue(false), "error" to ToolValue.StringValue(code), "message" to ToolValue.StringValue(message)))
