package com.cordiact.app

import android.app.Application
import android.os.Build
import android.os.Process
import android.util.Log
import com.cordiact.app.automation.AutomationRuntime
import com.cordiact.app.conversation.AndroidConversationStorageProvider
import com.cordiact.app.conversation.BundledConversationPluginCatalog
import com.cordiact.app.conversation.BundledConversationPlugins
import com.cordiact.app.conversation.ConversationAttachmentStorage
import com.cordiact.app.conversation.ConversationStorage
import com.cordiact.app.conversation.ConversationStorageProvider
import com.cordiact.app.conversation.WorkbenchTurnSubmitter
import com.cordiact.app.conversation.observeConversationTurns
import com.cordiact.app.conversation.scheduleConversationStorageCleanup
import com.cordiact.app.model.AndroidProviderApiKeyStore
import com.cordiact.app.mission.AndroidMissionStateStore
import com.cordiact.app.plugin.AndroidPluginLifecycle
import com.cordiact.app.plugin.AndroidPluginManagement
import com.cordiact.app.plugin.AndroidSessionPluginActions
import com.cordiact.app.plugin.AndroidWorkspacePluginPackages
import com.cordiact.app.render.registerPreviewTools
import com.cordiact.app.tool.AndroidToolDispatcher
import com.cordiact.core.conversation.ModelAdapterPlugin
import com.cordiact.core.conversation.ModelAdapterService
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.ModelToolSpec
import com.cordiact.core.conversation.SessionManagerPlugin
import com.cordiact.core.conversation.SessionManagerService
import com.cordiact.core.file.WorkspaceFileService
import com.cordiact.core.mission.CordiCoordinatorPlugin
import com.cordiact.core.mission.CordiCoordinatorService
import com.cordiact.core.mission.InMemoryCordiCoordinator
import com.cordiact.core.mission.registerMissionTools
import com.cordiact.core.plugin.AuthoredPluginForeground
import com.cordiact.core.plugin.AuthoredPluginRuntime
import com.cordiact.core.plugin.ContextPlugin
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginManagerService
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.plugin.pluginManagerPluginSpec
import com.cordiact.core.sandbox.SandboxManagerPlugin
import com.cordiact.core.sandbox.SandboxManagerService
import com.cordiact.core.skill.SkillIndexRenderer
import com.cordiact.core.subagent.ChildNotice
import com.cordiact.core.subagent.ChildToolPlanner
import com.cordiact.core.subagent.ChildTurnOutcome
import com.cordiact.core.subagent.ChildTurnRunner
import com.cordiact.core.tool.GrantedScope
import com.cordiact.core.tool.ToolActivationContext
import com.cordiact.core.tool.ToolManagerService
import com.cordiact.core.toolloop.TOOL_LOOP_CONTRIBUTIONS
import com.cordiact.core.toolloop.ToolLoopOutcome
import com.cordiact.core.toolloop.ToolLoopPlugin
import com.cordiact.core.toolloop.ToolLoopStop
import com.cordiact.core.toolloop.WorkspaceToolLoops
import com.cordiact.core.workspace.WorkspaceManagerService
import com.cordiact.interaction.InteractionContext
import com.cordiact.interaction.MutableFillValueStore
import com.cordiact.model.providers.ConversationTurnService
import com.cordiact.model.providers.ModelProviderRegistryService
import com.cordiact.subagent.BackgroundSubagentPlugin
import com.cordiact.subagent.BackgroundSubagentRuntime
import com.cordiact.subagent.OrchestrationPlugin
import com.cordiact.subagent.SubagentPlugin
import com.cordiact.subagent.SubagentRuntime
import com.cordiact.subagent.registerOrchestrationTools

/** Opens the plugin host, recovers durable state, then registers and enables core conversation plugins. */
open class CordiActApplication : Application(), androidx.work.Configuration.Provider {
    // Supports on-demand initialization when AndroidX Startup is not installed by the host.
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().build()

    lateinit var pluginLifecycle: AndroidPluginLifecycle
        private set
    lateinit var conversationStore: ConversationStorage
        private set
    lateinit var conversationCatalog: BundledConversationPlugins
        private set
    private val workspaceCapabilitySettings by lazy { com.cordiact.app.settings.CapabilitySettingsStore(this) }
    internal val remoteConnectors by lazy {
        com.cordiact.app.remote.RemoteConnectorRegistry(workspaceCapabilitySettings::enabled)
    }

    internal val remoteDirectory by lazy {
        com.cordiact.app.remote.RemoteDirectory(
            com.cordiact.app.remote.RemoteConnectionStore(this),
            remoteConnectors,
            isForegroundSession = { sessionId ->
                activeSessionId == sessionId &&
                    sessions.getSession(sessionId)?.let { session ->
                        session.kind == com.cordiact.core.conversation.SessionKind.USER &&
                            session.archivedAtMillis == null &&
                            workspaceManager.findSessionWorkspace(session.workspaceId) != null
                    } == true
            },
        )
    }

    internal val extensionPackages = AndroidWorkspacePluginPackages(this)
    internal val sessionPluginActions = AndroidSessionPluginActions(this) { authoredPlugins }
    private val pluginManagement by lazy {
        AndroidPluginManagement(this) { workspaceId, capability ->
            workspaceCapabilitySettings.enabled(workspaceId, capability)
        }
    }

