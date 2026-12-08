package com.cordiact.app.linux

import com.cordiact.core.automation.AutomationCapabilities
import com.cordiact.core.automation.AutomationPlugins
import com.cordiact.core.jobs.JobRegistry
import com.cordiact.core.jobs.JobState
import com.cordiact.core.jobs.LinuxJobOperation
import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxNetworkPolicy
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
// Tool Manager bounds one invocation to five minutes. Long-running development work uses the
// background job path, whose command timeout remains governed by LinuxCommandSpec/profile.
private const val EXEC_TIMEOUT = 5 * 60 * 1000L
private val PROOT_NETWORK_NAMES = PRootLinuxProcessLauncher.NETWORK_POLICIES.map { it.name }

data class LinuxProjectScope(val bindingId: String, val guestRoot: String)

fun registerLinuxTools(
    registry: ToolDefinitionRegistry,
    plugin: LinuxPlugin,
    catalog: LinuxWorkspaceCatalog,
    workspaceExists: (String) -> Boolean,
    jobs: JobRegistry,
    projectScope: (String, String) -> LinuxProjectScope? = { _, _ -> null },
) {
    registry.unregister("linux_status")
    registry.unregister("linux_workspace_create")
    registry.unregister("linux_exec")
    registry.unregister("linux_project_task")
    registry.register(statusTool(plugin, catalog))
    registry.register(createWorkspaceTool(plugin, catalog, workspaceExists))
    registry.register(execTool(plugin, catalog, workspaceExists, LinuxCommandJobExecutor(jobs), projectScope))
    registry.register(projectTaskTool(plugin, catalog, workspaceExists, LinuxCommandJobExecutor(jobs), projectScope))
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
        val images = plugin.runtime.availableManifests().map { image ->
            ToolValue.ObjectValue(mapOf(
                "id" to ToolValue.StringValue(image.id),
                "version" to ToolValue.StringValue(image.version),
                "abi" to ToolValue.StringValue(image.abi),
                "revision" to ToolValue.StringValue(image.slotName()),
            ))
        }
        val available = workspace?.let(plugin.runtime::canExecute) == true
        val reason = when {
            !status.launcherAvailable -> "Linux process launcher is unavailable"
            workspace == null -> "No signed Linux image is installed in this workspace"
            available -> "Linux workspace is ready"
            else -> workspace.diagnostic ?: "Current Linux workspace state or profile prevents execution"
        }
        ToolResult(mapOf(
            "ok" to ToolValue.BooleanValue(true),
            "runtime" to ToolValue.StringValue(status.kind.name.lowercase()),
            "available" to ToolValue.BooleanValue(available),
            "launcher_available" to ToolValue.BooleanValue(status.launcherAvailable),
            "reason" to ToolValue.StringValue(reason),
            "images" to ToolValue.ArrayValue(images),
            "image_revision" to (workspace?.profile?.rootfs?.slotName()?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
            "network" to (workspace?.profile?.network?.name?.let(ToolValue::StringValue) ?: ToolValue.NullValue),
            "network_policies" to ToolValue.ArrayValue(
                if (status.launcherAvailable) PROOT_NETWORK_NAMES.map(ToolValue::StringValue) else emptyList(),
            ),
            "workspace_state" to (workspace?.let { ToolValue.StringValue(it.state.name.lowercase()) } ?: ToolValue.NullValue),
        ))
    },
)