    lateinit var workspaceManager: WorkspaceManagerService
        private set
    lateinit var cordiCoordinatorPlugin: CordiCoordinatorPlugin
        private set
    val missionCoordinator: CordiCoordinatorService
        get() = cordiCoordinatorPlugin
    lateinit var modelAdapterPlugin: ModelAdapterPlugin
        private set
    lateinit var providerApiKeyStore: AndroidProviderApiKeyStore
        private set
    val automationTasks by lazy { com.cordiact.app.automation.tasks.AutomationTaskRuntime(this) }
    fun automationToolSpecs(workspaceId: String, model: ModelId) = availableToolSpecs(workspaceId, model)
    fun automationToolDispatcher(): com.cordiact.core.toolloop.ToolDispatcher = toolDispatcher

    lateinit var turnService: ConversationTurnService
        private set
    lateinit var sessionManagerPlugin: SessionManagerPlugin
        private set
    private lateinit var authoredPlugins: AuthoredPluginRuntime
    internal val authoredPluginForeground = AuthoredPluginForeground()
    internal val authoredPackagePreviews = com.cordiact.core.plugin.AuthoredPackagePreviews(authoredPluginForeground)
    lateinit var sandboxManagerPlugin: SandboxManagerPlugin
        private set
    lateinit var interactionPlugin: com.cordiact.interaction.InteractionPlugin
        private set

    /** Screen / browser / display / privilege plugins. Created once per process. */
    lateinit var automationRuntime: AutomationRuntime
        private set

    /**
     * Scopes granted by the most recent `@` reference, keyed by session.
     *
     * Keyed rather than global: two sessions can be mid-turn at once, and a session's grant
     * must never become another session's grant. Held here rather than passed through a model
     * call because the tool layer is the only consumer — nothing is read up front, so the grant
     * has to outlive the submit and be visible when a tool actually runs.
     */
    private val turnGrants = java.util.concurrent.ConcurrentHashMap<String, List<GrantedScope>>()

    internal val workspaceMemory by lazy {
        com.cordiact.app.memory.WorkspaceMemory(
            context = this,
            workspaces = { workspaceManager },
            sessions = { sessions },
            isTurnActive = { turnService.isTurnActive(it) },
            model = {
                val selection = com.cordiact.app.memory.ExtractionModelSelectionStore(this)
                val default = com.cordiact.app.model.ConversationModelSelectionStore(this).defaultModel()
                (selection.resolve(modelAdapter.models().map { it.id }.toSet(), default)
                    as? com.cordiact.app.experience.settings.ModelRoleResolution.Resolved)?.model
            },
            generate = { request, emit -> modelAdapter.generate(request, emit) },
        )
    }
    internal val memorySettingsRequest = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** The grant set to attach to a tool invocation for [sessionId]. */
    fun currentTurnGrants(sessionId: String): List<GrantedScope> = turnGrants[sessionId] ?: emptyList()

    private fun recordTurnGrants(sessionId: String, grants: List<GrantedScope>) {
        if (grants.isEmpty()) turnGrants.remove(sessionId) else turnGrants[sessionId] = grants
    }

    @Volatile var activeSessionId: String? = null
        private set

    val sandboxManager: SandboxManagerService get() = sandboxManagerPlugin
    val interactionService: com.cordiact.interaction.InteractionService
        get() = conversationCatalog.interactionService
    val fillValues: MutableFillValueStore
        get() = conversationCatalog.fillValueStore
    /** Attachment catalogue (drafts included) and the import pipeline, for the composer. */
    val attachments: ConversationAttachmentStorage get() = conversationCatalog.attachmentCatalog
    val attachmentImporter: com.cordiact.app.attachment.AndroidAttachmentImportService
        get() = conversationCatalog.attachmentImportService

    val modelAdapter: ModelAdapterService get() = modelAdapterPlugin
    internal val workspaceConnections by lazy { com.cordiact.app.experience.settings.WorkspaceConnections(this) }
    internal fun workspaceModels(workspaceId: String) = modelAdapter.models()
        .filterNot { com.cordiact.app.experience.settings.WorkspaceConnections.isScopedModel(it.id.providerId) } + workspaceConnections.models(workspaceId)