private fun createWorkspaceTool(plugin: LinuxPlugin, catalog: LinuxWorkspaceCatalog, workspaceExists: (String) -> Boolean) = ToolDefinition(
    descriptor = ToolDescriptor(
        id = "linux_workspace_create", name = "linux_workspace_create",
        description = "Install a bundled, signed Linux rootfs in the current CordiAct workspace.",
        inputSchema = ToolInputSchema(parameters = listOf(
            ToolParameter("image_revision", ToolValueType.STRING, true, "Signed image revision from linux_status.", maxLength = 64),
            ToolParameter("network", ToolValueType.STRING, description = "Defaults to OFF. FULL grants network access.",
                enumValues = PROOT_NETWORK_NAMES),
        )),
        ownerPluginId = AutomationPlugins.LINUX, defaultEnabled = true,
        requiredCapabilities = setOf(AutomationCapabilities.LINUX_EXEC), timeoutMs = EXEC_TIMEOUT, concurrencySafe = false,
        execution = ToolExecutionMetadata(listOf(ToolExecutionAction(
            action = "install", backend = ToolExecutionBackend.LINUX,
            inputKind = ToolExecutionInputKind.ARTIFACT_INSTALL, inputParameter = "image_revision",
            supplementalInputParameters = listOf("network"),
            resolveTarget = { arguments ->
                plugin.runtime.availableManifests().firstOrNull { it.slotName() == arguments.string("image_revision") }
                    ?.let {
                        val network = arguments.string("network") ?: LinuxNetworkPolicy.OFF.name
                        "${it.id} ${it.version} (${it.abi}, $network)"
                    }
            },
            privilege = ToolExecutionPrivilege.STANDARD,
            dataClasses = setOf(ToolDataClass.ROOTFS_ARTIFACT),
        ))),
    ),
    executor = { invocation, args ->
        val workspaceId = invocation.workspaceId
        if (!workspaceExists(workspaceId)) return@ToolDefinition error("unknown_workspace", "Workspace does not exist or is archived")
        if (catalog.get(workspaceId)?.state in setOf(LinuxWorkspaceState.RUNNING, LinuxWorkspaceState.STARTING, LinuxWorkspaceState.STOPPING)) {
            return@ToolDefinition error("linux_workspace_busy", "Wait for the current Linux session to finish")
        }
        val manifest = plugin.runtime.availableManifests().firstOrNull { it.slotName() == args.string("image_revision") }
            ?: return@ToolDefinition error("invalid_rootfs", "Choose a signed image listed by linux_status")
        val networkName = args.string("network") ?: LinuxNetworkPolicy.OFF.name
        val network = PRootLinuxProcessLauncher.NETWORK_POLICIES.firstOrNull { it.name == networkName }
            ?: return@ToolDefinition error("invalid_network_policy", "PRoot supports only OFF and FULL")
        val profile = LinuxWorkspaceProfile(workspaceId, LinuxRuntimeKind.PROOT, manifest, network)
        return@ToolDefinition try {
            val ready = catalog.install(profile) {
                check(workspaceExists(workspaceId)) { "Workspace does not exist or is archived" }
                plugin.runtime.install(profile, manifest)
            }
            ToolResult(mapOf(
                "ok" to ToolValue.BooleanValue(true),
                "workspace_id" to ToolValue.StringValue(workspaceId),
                "state" to ToolValue.StringValue(ready.state.name.lowercase()),
                "network" to ToolValue.StringValue(network.name),
            ))
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        } catch (failure: Exception) {
            error("linux_install_failed", failure.message ?: "Linux rootfs installation failed")
        }
    },
)

private fun execTool(
    plugin: LinuxPlugin,
    catalog: LinuxWorkspaceCatalog,
    workspaceExists: (String) -> Boolean,
    commands: LinuxCommandJobExecutor,
    projectScope: (String, String) -> LinuxProjectScope? = { _, _ -> null },
    id: String = "linux_exec",
    description: String = "Run an argv JSON array inside the current CordiAct Linux workspace.",
    operation: (ToolArguments) -> LinuxJobOperation = { LinuxJobOperation.COMMAND },
) = ToolDefinition(
    descriptor = ToolDescriptor(
        id = id, name = id,
        description = description,
        inputSchema = ToolInputSchema(parameters = buildList {
            if (id == "linux_project_task") add(ToolParameter("operation", ToolValueType.STRING, true,
                "Project operation to execute in the Linux workspace.",
                enumValues = listOf("BUILD", "TEST", "DEBUG")))
            addAll(listOf(
            ToolParameter("command", ToolValueType.STRING, true, "JSON argv array, for example [\"sh\",\"-lc\",\"pwd\"]."),
            ToolParameter("image_revision", ToolValueType.STRING, true, "Current image revision from linux_status.", maxLength = 64),
            ToolParameter("network", ToolValueType.STRING, true, "Current workspace network policy from linux_status.",
                enumValues = PROOT_NETWORK_NAMES),
            ToolParameter("project_revision", ToolValueType.STRING, id == "linux_project_task", "Current project registration revision."),
            ToolParameter("cwd", ToolValueType.STRING, false, "Absolute path inside the workspace."),
            ToolParameter("timeout_ms", ToolValueType.INTEGER, false, "Execution timeout."),
            ToolParameter("background", ToolValueType.BOOLEAN, false, "Return a job ID immediately and keep an execution receipt."),
            ))
        }),
        ownerPluginId = AutomationPlugins.LINUX, defaultEnabled = true,
        requiredCapabilities = setOf(AutomationCapabilities.LINUX_EXEC), timeoutMs = EXEC_TIMEOUT, concurrencySafe = false,
        execution = ToolExecutionMetadata(listOf(ToolExecutionAction(
            action = if (id == "linux_project_task") "project_task" else "exec", backend = ToolExecutionBackend.LINUX,
            inputKind = ToolExecutionInputKind.COMMAND, inputParameter = "command",
            supplementalInputParameters = buildList {
                add("image_revision")
                add("network")
                if (id == "linux_project_task") add("project_revision")
            },
            cwdParameter = "cwd", privilege = ToolExecutionPrivilege.STANDARD,
            dataClasses = setOf(ToolDataClass.SHELL_COMMAND),
        ))),
    ),
    executor = { invocation, args ->
        val workspaceId = invocation.workspaceId
        val ownerSessionId = invocation.sessionId ?: return@ToolDefinition error("session_required", "Open a session before executing a Linux command")
        if (!workspaceExists(workspaceId)) return@ToolDefinition error("unknown_workspace", "Workspace does not exist or is archived")
        val workspace = catalog.get(workspaceId) ?: return@ToolDefinition error("linux_workspace_unconfigured", "Create a Linux workspace binding first")
        if (args.string("image_revision") != workspace.profile.rootfs.slotName() || args.string("network") != workspace.profile.network.name) {
            return@ToolDefinition error("linux_workspace_changed", "Read the current Linux image and network policy before requesting execution")
        }
        val argv = runCatching {
            val json = JSONArray(args.string("command") ?: error("command is required"))
            List(json.length()) { index -> json.get(index) as? String ?: error("Every argv entry must be a string") }
        }.getOrElse { return@ToolDefinition error("invalid_argv", it.message ?: "command must be a JSON argv array") }
        val scope = if (id == "linux_project_task") {
            val current = runCatching { projectScope(workspaceId, ownerSessionId) }.getOrNull()
                ?: return@ToolDefinition error("linux_project_unbound", "Bind a current project before running a project task")
            if (args.string("project_revision") != current.bindingId) {
                return@ToolDefinition error("linux_project_changed", "Read the current project binding before requesting execution")
            }
            current
        } else null
        val cwd = args.string("cwd") ?: scope?.guestRoot ?: "/workspace"
        if (cwd != "/workspace" && !cwd.startsWith("/workspace/")) {
            return@ToolDefinition error("invalid_command", "cwd must stay inside /workspace")
        }
        if (scope != null && cwd != scope.guestRoot && !cwd.startsWith("${scope.guestRoot}/")) {
            return@ToolDefinition error("invalid_project_cwd", "cwd must stay inside the selected project")
        }
        val background = args.boolean("background") == true
        val timeout = args.long("timeout_ms") ?: minOf(30_000L, workspace.profile.maxCommandMillis)
        if (!background && timeout >= EXEC_TIMEOUT) {
            return@ToolDefinition error("invalid_command", "Use background execution for commands lasting five minutes or more")
        }
        val command = runCatching {
            require(timeout <= workspace.profile.maxCommandMillis) { "Timeout exceeds the Linux workspace profile" }
            LinuxCommandSpec(argv, cwd, timeoutMillis = timeout, network = workspace.profile.network)
        }.getOrElse { return@ToolDefinition error("invalid_command", it.message ?: "Invalid Linux command") }
        val jobOperation = runCatching { operation(args) }.getOrElse {
            return@ToolDefinition error("invalid_operation", it.message ?: "Invalid Linux project operation")
        }
        val session = runCatching { plugin.runtime.start(workspace) }.getOrElse { return@ToolDefinition error("linux_unavailable", it.message ?: "Linux runtime unavailable") }
        try {
            catalog.beginRun(workspace, session.id)
        } catch (failure: Exception) {
            runCatching { session.stop() }
            return@ToolDefinition error("linux_workspace_changed", failure.message ?: "Linux workspace changed")
        }
        val finish = { state: JobState -> catalog.finishRun(workspaceId, session.id, state) }
        try {
            if (background) {
                val job = commands.submit(workspace, ownerSessionId, session, command, finish, jobOperation, background,
                    projectId = scope?.bindingId, projectCwd = scope?.guestRoot).snapshot
                return@ToolDefinition ToolResult(mapOf(
                    "ok" to ToolValue.BooleanValue(true),
                    "job_id" to ToolValue.StringValue(job.id),
                    "operation" to ToolValue.StringValue(jobOperation.name),
                    "background" to ToolValue.BooleanValue(true),
                    "state" to ToolValue.StringValue(job.state.name.lowercase()),
                ))
            }
            val receipt = commands.execute(workspace, ownerSessionId, session, command, finish, jobOperation,
                projectId = scope?.bindingId, projectCwd = scope?.guestRoot)
            ToolResult(mapOf(
                "ok" to ToolValue.BooleanValue(receipt.job.state == JobState.SUCCEEDED),
                "job_id" to ToolValue.StringValue(receipt.job.id),
                "operation" to ToolValue.StringValue(jobOperation.name),
                "background" to ToolValue.BooleanValue(false),
                "state" to ToolValue.StringValue(receipt.job.state.name.lowercase()),
                "exit_code" to (receipt.job.exitCode?.let { ToolValue.NumberValue(it.toDouble()) } ?: ToolValue.NullValue),
                "stdout" to ToolValue.StringValue(receipt.result?.stdout.orEmpty()),
                "stderr" to ToolValue.StringValue(receipt.result?.stderr.orEmpty()),
                "timed_out" to ToolValue.BooleanValue(receipt.job.state == JobState.TIMED_OUT),
                "resource_limit_exceeded" to ToolValue.BooleanValue(receipt.result?.resourceLimitExceeded == true),
                "truncated" to ToolValue.BooleanValue(receipt.job.outputTruncated),
                "untrusted" to ToolValue.BooleanValue(true),
            ))
        } catch (failure: Exception) {
            error("linux_job_failed", failure.message ?: "Linux job unavailable")
        }
    },
)