    val modelProviders: ModelProviderRegistryService get() = conversationCatalog.modelProviderRegistryPlugin
    val sessions: SessionManagerService get() = sessionManagerPlugin
    internal val goalStore by lazy { com.cordiact.app.conversation.AndroidWorkspaceGoalStore(this) }
    internal val workspaceGoals by lazy {
        com.cordiact.core.goal.WorkspaceGoals(goalStore,
            isOpenUserSession = { workspaceId, sessionId -> isOpenPluginSession(InteractionContext(sessionId, workspaceId)) })
    }
    internal val hostTasks by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) null else
            com.cordiact.app.conversation.AndroidHostTaskObservations(this,
                session = { sessions.getSession(it) }, workspaceActive = { workspaceManager.findSessionWorkspace(it) != null })
    }
    val tools: ToolManagerService get() = conversationCatalog.toolManagerService
    /** First-class Linux runtime binding for the active CordiAct workspace. */
    val linuxPlugin: com.cordiact.app.linux.LinuxPlugin
        get() = automationRuntime.linuxPlugin
    val linuxWorkspaceCatalog: com.cordiact.app.linux.LinuxWorkspaceCatalog
        get() = automationRuntime.linuxWorkspaceCatalog

    private val skillIndexRenderer = SkillIndexRenderer()

    /**
     * Reports waiting to reach a parent Session.
     *
     * One FIFO, ordered by a single sequence: a child's message and its settlement can never be
     * reordered, which is the failure mode two queues with different drain priorities produce.
     */
    private val asyncTurnInbox = com.cordiact.core.inbox.DefaultAgentInbox()

    private val wakePolicy = com.cordiact.core.inbox.WakePolicy()

    private val asyncTurnCoordinator by lazy {
        com.cordiact.core.inbox.AsyncTurnCoordinator(
            policy = wakePolicy,
            ledger = com.cordiact.core.inbox.SlidingWindowWakeLedger(wakePolicy),
            activity = com.cordiact.core.inbox.SessionActivity { sessionId -> turnService.isTurnActive(sessionId) },
            startTurn = {},
            tryStartTurn = ::wakeSession,
        )
    }

    /**
     * Bounds how many child Sessions keep their working set in memory.
     *
     * Only a closed child is evictable: an open one can still be continued, and dropping it would
     * silently turn "continue this child" into "that child never existed".
     */
    private val residentSessions = com.cordiact.core.subagent.ResidentSessions(maxResident = 8) { childSessionId ->
        backgroundSubagents.isForgettable(childSessionId)
    }

    /** The user's choice of summarisation model; unset means rule-based summaries. */
    private val summaryModelStore by lazy { com.cordiact.app.context.SummaryModelSelectionStore(this) }

    /**
     * Where the user's summarisation-model choice lives.
     *
     * Exposed so the settings surface (designed later, in one pass) has one entry point to read and
     * set it, instead of a second bespoke picker grown here.
     */
    val summaryModelSelection: com.cordiact.app.context.SummaryModelSelectionStore
        get() = summaryModelStore

    internal val contextPolicy = com.cordiact.core.context.ContextPolicy()
    internal val toolOutputGate by lazy {
        com.cordiact.core.context.DefaultToolOutputGate(
            conversationCatalog.spillStore, headChars = contextPolicy.toolHeadChars, tailChars = contextPolicy.toolTailChars,
        )
    }

    /** Shared by interactive, delegated and woken turns. */
    private val toolLoops = WorkspaceToolLoops()
    private val workspaceDefaults by lazy { com.cordiact.core.settings.WorkspaceDefaults(conversationCatalog.fileManager) }
    private val toolLoopPlugin by lazy {
        ToolLoopPlugin(
            limits = com.cordiact.core.toolloop.ToolLoopLimits(
                maxResultChars = contextPolicy.maxInlineToolChars, foldToolResultsAfter = contextPolicy.foldAfterRounds,
            ),
            gate = toolOutputGate,
            inbox = asyncTurnInbox,
            parentMessages = conversationStore.parentAgentInbox,
            onReportsDelivered = { items ->
                // Settlement notices also have a start-of-turn path. Retire the exact notice the loop delivered.
                val bySession = items.filter { it.kind == com.cordiact.core.inbox.InboxItemKind.CHILD_SETTLED }
                    .groupBy { it.sessionId }
                bySession.forEach { (sessionId, delivered) ->
                    runCatching { backgroundSubagents.acknowledgeNotices(sessionId, delivered.map { it.sourceId }) }
                }
            },
            limitsForWorkspace = workspaceDefaults::toolLoopLimits,
        )
    }

    val approvalGateway = com.cordiact.core.action.ObservingApprovalGateway(com.cordiact.core.action.DefaultApprovalGateway())

    /** Credential vault + mandatory security gate; lazily opens its private no-backup database. */
    val credentialVaultRuntime: com.cordiact.app.security.CredentialVaultRuntime by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        com.cordiact.app.security.CredentialVaultRuntime.get(this, approvalGateway)
    }

    private val toolDispatcher by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AndroidToolDispatcher(tools, credentialVaultRuntime.sensitivePayloads,
            authorizeResult = memoryTools::authorize, observeResult = memoryTools::observe)
    }
    private val memoryTools by lazy {
        com.cordiact.app.memory.MemoryTools(workspaceMemory, { workspace, name ->
            conversationCatalog.skillPlugin.catalog(workspace).skills.firstOrNull { it.name == name }?.origin ==
                com.cordiact.core.skill.SkillOrigin.GENERATED
        }, { id -> conversationCatalog.toolRegistry.get(id)?.descriptor?.ownerPluginId })
    }

    /**
     * Tools the model may call this turn.
     *
     * Filtered by `dispatchable` rather than merely enabled: a tool whose owner is unavailable
     * or whose capability is missing cannot run, so offering it would only produce a failing
     * call the model has to recover from.
     */
    private fun availableToolSpecs(
        workspaceId: String, model: ModelId, sessionId: String? = null, allowAuthoring: Boolean = false,
    ): List<ModelToolSpec> =
        try {
            AndroidToolDispatcher.catalogSpecs(
                tools.resolveCatalog(ToolActivationContext(workspaceId, model.providerId, model.modelId, sessionId)),
            ).filter { spec ->
                (allowAuthoring || spec.name != com.cordiact.core.plugin.AUTHORED_PLUGIN_TOOL_ID) &&
                    when (spec.name) {
                        com.cordiact.app.memory.MemoryTools.READ, com.cordiact.app.memory.MemoryTools.SEARCH ->
                            runCatching { workspaceMemory.canRead(workspaceId, sessionId) }.getOrDefault(false)
                        com.cordiact.app.memory.MemoryTools.PROPOSE ->
                            sessionId != null && runCatching { workspaceMemory.state(workspaceId).enabled }.getOrDefault(false) &&
                                sessions.getSession(sessionId)?.kind == com.cordiact.core.conversation.SessionKind.USER
                        else -> true
                    }
            }
        } catch (e: Exception) {
            emptyList()
        }

    /**
     * Runs one delegated child turn through the same loop the user's turn uses.
     *
     * Deliberately not a second, simpler turn path: a child that skipped the tool loop would be
     * a model with no tools, and a child that skipped persistence would leave no transcript for
     * the user to open. The only difference is that the outcome is returned rather than streamed.
     */
    private val childTurnRunner = ChildTurnRunner { request ->
        val projects = conversationCatalog.sessionProjects
        val project = request.context.projectSelection?.let {
            projects.captureTurn(request.context.workspaceId, request.sessionId, it)
        } ?: projects.withExpected(request.context.workspaceId, request.sessionId, null) { null }
        val outcome = turnService.runTurnToCompletion(
            sessionId = request.sessionId,
            model = request.model,
            text = request.prompt,
            tools = request.tools,
            toolLoop = toolLoops,
            dispatcher = toolDispatcher,
            toolContext = request.context.copy(projectSelection = project?.selection,
                modelProviderId = request.model.providerId, modelId = request.model.modelId),
            systemContext = listOfNotNull(request.systemContext, project?.modelContext()).joinToString("\n\n").takeIf(String::isNotBlank),
            sourceMetadataJson = org.json.JSONObject().apply {
                request.preset?.let { preset ->
                    put("subagent_preset_id", preset.id)
                    put("subagent_preset_source", preset.source)
                }
                project?.let { put("project_context", org.json.JSONObject(it.receipt())) }
            }.takeIf { it.length() > 0 }?.toString(),
            maySendRound = {
                projects.withExpected(request.context.workspaceId, request.sessionId, project?.selection) {}
                request.maySendRound?.invoke() != false
            },
        )
        when (outcome) {
            is ToolLoopOutcome.Completed -> ChildTurnOutcome(outcome.text, ToolLoopStop.COMPLETED)
            is ToolLoopOutcome.Stopped -> ChildTurnOutcome(outcome.lastText, outcome.reason)
        }
    }

    /**
     * The delegation runtime.
     *
     * Built here rather than inside [BundledConversationPlugins] because it needs the turn
     * service and the tool list, which only the host has. The tool planner reuses
     * [availableToolSpecs] instead of assembling a list of its own, so a child can never be
     * offered a tool its parent could not call.
     */
    private val subagentRuntime: SubagentRuntime by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SubagentRuntime(
            sessions = sessionManagerPlugin,
            runner = childTurnRunner,
            toolPlanner = ChildToolPlanner { workspaceId, model -> availableToolSpecs(workspaceId, model) },
            systemContextFor = { workspaceId -> skillIndexFor(workspaceId) },
            packagePresets = conversationCatalog.packageAgentContributions,
            childSessionTools = { workspaceId, model, sessionId -> availableToolSpecs(workspaceId, model, sessionId) },
            cancelChildTurn = { sessionId -> turnService.cancelTurn(sessionId) },
        )
    }

    /**
     * Plan execution over the delegation runtime.
     *
     * Shares [subagentRuntime] rather than starting children itself, so an orchestrated child is
     * admitted by exactly the same checks as a one-off delegation.
     */
    private val orchestrationPlugin: OrchestrationPlugin by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OrchestrationPlugin(subagentRuntime)
    }

    /**
     * Background delegation.
     *
     * Shares [subagentRuntime] for admission, so a child that runs unattended is admitted by the
     * same rules as one that blocks its parent. Its run records live in the same SQLite file as
     * the Sessions, which is what makes "the app was killed mid-run" a recoverable state rather
     * than an invisible one.
     */
    private val backgroundSubagents: BackgroundSubagentRuntime by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BackgroundSubagentRuntime(
            runtime = subagentRuntime,
            runs = conversationStore,
            parentMessages = conversationStore.parentAgentInbox,
            onReportQueued = ::onChildReportQueued,
            onPresenceChanged = { childIds ->
                com.cordiact.app.service.ExecutionPresenceHost.replace(
                    this,
                    "subagent",
                    childIds.map { id -> com.cordiact.core.jobs.ExecutionPresence(id, com.cordiact.core.jobs.ExecutionPhase.MODEL, foregroundEligible = true) },
                )
            },
        )
    }

    internal fun closeBackgroundChild(parentSessionId: String, childSessionId: String) =
        backgroundSubagents.closeFromHost(parentSessionId, childSessionId)

    /**
     * A child settled (or spoke). Queue it for the parent and decide whether to wake it.
     *
     * The same notice can be picked up at turn start or at a round boundary of an active turn.
     */
    private fun onChildReportQueued(notice: ChildNotice) {
        val item = asyncTurnInbox.enqueue(
            kind = com.cordiact.core.inbox.InboxItemKind.CHILD_SETTLED,
            sessionId = notice.parentSessionId,
            sourceId = notice.id,
            heading = notice.summary,
            body = notice.body,
        )
        val decision = asyncTurnCoordinator.onEnqueued(item)
        if (decision != com.cordiact.core.inbox.WakeDecision.WOKE) {
            Log.d(TAG, "Child report ${notice.id} queued for ${notice.parentSessionId}: $decision")
        }
        // A settled child is a candidate for leaving memory once the parent is done with it.
        residentSessions.touch(notice.childSessionId)
        residentSessions.reap().forEach { evicted ->
            backgroundSubagents.forget(evicted)
            Log.d(TAG, "Evicted child session $evicted from memory; its transcript stays in the database")
        }
    }

    /**
     * Prepares a compaction summary for [sessionId] while the app is idle.
     *
     * Called from [com.cordiact.app.context.ContextCompactionWorker], never from a turn: producing
     * a summary is the one part of compaction that costs the user wall-clock time.
     */
    fun prepareCompactionCandidate(sessionId: String) {
        val model = when (val result = summaryModelStore.resolve(modelAdapterPlugin.models().map { it.id }.toSet(), com.cordiact.app.model.ConversationModelSelectionStore(this).forSession(sessionId))) {
            is com.cordiact.app.experience.settings.ModelRoleResolution.Resolved -> result.model
            com.cordiact.app.experience.settings.ModelRoleResolution.Disabled -> return
            is com.cordiact.app.experience.settings.ModelRoleResolution.Invalid -> error("Summary model reference invalid: ${result.reason}")
        }
        runCatching { turnService.prepareCompactionCandidate(sessionId, model) }
            .onFailure { Log.e(TAG, "Preparing a compaction candidate for $sessionId failed", it) }
    }

    /**
     * Starts a turn the runtime asked for, not the user.
     *
     * Refuses when no background model is configured rather than picking one: an automatic wake
     * that quietly runs on an unexpected model would be a surprising bill.
     */
    internal val transcriptChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    internal val automaticReviewTranscriptChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)

    private fun wakeSession(sessionId: String): Boolean {
        if (turnService.isTurnActive(sessionId)) {
            Log.d(TAG, "Session $sessionId is already active; report stays queued for in-flight/subsequent round")
            return false
        }
        val model = runCatching {
            com.cordiact.app.memory.ExtractionModelSelectionStore(this).selectedModel()
        }.getOrNull()
        if (model == null) {
            Log.d(TAG, "No background model configured; report for $sessionId stays queued")
            return false
        }
        return runCatching {
            val session = checkNotNull(sessions.getSession(sessionId))
            val projects = conversationCatalog.sessionProjects
            val project = projects.captureTurn(session.workspaceId, sessionId)
            turnService.submitWoken(
                sessionId = sessionId,
                model = model,
                systemContext = project?.modelContext(),
                projectBound = project != null,
                checkProject = { projects.withExpected(session.workspaceId, sessionId, project?.selection) {} },
                projectReceipt = project?.receipt(),
            ) { }
        }.onFailure { Log.e(TAG, "Woken turn for $sessionId failed to start", it) }.isSuccess
    }

    /**
     * The skill catalog for a Workspace, as a system-prompt block.
     *
     * Rebuilt per turn rather than cached for the session: a skill added or removed between
     * turns must take effect immediately, and a stale index would offer the model a file that
     * no longer exists.
     */
    private fun skillIndexFor(workspaceId: String, includeGenerated: Boolean = false): String? = try {
        // Refresh between turns so Workspace file edits affect the next request.
        conversationCatalog.skillPlugin.invalidate(workspaceId)
        val catalog = conversationCatalog.skillPlugin.catalog(workspaceId)
        val visible = if (includeGenerated) catalog else catalog.copy(skills = catalog.skills.filterNot {
            it.origin == com.cordiact.core.skill.SkillOrigin.GENERATED
        })
        val index = skillIndexRenderer.render(visible)
        index.text.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        // A broken catalog must not block the user's message.
        null
    }
    val workspaceFiles: WorkspaceFileService get() = conversationCatalog.fileManager

    internal val modelUsageStore by lazy {
        com.cordiact.app.statistics.AndroidModelUsageStore(this) { sessionId ->
            sessionManagerPlugin.getSession(sessionId)?.workspaceId
        }
    }

    protected open fun conversationStorageProvider(): ConversationStorageProvider =
        ConversationStorageProvider { context, privateRoot ->
            val titles = sessionTitleProvider()
            if (titles == null) AndroidConversationStorageProvider.open(context, privateRoot)
            else com.cordiact.app.conversation.AndroidConversationSessionStore(context, titleProvider = titles)
        }

    protected open fun sessionTitleProvider(): com.cordiact.core.conversation.SessionTitleProvider? = null

    protected open fun workspaceFileBackend(): com.cordiact.core.file.WorkspaceFileBackend =
        com.cordiact.app.file.AndroidWorkspaceFileBackend()

    protected open fun createAutomationRuntime(): AutomationRuntime = AutomationRuntime(this)

    override fun onCreate() {
        super.onCreate()
        if (Process.myUid() != applicationInfo.uid) {
            // Android creates the Application class in every process. The sandbox UID must not
            // initialize the host graph, SQLite helpers, providers, credentials, or plugin registry.
            Log.i(TAG, "Isolated service process: skipping host application initialization")
            return
        }
        pluginLifecycle = AndroidPluginLifecycle(this, BundledConversationPluginCatalog.verifier)
        providerApiKeyStore = AndroidProviderApiKeyStore(this)
        conversationCatalog = BundledConversationPlugins.create(
            this,
            storageProvider = conversationStorageProvider(),
            fileProjection = com.cordiact.app.memory.MemoryFileProjection(workspaceMemory),
            openMemorySettings = { memorySettingsRequest.value = it },
            fileBackend = workspaceFileBackend(),
            // Attachment access is audited in the same tamper-evident log as other security
            // events. The vault is resolved lazily, on the first attachment event.
            attachmentAudit = { event ->
                com.cordiact.core.security.SecurityAuditAttachmentSink(credentialVaultRuntime.database).record(event)
            },
        )
        scheduleConversationStorageCleanup(this)
        remoteDirectory.registerTools(conversationCatalog.toolRegistry)
        automationRuntime = createAutomationRuntime()
        automationRuntime.registerTools(
            conversationCatalog.toolRegistry,
            conversationCatalog.jobRegistry,
            workspaceExists = { id -> conversationCatalog.workspacePlugin.findSessionWorkspace(id) != null },
            projectScope = { workspaceId, sessionId ->
                conversationCatalog.sessionProjects.status(workspaceId, sessionId).takeIf { it.isCurrent }?.let { status ->
                    val selection = requireNotNull(status.selection)
                    val projectRoot = requireNotNull(status.project).relativeRoot
                    val guestRoot = "/workspace/$projectRoot" +
                        selection.cwd.takeUnless { it == "." }?.let { "/$it" }.orEmpty()
                    com.cordiact.app.linux.LinuxProjectScope(
                        selection.selectionId,
                        guestRoot,
                    )
                }
            },
        )
        val capabilitySettings = com.cordiact.app.settings.CapabilitySettingsStore(this)
        val automationReadiness = com.cordiact.app.settings.AutomationReadiness(this, automationRuntime)


        runCatching { conversationCatalog.jobRegistry.reconcileOnStartup() }
            .onFailure { Log.e(TAG, "Job reconciliation failed", it) }
        automationRuntime.linuxWorkspaceCatalog.reconcileOnStartup()
        val executionManager = com.cordiact.app.service.AgentExecutionManager(this, conversationCatalog.jobRegistry)
        executionManager.start()

        conversationStore = conversationCatalog.conversationStore
        workspaceManager = conversationCatalog.workspacePlugin
        val needsRepair = pluginLifecycle.recoverBeforeDispatch()

        if (needsRepair.isNotEmpty()) {
            Log.e(TAG, "Plugin lifecycle recovery remains incomplete; blocked plugin ids: $needsRepair")
        }

        val credentialRuntime = credentialVaultRuntime
        authoredPlugins = AuthoredPluginRuntime(
            // These generated plugins have no services or foreign lifecycle hooks. Keep their
            // commit kernel separate from the interaction kernel, whose stop can cancel turns.
            workspaceFiles, approvalGateway, PluginKernel(), conversationCatalog.toolContributions,
        ) { context ->
            val session = context.sessionId
            val turn = context.authoredPluginTurn
            context.allowsPluginAuthoring && turn != null && turn.isOpen && session != null && session == activeSessionId &&
                workspaceManager.findSessionWorkspace(context.workspaceId) != null &&
                context.securityContext?.let(credentialRuntime::permitsAuthoredPluginChanges) == true &&
                sessions.getSession(session)?.let { it.workspaceId == context.workspaceId &&
                    it.kind == com.cordiact.core.conversation.SessionKind.USER && it.archivedAtMillis == null } == true
        }
        val plugins = conversationCatalog.create(
            stateLookup = object : com.cordiact.core.tool.ToolPluginStateLookup {
                override fun state(pluginId: String): PluginState? {
                    val owner = if (com.cordiact.core.plugin.AuthoredPluginNames.isOwner(pluginId))
                        com.cordiact.core.plugin.AUTHORED_PLUGIN_HOST_ID else pluginId
                    return pluginLifecycle.manager.get(owner)?.state
                }

                override fun scopedState(pluginId: String, workspaceId: String, sessionId: String?): PluginState? =
                    if (pluginId.startsWith("pkg.")) extensionPackages.workspacePackages.scopedOwnerState(pluginId, workspaceId, sessionId)
                    else state(pluginId)
            },
            capabilityGate = object : com.cordiact.core.tool.ToolCapabilityGate {
                override fun grantsAll(workspaceId: String, capabilityIds: Set<String>): Boolean = capabilityIds.isEmpty()
                override fun grantsTool(workspaceId: String, descriptor: com.cordiact.core.tool.ToolDescriptor): Boolean {
                    val required = descriptor.requiredCapabilities
                    if (required.isEmpty()) return true
                    val record = pluginLifecycle.manager.get(descriptor.ownerPluginId) ?: return false
                    if (record.state != PluginState.ENABLED || !record.spec.requestedCapabilities.containsAll(required)) return false
                    // Host runtime delegation is separate from device/connection consent.
                    val hostRuntime = record.origin == com.cordiact.core.plugin.PluginOrigin.BUNDLED_SYSTEM &&
                        record.spec.id in setOf(
                            "core.subagent", "core.subagent-orchestration", "core.subagent-background",
                            "core.cordi-coordinator",
                        )
                    if (hostRuntime) return required.all { it in BundledConversationPluginCatalog.BUNDLED_GRANTED_CAPABILITIES }
                    return pluginLifecycle.store.workspaceConsents(workspaceId, record.spec.id).containsAll(required) &&
                        pluginLifecycle.store.activeConsents(record.spec.id).containsAll(required)
                }
            },
            approvalGateway = approvalGateway,
            mayWriteProject = credentialRuntime::permitsWorkspaceWrite,
            extraPlugins = listOf(credentialRuntime.credentialPlugin, credentialRuntime.auditPlugin),
            autoReview = credentialRuntime::reviewTool,
            reviewHostTask = hostTasks?.let { tasks ->
                { workspaceId, sessionId, limit, submit ->
                    val binding = checkNotNull(tasks.get(workspaceId, sessionId)) { "请先为此会话连接宿主任务。" }
                    val input = com.cordiact.core.development.codeReviewHostTaskInput(workspaceId, tasks.diff(binding), limit)
                    tasks.withCurrent(binding) { submit(input) }
                }
            },
            invalidateSessionResources = { session ->
                authoredPluginForeground.invalidateSession(session.workspaceId, session.id)
                authoredPlugins.invalidateSession(session.workspaceId, session.id)
                hostTasks?.disconnect(session.workspaceId, session.id)
            },
        )
        val toolPreferences = com.cordiact.core.settings.WorkspaceToolPreferences(conversationCatalog.fileManager)
        conversationCatalog.toolManagerPlugin.setWorkspaceVisibilityPolicy { workspaceId, descriptor ->
            toolPreferences.allows(workspaceId, descriptor.id, descriptor.ownerPluginId == "core.search") &&
                workspaceConnections.toolVisible(workspaceId, descriptor.id) &&
                com.cordiact.core.settings.WorkspaceCapabilityPolicy.visible(descriptor.ownerPluginId,
                { capabilitySettings.enabled(workspaceId, it) },
                { id ->
                    when {
                        id == "linux" -> when (descriptor.id) {
                            "linux_status" -> true
                            "linux_workspace_create" -> linuxPlugin.runtime.canInstallRootfs()
                            // Tool Manager also checks visibility after dispatch. Starting a job must not hide its own receipt.
                            "linux_exec", "linux_project_task" ->
                                linuxWorkspaceCatalog.get(workspaceId)?.let(linuxPlugin.runtime::supportsInstalledWorkspace) == true
                            else -> false
                        }
                        id.startsWith("mcp.") -> pluginLifecycle.manager.get("core.$id")?.state == PluginState.ENABLED
                        id == "search" -> true
                        id == "privilege" && automationRuntime.privilegeSettings.read().root && automationRuntime.rootChannel.peekReady() -> true
                        else -> automationReadiness.probe(id).state == com.cordiact.core.settings.ReadinessState.READY
                    }
                })
        }
        modelAdapterPlugin = plugins.filterIsInstance<ModelAdapterPlugin>().single()
        modelAdapterPlugin.setScopedBackendResolver(
            { com.cordiact.app.experience.settings.WorkspaceConnections.isScopedModel(it) }, workspaceConnections::backend,
        )
        credentialRuntime.attachReviewerClient(
            com.cordiact.model.providers.ModelReviewerClient { modelAdapter },
        )
        sessionManagerPlugin = plugins.filterIsInstance<SessionManagerPlugin>().single()
        // Accounting is observational: the store queues the record and resolves the
        // workspace on its own IO worker, so no lookup runs on the model callback thread.
        modelAdapterPlugin.usageObserver = modelUsageStore::enqueue

        turnService = ConversationTurnService(
            sessions = sessionManagerPlugin,
            models = modelAdapterPlugin,
            notices = backgroundSubagents,
            compactionStore = conversationCatalog.conversationStore,
            contextPolicy = contextPolicy,
            inbox = asyncTurnInbox,
            parentMessages = conversationStore.parentAgentInbox,
            summaryModelResolver = { conversation ->
                when (val result = summaryModelStore.resolve(modelAdapterPlugin.models().map { it.id }.toSet(), conversation)) {
                    is com.cordiact.app.experience.settings.ModelRoleResolution.Resolved -> result.model
                    com.cordiact.app.experience.settings.ModelRoleResolution.Disabled -> null
                    is com.cordiact.app.experience.settings.ModelRoleResolution.Invalid -> error("Summary model reference invalid: ${result.reason}")
                }
            },
            sensitivePayloads = credentialRuntime.sensitivePayloads,
            beforeUserTurn = conversationCatalog.packageTurnPolicies::check,
            workspaceGeneration = workspaceDefaults::generationParameters,
            toolDiscovery = { invocation, query, eligible ->
                val activation = ToolActivationContext(invocation.workspaceId, invocation.modelProviderId,
                    invocation.modelId, invocation.sessionId)
                tools.searchCatalog(activation, query) { definition ->
                    val id = definition.descriptor.id
                    id in eligible && definition.registration != null &&
                        invocation.toolRegistrations[id] === definition.registration
                }.map { it.descriptor.id }
            },
        )
        val kernel = conversationCatalog.pluginKernel
        observeConversationTurns(this, kernel)
        // The coordinator remains platform-neutral while Android supplies the durable snapshot
        // adapter. The snapshot is bounded and replaced atomically on every control-plane write.
        cordiCoordinatorPlugin = CordiCoordinatorPlugin(
            InMemoryCordiCoordinator(stateStore = AndroidMissionStateStore(this)),
        )
        registerMissionTools(conversationCatalog.toolRegistry, cordiCoordinatorPlugin)
        val automaticReviewSettings = com.cordiact.app.conversation.WorkspaceAutomaticCodeReviewSettings(conversationStore)
        val automaticReviews = com.cordiact.app.conversation.AutomaticProjectReviewRunner(
            conversationStore.projectPatchOperationStore, automaticReviewSettings, conversationCatalog.sessionProjects, turnService,
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob()),
            notifyTranscript = { synchronized(automaticReviewTranscriptChanges) { automaticReviewTranscriptChanges.value++ } },
            reportError = { Log.e(TAG, "Automatic project review receipt failed", it) },
        )
        // Registered here because the tool list is built from the shared registry, and the
        // delegation tools must be in it before the first turn assembles its specs.
        // Always published: the preview window is a session surface, not an integration.
        registerPreviewTools(conversationCatalog.toolRegistry)
        memoryTools.register(conversationCatalog.toolRegistry)
        com.cordiact.app.image.registerImageGenerationTools(this, conversationCatalog.toolRegistry)
        registerOrchestrationTools(conversationCatalog.toolRegistry, orchestrationPlugin)
        credentialVaultRuntime.registerTools(conversationCatalog.toolRegistry) { workspace, session ->
            isOpenPluginSession(InteractionContext(session, workspace))
        }
        interactionPlugin = conversationCatalog.interactionPlugin
        interactionPlugin.service.attachModelSubmitter(
            WorkbenchTurnSubmitter(this, toolLoops, { toolDispatcher }, ::availableToolSpecs, ::skillIndexFor,
                { workspaceDefaults.reviewMaxPatchBytes(it) }, ::recordTurnGrants, automaticReviewSettings, automaticReviews),
        )
        sandboxManagerPlugin = BundledConversationPluginCatalog.createSandboxManager(applicationInfo.uid)
        val pluginManagerPlugin = object : ManagedPlugin {
            override val spec: PluginSpec = pluginManagerPluginSpec()
        }
        val authoredPluginHost = object : ManagedPlugin {
            override val spec: PluginSpec = com.cordiact.core.plugin.authoredPluginHostSpec()
        }
        com.cordiact.core.plugin.registerAuthoredPluginTool(conversationCatalog.toolRegistry, authoredPlugins, authoredPackagePreviews)
        val loopRuntime = com.cordiact.core.plugin.ContextManagedPlugin(toolLoopPlugin.spec, kernel, object : ContextPlugin {
            override fun start(context: PluginContext) {
                toolLoopPlugin.onEnable()
                context.effect(toolLoopPlugin::onDisable)
                context.provide(TOOL_LOOP_CONTRIBUTIONS, toolLoops)
                toolLoops.register(context, toolLoopPlugin)
            }
        })
        loopRuntime.onRegister()
        val subagentPlugin = SubagentPlugin(kernel, conversationCatalog.toolContributions, subagentRuntime)
        val backgroundSubagentPlugin = BackgroundSubagentPlugin(kernel, conversationCatalog.toolContributions, backgroundSubagents)
        val systemPlugins = plugins + loopRuntime + automationRuntime.plugins() + sandboxManagerPlugin +
            subagentPlugin + orchestrationPlugin + backgroundSubagentPlugin + pluginManagerPlugin +
            cordiCoordinatorPlugin + authoredPluginHost
        extensionPackages.bundledDiagnosticPlugins = systemPlugins.filter { BundledConversationPluginCatalog.verifier.isTrustedBundled(it.spec) }
        systemPlugins.forEach(pluginManagement::registerAndEnableSystemPlugin)
        com.cordiact.app.automation.tasks.registerAutomationTaskTools(
            conversationCatalog.toolRegistry, { automationTasks }, sessions,
        )
        conversationCatalog.manualCompactionExecutor = com.cordiact.interaction.InteractionCommandExecutor { envelope, model, _, onEvent ->
            val result = turnService.compactManually(envelope.context.sessionId, model, envelope.commandInput)
            if (result != null) onEvent(com.cordiact.core.conversation.ModelEvent.ContextCompacted(
                (result.tokensBefore - result.tokensAfter).toLong(), result.summary,
            ))
            com.cordiact.interaction.CommandExecutionResult(
                completed = true,
                message = if (result == null) "当前历史不足以压缩，原始记录未改变" else
                    "上下文压缩已生效：${result.tokensBefore} → ${result.tokensAfter} tokens；原始记录保留",
            )
        }
        com.cordiact.app.automation.tasks.AutomationTaskScheduling.install(this)
        runCatching { conversationCatalog.projectPatches?.recoverInterrupted() }
            .onFailure { Log.e(TAG, "Recovering interrupted project patches failed", it) }
        runCatching { conversationStore.projectPatchOperationStore.recoverInterruptedReviews() }
            .onFailure { Log.e(TAG, "Recovering interrupted automatic reviews failed", it) }
        // Nothing can legitimately be RUNNING at startup, so anything that says it is belongs to
        // the process that died. Recovering here queues a notice so the parent learns a child was
        // interrupted instead of waiting for it forever.
        runCatching {
            conversationStore.parentAgentInbox.recoverInterruptedClaims()
            backgroundSubagents.recoverAbandonedRuns()
        }.onFailure { Log.e(TAG, "Recovering abandoned delegations failed", it) }
        conversationCatalog.pluginManagerService = pluginManagerService()
        // Restore user plugins in the background so slow/offline MCP servers do not block Application.onCreate() or trigger NetworkOnMainThreadException.
        java.util.concurrent.Executors.newSingleThreadExecutor().execute {
            pluginManagement.restoreUserPlugins()
        }
        workspaceManager.initializeDefaultIfEligible()
        val selected = workspaceManager.activeWorkspace()
        val initialSessionId = sessions.listSessions(selected.id).firstOrNull {
            it.kind == com.cordiact.core.conversation.SessionKind.USER && it.archivedAtMillis == null
        }?.id ?: com.cordiact.app.conversation.WorkspaceConversationFactory(this).create(selected.id, "新对话").session.id
        selectForegroundSession(initialSessionId)
        com.cordiact.app.memory.MemoryWorkScheduler(this).installReconciliation()
    }

    /** Select the UI's foreground session only after resolving its workspace. */
    fun selectForegroundSession(sessionId: String) {
        val session = requireNotNull(sessions.getSession(sessionId)) { "Session does not exist" }
        require(workspaceManager.activeWorkspace().id == session.workspaceId) { "Session is outside active workspace" }
        authoredPluginForeground.select(session.workspaceId, sessionId)
        activeSessionId = sessionId
    }

    fun activeSessionWorkspaceId(): String? =
        activeSessionId?.let { id -> sessions.getSession(id)?.workspaceId }

    internal fun isOpenPluginSession(context: InteractionContext): Boolean {
        val session = sessions.getSession(context.sessionId) ?: return false
        return session.id == activeSessionId && session.workspaceId == context.workspaceId &&
            session.kind == com.cordiact.core.conversation.SessionKind.USER && session.archivedAtMillis == null &&
            workspaceManager.findSessionWorkspace(context.workspaceId) != null
    }

    fun hasPluginCapabilityConsent(workspaceId: String, capability: String) =
        pluginManagement.hasPluginCapabilityConsent(workspaceId, capability)

    fun setPluginCapabilityConsent(workspaceId: String, capability: String, enabled: Boolean) =
        pluginManagement.setPluginCapabilityConsent(workspaceId, capability, enabled)

    fun pluginManagerService(): PluginManagerService = pluginManagement.pluginManagerService()

    private companion object {
        const val TAG = "CordiActPluginHost"

        /** The only subtree a memory reference narrows to. */
    }
}