private fun projectTaskTool(
    plugin: LinuxPlugin,
    catalog: LinuxWorkspaceCatalog,
    workspaceExists: (String) -> Boolean,
    commands: LinuxCommandJobExecutor,
    projectScope: (String, String) -> LinuxProjectScope? = { _, _ -> null },
) = execTool(
    plugin, catalog, workspaceExists, commands,
    projectScope = projectScope,
    id = "linux_project_task",
    description = "Build, test, or debug the current project in the shared Linux workspace.",
    operation = { args ->
        when (args.string("operation")) {
            "BUILD" -> LinuxJobOperation.BUILD
            "TEST" -> LinuxJobOperation.TEST
            "DEBUG" -> LinuxJobOperation.DEBUG
            else -> throw IllegalArgumentException("operation must be BUILD, TEST, or DEBUG")
        }
    },
)

private fun ToolArguments.string(name: String): String? = (values[name] as? ToolValue.StringValue)?.value
private fun ToolArguments.long(name: String): Long? = (values[name] as? ToolValue.NumberValue)?.value?.toLong()
private fun ToolArguments.boolean(name: String): Boolean? = (values[name] as? ToolValue.BooleanValue)?.value

private fun error(code: String, message: String) = ToolResult(mapOf("ok" to ToolValue.BooleanValue(false), "error" to ToolValue.StringValue(code), "message" to ToolValue.StringValue(message)))
