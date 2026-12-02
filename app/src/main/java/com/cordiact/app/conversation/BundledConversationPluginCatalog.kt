package com.cordiact.app.conversation

import android.content.Context
import com.cordiact.app.skill.AndroidSkillFileSource
import com.cordiact.app.skill.registerSkillTools
import com.cordiact.core.skill.SkillPlugin
import com.cordiact.core.skill.skillPluginSpec
import com.cordiact.app.model.AndroidModelProviderConfigStore
import com.cordiact.app.model.AndroidProviderApiKeyStore
import com.cordiact.core.conversation.ModelAdapterPlugin
import com.cordiact.core.conversation.SessionManagerPlugin
import com.cordiact.core.conversation.modelAdapterPluginSpec
import com.cordiact.model.providers.ApiKeyProvider
import com.cordiact.model.providers.DeepSeekPreset
import com.cordiact.model.providers.ModelProviderConfigStore
import com.cordiact.model.providers.InMemoryModelProviderConfigStore
import com.cordiact.model.providers.ModelProviderRegistryPlugin
import com.cordiact.model.providers.modelProviderRegistryPluginSpec
import com.cordiact.core.conversation.sessionManagerPluginSpec
import com.cordiact.core.plugin.BundledPluginVerifier
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginManagerService
import com.cordiact.core.sandbox.SandboxManagerPlugin
import com.cordiact.core.sandbox.sandboxManagerPluginSpec
import com.cordiact.core.workspace.WorkspaceManagerPlugin
import com.cordiact.core.workspace.WorkspaceManagerService
import com.cordiact.core.workspace.workspaceManagerPluginSpec
import com.cordiact.core.subagent.subagentPluginSpec
import com.cordiact.core.subagent.backgroundSubagentPluginSpec
import com.cordiact.core.plugin.pluginManagerPluginSpec
import com.cordiact.core.subagent.orchestrationPluginSpec
import com.cordiact.core.file.FileManagerPlugin
import com.cordiact.core.file.WorkspaceFileService
import com.cordiact.core.file.fileManagerPluginSpec
import com.cordiact.core.plugin.PluginState
import com.cordiact.app.plugin.registerPluginManagerTools
import com.cordiact.core.tool.InMemoryToolDefinitionRegistry
import com.cordiact.core.tool.ToolDefinitionRegistry
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDefinition
import com.cordiact.core.tool.ToolDescriptor
import com.cordiact.core.tool.ToolInputSchema
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolManagerPlugin
import com.cordiact.core.tool.ToolManagerService
import com.cordiact.core.tool.ToolParameter
import com.cordiact.core.tool.ToolPluginStateLookup
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.tool.ToolValueType
import com.cordiact.core.tool.ToolExecutor
import com.cordiact.core.tool.toolManagerPluginSpec
import com.cordiact.app.attachment.AndroidAttachmentImportService
import com.cordiact.app.attachment.AndroidImageNormalizer
import com.cordiact.core.attachment.LocalAttachmentBlobStore
import com.cordiact.app.file.AndroidWorkspaceFileBackend
import com.cordiact.app.file.registerDevelopmentTools
import com.cordiact.app.file.registerWorkspaceFileTools
import com.cordiact.core.context.SpillStore
import com.cordiact.core.context.StandardSpillStore
import com.cordiact.core.context.registerContextTools
import com.cordiact.core.development.DevelopmentService
import com.cordiact.core.development.GitHubPullRequestReviewSource
import com.cordiact.core.development.PullRequestReviewSource
import com.cordiact.core.jobs.DefaultJobRegistry
import com.cordiact.core.jobs.JobRegistry
import com.cordiact.core.jobs.registerJobTools
import com.cordiact.app.search.AndroidSearchApiKeyStore
import com.cordiact.app.search.AndroidSearchPolicyStore
import com.cordiact.app.search.AndroidSearchProviderSettings
import com.cordiact.app.search.AndroidSearchUsageStore
import com.cordiact.app.search.SearchPlugin
import com.cordiact.app.browser.browserPluginSpec
import com.cordiact.app.display.displayPluginSpec
import com.cordiact.app.privilege.privilegePluginSpec
import com.cordiact.app.screen.screenPluginSpec
import com.cordiact.app.search.registerSearchTools
import com.cordiact.app.search.searchPluginSpec
import com.cordiact.app.search.searchRoute
import com.cordiact.core.search.FETCH_TOOL_ID
import com.cordiact.core.search.SEARCH_TOOL_ID
import com.cordiact.core.search.SearchProviderRegistry
import com.cordiact.core.search.SearchService
import com.cordiact.search.providers.DeepSeekFetchApiProvider
import com.cordiact.search.providers.DeepSeekNativeSearchProvider
import com.cordiact.search.providers.DeepSeekSearchApiProvider
import com.cordiact.search.providers.DeepSeekWebConfig
import com.cordiact.search.providers.DefaultSearchService
import com.cordiact.search.providers.AnthropicNativeSearchProvider
import com.cordiact.search.providers.GeminiNativeSearchProvider
import com.cordiact.search.providers.OpenAiNativeSearchProvider
import com.cordiact.search.providers.BochaConfig
import com.cordiact.search.providers.BochaSearchProvider
import com.cordiact.search.providers.BraveConfig
import com.cordiact.search.providers.BraveSearchProvider
import com.cordiact.search.providers.ExaConfig
import com.cordiact.search.providers.ExaSearchProvider
import com.cordiact.search.providers.SearxngConfig
import com.cordiact.search.providers.SearxngSearchProvider
import com.cordiact.search.providers.TavilyConfig
import com.cordiact.search.providers.TavilySearchProvider
import com.cordiact.search.providers.LocalFetchConfig
import com.cordiact.search.providers.LocalFetchProvider
import com.cordiact.search.providers.NativeSearchOptions
import com.cordiact.app.interaction.AndroidFillValueStore
import com.cordiact.app.interaction.AndroidInteractionDirectory
import com.cordiact.app.interaction.WorkspaceInteractionAuthorization
import com.cordiact.app.plugin.BundledDeclarativePackages
import com.cordiact.core.plugin.extensionPackageSpec
import com.cordiact.interaction.CommandDescriptor
import com.cordiact.interaction.CommandExecutionResult
import com.cordiact.interaction.DeclarativePackagePlugin
import com.cordiact.interaction.InteractionCommandExecutor
import com.cordiact.interaction.InteractionCommandRegistry
import com.cordiact.interaction.InteractionPlugin
import com.cordiact.interaction.InteractionService
import com.cordiact.interaction.INTERACTION_PLUGIN_ID
import com.cordiact.interaction.MutableFillValueStore
import com.cordiact.interaction.InMemoryFillValueStore
import com.cordiact.interaction.MentionType
import com.cordiact.interaction.interactionPluginSpec
import java.io.File

/** Host-owned allowlist for protected built-in plugins. */
object BundledConversationPluginCatalog {
    /**
     * Capabilities this build grants to its own tool adapters.
     *
     * A tool that declares a capability is refused by the tool manager unless the gate admits it,
     * so the list is the only thing standing between a shipped adapter and an invisible tool.
     *
     * Internal rather than private because the gate is installed by
     * [BundledConversationPlugins], which is a separate class.
     */
    internal val BUNDLED_GRANTED_CAPABILITIES = setOf(
        com.cordiact.core.subagent.SUBAGENT_DELEGATE_CAPABILITY,
        com.cordiact.core.subagent.ORCHESTRATION_CAPABILITY,
        com.cordiact.core.subagent.BACKGROUND_CAPABILITY,
        com.cordiact.app.automation.tasks.TASK_CAPABILITY,
        // Automation capabilities are declared here but the tools themselves default to
        // off; the user must enable each tool (and the accessibility service) explicitly.
        com.cordiact.core.automation.AutomationCapabilities.SCREEN_OBSERVE,
        com.cordiact.core.automation.AutomationCapabilities.SCREEN_ACT,
        com.cordiact.core.automation.AutomationCapabilities.BROWSER_CONTROL,
        com.cordiact.core.automation.AutomationCapabilities.PRIV_SHELL,
        com.cordiact.core.automation.AutomationCapabilities.DISPLAY_CONTROL,
        com.cordiact.core.automation.AutomationCapabilities.SSH_EXEC,
        com.cordiact.core.automation.AutomationCapabilities.SSH_SFTP,
        com.cordiact.core.automation.AutomationCapabilities.SSH_TUNNEL,
        com.cordiact.core.automation.AutomationCapabilities.TERMUX_EXEC,
        com.cordiact.core.automation.AutomationCapabilities.TERMUX_SESSION,
        com.cordiact.core.automation.AutomationCapabilities.PRIV_SHELL_ADVANCED,
        com.cordiact.core.automation.AutomationCapabilities.PRIV_ROOT,

    )

    private val trustedSpecs = setOf(
        workspaceManagerPluginSpec(),
        toolManagerPluginSpec(),
        com.cordiact.core.toolloop.toolLoopPluginSpec(),
        fileManagerPluginSpec(),
        skillPluginSpec(),
        modelAdapterPluginSpec(),
        sessionManagerPluginSpec(),
        modelProviderRegistryPluginSpec(),
        sandboxManagerPluginSpec(),
        interactionPluginSpec(),
        searchPluginSpec(),
        com.cordiact.app.search.bundledSearchProviderSpec("tavily"),
        com.cordiact.app.search.bundledSearchProviderSpec("brave"),
        subagentPluginSpec(),
        orchestrationPluginSpec(),
        backgroundSubagentPluginSpec(),
        com.cordiact.app.automation.tasks.automationTasksPluginSpec(),
        pluginManagerPluginSpec(),
        com.cordiact.core.plugin.authoredPluginHostSpec(),
        screenPluginSpec(),
        browserPluginSpec(),
        privilegePluginSpec(),
        displayPluginSpec(),
        com.cordiact.core.security.credentialVaultPluginSpec(),
        com.cordiact.core.security.securityAuditPluginSpec(),
        extensionPackageSpec(BundledDeclarativePackages.manifest),
        com.cordiact.app.experience.tabs.workbenchTabsSpec(),
        com.cordiact.app.experience.builtinToolResultCardsSpec(),
        com.cordiact.app.file.projectJavaScriptPluginSpec(),
    )

    val verifier = BundledPluginVerifier { candidate -> candidate in trustedSpecs }

    fun createSandboxManager(appUid: Int): SandboxManagerPlugin = SandboxManagerPlugin(
        appUid = appUid,
        bundledVerifier = com.cordiact.core.sandbox.BundledPluginVerifier { false },
        capabilityPolicy = com.cordiact.core.sandbox.SandboxCapabilityPolicy { emptySet() },
        sessionRevoker = com.cordiact.core.sandbox.SandboxSessionRevoker {},
    )
}

/** Creates one shared Workspace/session database and injects the same Workspace service into Session Manager. */
class BundledConversationPlugins private constructor(
    val conversationStore: ConversationStorage,
    val workspacePlugin: WorkspaceManagerPlugin,
    val fileManagerPlugin: FileManagerPlugin,
    private val openMemorySettings: ((String) -> Unit)?,
    private val registry: InMemoryToolDefinitionRegistry,
    private val providerConfigStore: ModelProviderConfigStore,
    private val providerCredentialFor: (String) -> ApiKeyProvider,
    private val forgetProviderCredential: (String) -> Unit,
    private val saveProviderCredential: ((String, String) -> Unit)?,
    private val fillValues: MutableFillValueStore,
    private val configuredSearchProviderSettings: AndroidSearchProviderSettings? = null,
    private val configuredSearchApiKeys: AndroidSearchApiKeyStore? = null,
    private val spillStoreDir: File? = null,
    /** Workspace-scoped attachment metadata over private blob storage. */
    val attachmentCatalog: ConversationAttachmentStorage,
    /** Copies picked `content://` items into the attachment store. */
    val attachmentImportService: AndroidAttachmentImportService,
    /** Audit trail for attachment import/read/send decisions. */
    private val attachmentAudit: com.cordiact.core.attachment.AttachmentAuditSink =
        com.cordiact.core.attachment.NoopAttachmentAuditSink,
    private val projectScripts: com.cordiact.core.plugin.PackageScriptRuntime? = null,
    private val projectChangesDirectory: File? = null,
    private val appContext: Context? = null,
) {
    val workspaceManager: WorkspaceManagerService get() = workspacePlugin

    /**
     * Best-effort retention sweep across every Workspace.
     *
     * Each Workspace is independent: a failure in one (for example a locked database) must not stop
     * the sweep for the others. Returns the number of attachments removed.
     */
    fun runAttachmentGc(
        minAgeMillis: Long = com.cordiact.core.attachment.AttachmentGarbageCollector.DEFAULT_MIN_AGE_MILLIS,
    ): Int {
        attachmentCatalog.pruneDeletedSessionDrafts()
        var removed = 0
        val workspaces = runCatching { workspaceManager.list(includeArchived = true) }.getOrDefault(emptyList())
        for (workspace in workspaces) {
            removed += runCatching { attachmentGc.collect(workspace.id, minAgeMillis) }.getOrDefault(0)
        }
        return removed
    }
    val fillValueStore: MutableFillValueStore get() = fillValues
    var manualCompactionExecutor: InteractionCommandExecutor? = null
    var targetTaskExecutor: InteractionCommandExecutor? = null
    lateinit var interactionPlugin: InteractionPlugin
        private set
    lateinit var interactionDirectory: AndroidInteractionDirectory
        private set
    val interactionService: InteractionService get() = interactionPlugin.service
    val fileManager: WorkspaceFileService get() = fileManagerPlugin
    internal val workspaceProjects = com.cordiact.core.development.WorkspaceProjectBindings(
        fileManager, AndroidWorkspaceProjectStore(conversationStore), fileManagerPlugin.projectedDirectory,
    )
    internal val projectImports = com.cordiact.core.development.ProjectImportService(workspaceManager::resolveRoot, workspaceProjects)
    internal val workspaceDevelopment = DevelopmentService(fileManager, fileManagerPlugin.projectedDirectory)
    internal val sessionProjects = com.cordiact.core.development.SessionProjectBindings(
        workspaceProjects, conversationStore.sessionProjectStore, fileManager, workspaceDevelopment,
        sessionFor = conversationStore::get,
        workspaceActive = { workspaceManager.findSessionWorkspace(it) != null },
    )
    lateinit var skillPlugin: SkillPlugin
        private set
    private val planSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private val planningPreferences by lazy {
        appContext?.getSharedPreferences("cordiact.planning-mode", Context.MODE_PRIVATE)
    }
    private fun planningKey(workspace: String, session: String) = "$workspace:$session"
    internal fun isPlanning(workspace: String, session: String): Boolean {
        val key = workspace to session
        if (key in planSessions) return true
        val persisted = planningPreferences?.getBoolean(planningKey(workspace, session), false) == true
        if (persisted) planSessions.add(key)
        return persisted
    }
    internal fun setPlanning(workspace: String, session: String, enabled: Boolean) {
        val key = workspace to session
        if (enabled) planSessions.add(key) else planSessions.remove(key)
        planningPreferences?.edit()?.putBoolean(planningKey(workspace, session), enabled)?.commit()
    }

    lateinit var toolManagerPlugin: ToolManagerPlugin
        private set
    val toolManagerService: ToolManagerService get() = toolManagerPlugin
    lateinit var searchPlugin: SearchPlugin
        private set
    val searchService: SearchService get() = searchPlugin.service
    lateinit var searchPolicyStore: AndroidSearchPolicyStore
        private set
    lateinit var searchUsageStore: AndroidSearchUsageStore
        private set
    var searchRegistry: SearchProviderRegistry? = null
        private set

    /**
     * Set by the app host once the lifecycle manager exists.
     *
     * Null in unit tests and in any composition without a lifecycle manager, in which case the
     * plugin_manager tool is simply not offered.
     */
    var pluginManagerService: PluginManagerService? = null
        set(value) {
            field = value
            value?.let { service ->
                registerPluginManagerTools(registry, service, ::declareWorkspaceMcp)
            }
        }

    private fun declareWorkspaceMcp(context: ToolInvocationContext, name: String, endpoint: String) {
        val declarations = com.cordiact.core.settings.WorkspaceDeclarations(fileManager)
        val kind = com.cordiact.core.settings.WorkspaceDeclarations.Kind.MCP
        val workspace = context.workspaceId
        val snapshot = declarations.read(workspace, kind)
        declarations.add(workspace, kind, snapshot.revision, "draft-${java.util.UUID.randomUUID()}", name.trim(), endpoint.trim(), "STREAMABLE_HTTP")
    }

    val searchApiKeyStore: AndroidSearchApiKeyStore? get() = configuredSearchApiKeys
    fun hasSearchApiKey(providerId: String): Boolean = if (providerId.startsWith("deepseek")) {
        configuredSearchApiKeys?.has("deepseek") == true || !providerCredentialFor("deepseek").apiKey().isNullOrBlank()
    } else configuredSearchApiKeys?.has(providerId) == true
    val searchProviderSettings: AndroidSearchProviderSettings? get() = configuredSearchProviderSettings
    lateinit var modelProviderRegistryPlugin: ModelProviderRegistryPlugin

    /** Reference-aware retention for attachments that no message and no draft use. */
    lateinit var attachmentGc: com.cordiact.core.attachment.AttachmentGarbageCollector
        private set

    /**
     * The registry user-installed plugins publish into.
     *
     * Same instance the bundled tools use, so a model sees one flat tool list regardless of
     * where a tool came from.
     */
    val toolRegistry: ToolDefinitionRegistry get() = registry

    /** Shared trusted-code runtime; durable lifecycle and approval remain authoritative. */
    internal val workbenchTabs = com.cordiact.interaction.TrustedWorkbenchTabs<com.cordiact.app.experience.tabs.TabContributor>()
    internal val clientComponentSlots = com.cordiact.app.experience.ClientComponentSlots()
    internal val toolResultCards = com.cordiact.app.experience.builtinToolResultDirectory()
    internal val packageAgentContributions = com.cordiact.core.plugin.PackageAgentContributions()
    internal val packageToolPolicies = com.cordiact.core.plugin.PackageToolPolicies()
    internal val packageTurnPolicies = com.cordiact.core.plugin.PackageTurnPolicies()
    internal val packageModelContributions = com.cordiact.core.plugin.PackageModelContributions()
    internal val packageWorkflows by lazy {
        com.cordiact.core.plugin.PackageWorkflows(jobRegistry, java.util.concurrent.Executors.newFixedThreadPool(2) { task ->
            Thread(task, "cordiact-plugin-workflow").apply { isDaemon = true }
        })
    }
    val pluginKernel = com.cordiact.core.plugin.PluginKernel {
        workbenchTabs.refresh()
        clientComponentSlots.refresh()
        toolResultCards.refresh()
        packageAgentContributions.refreshSessionPresets()
    }
    val toolContributions = com.cordiact.core.plugin.PluginToolContributions(registry)

    internal val workspaceClientContributions by lazy {
        com.cordiact.interaction.WorkspaceClientContributions(interactionPlugin.commandRegistry, publishComponent = { context, component, admitted ->
            val slot = when (component.description.slot) {
                com.cordiact.core.plugin.ExtensionPackageComponentSlot.SESSION_TOOLBAR -> com.cordiact.app.experience.ClientComponentSlot.SESSION_TOOLBAR
                com.cordiact.core.plugin.ExtensionPackageComponentSlot.COMPOSER_ACCESSORIES -> com.cordiact.app.experience.ClientComponentSlot.COMPOSER_ACCESSORIES
                com.cordiact.core.plugin.ExtensionPackageComponentSlot.WORKSPACE_SIDEBAR -> com.cordiact.app.experience.ClientComponentSlot.WORKSPACE_SIDEBAR
                com.cordiact.core.plugin.ExtensionPackageComponentSlot.SESSION_INSPECTOR -> com.cordiact.app.experience.ClientComponentSlot.SESSION_INSPECTOR
            }
            clientComponentSlots.register(context, slot, context.id.pluginId, com.cordiact.app.experience.PackageSlotComponent(component), admitted = admitted)
        }) { context, panel, admitted ->
            val tab = com.cordiact.app.experience.tabs.DeclarativeWorkbenchTab(context.id.pluginId, panel)
            workbenchTabs.register(context, tab.id, tab, order = Int.MAX_VALUE, admitted = admitted)
        }
    }

    internal fun workspacePackageRuntime(
        scriptRuntime: com.cordiact.core.plugin.PackageScriptRuntime? = null,
        retireModelProvider: (com.cordiact.core.plugin.PackageModelContributions.Offer) -> Unit = {},
    ) = com.cordiact.core.plugin.WorkspacePackageRuntime(
        admissionChanged = {
            workspaceClientContributions.refreshAdmission()
            workbenchTabs.refresh()
            clientComponentSlots.refresh()
            packageModelContributions.refresh()
            packageAgentContributions.retireUnavailableSessionPresets()
        },
    ) { record, admitted ->
        val presetPublication = record.takeUnless { it.manifest.agent?.presets.isNullOrEmpty() }
            ?.let(sessionPackagePresets::openPublication)
        DeclarativePackagePlugin(
            manifest = record.manifest,
            kernel = pluginKernel,
            tools = toolContributions,
            commands = interactionPlugin.commandContributions,
            grantedCapabilities = record.grantedCapabilities,
            workspaceId = record.workspaceId,
            clientContributions = workspaceClientContributions,
            admitted = admitted,
            scriptRuntime = scriptRuntime,
            agentContributions = packageAgentContributions,
            toolPolicies = packageToolPolicies,
            turnPolicies = packageTurnPolicies,
            searchContributions = searchRegistry?.let { com.cordiact.core.plugin.PackageSearchContributions(it) },
            modelContributions = packageModelContributions,
            retireModelProvider = retireModelProvider,
            readSettings = { packageSettings.read(record) },
            sessionPresetPublicationId = presetPublication,
            retireSessionPresetPublication = {
                if (presetPublication != null) sessionPackagePresets.retirePublication(record, presetPublication)
            },
            workflows = if (record.manifest.workflows.isNotEmpty()) packageWorkflows else null,
        )
    }

    internal val sessionPackagePresets = AndroidSessionPackagePresets(conversationStore)
    internal val packageSettings = com.cordiact.app.plugin.AndroidPackageSettings(conversationStore)

    val spillStore: SpillStore by lazy {
        StandardSpillStore(spillStoreDir ?: File(System.getProperty("java.io.tmpdir"), "cordiact-spills"))
    }

    val jobRegistry: JobRegistry by lazy {
        DefaultJobRegistry(spillStore = spillStore, jobStore = conversationStore)
    }
    internal var projectPatches: com.cordiact.core.development.ProjectPatchService? = null
        private set
    internal var projectChangeSets: com.cordiact.core.development.ProjectChangeSets? = null
        private set

    fun create(
        approvalGateway: com.cordiact.core.action.ApprovalGateway? = null,
        autoReview: ((com.cordiact.core.security.SecurityContext, String, com.cordiact.core.security.ToolEffectClass, ToolArguments, () -> ToolResult) -> ToolResult)? = null,
        stateLookup: ToolPluginStateLookup,
        extraPlugins: List<ManagedPlugin> = emptyList(),
        capabilityGate: com.cordiact.core.tool.ToolCapabilityGate = com.cordiact.core.tool.ToolCapabilityGate { _, required -> required.isEmpty() },
        invalidateSessionResources: (com.cordiact.core.conversation.ConversationSession) -> Unit = {},
        mayWriteProject: (com.cordiact.core.security.SecurityContext) -> Boolean = { false },
        pullRequestReviews: PullRequestReviewSource = GitHubPullRequestReviewSource(),
        reviewHostTask: ((String, String, Int, (com.cordiact.core.development.CodeReviewInput) -> com.cordiact.core.conversation.ModelCall) ->
            com.cordiact.core.conversation.ModelCall)? = null,
    ): List<ManagedPlugin> {
        registerContextTools(registry, spillStore)
        registerJobTools(registry, jobRegistry)
        registerWorkspaceFileTools(registry, fileManager, sessionProjects)
        registerDevelopmentTools(registry, workspaceDevelopment, sessionProjects)
        fun isUserSession(activation: com.cordiact.core.tool.ToolActivationContext): Boolean {
            val session = activation.sessionId?.let(conversationStore::get) ?: return false
            return session.workspaceId == activation.workspaceId && session.kind == com.cordiact.core.conversation.SessionKind.USER &&
                session.archivedAtMillis == null
        }
        val projectVisible: (com.cordiact.core.tool.ToolActivationContext) -> Boolean = { activation ->
            isUserSession(activation) && activation.sessionId?.let(conversationStore.sessionProjectStore::selection) != null
        }
        if (approvalGateway != null) {
            val patches = com.cordiact.core.development.ProjectPatchService(fileManager, workspaceProjects,
                sessionProjects, conversationStore.projectPatchOperationStore, approvalGateway)
            projectPatches = patches
            projectChangesDirectory?.let { directory ->
                val changes = com.cordiact.core.development.ProjectChangeSets(
                    fileManager, workspaceProjects, sessionProjects,
                    com.cordiact.core.development.ProjectChangeJournal(directory), approvalGateway,
                )
                projectChangeSets = changes
                com.cordiact.app.file.registerProjectChangeSetTools(registry, changes, projectVisible, mayWriteProject)
            }
            com.cordiact.app.file.registerProjectPatchTools(registry, patches,
                projectVisible = projectVisible,
                statusVisible = { activation -> isUserSession(activation) && activation.sessionId?.let { sessionId ->
                    conversationStore.sessionProjectStore.selection(sessionId) != null ||
                        patches.recent(activation.workspaceId, sessionId, limit = 1).isNotEmpty()
                } == true },
                mayWrite = mayWriteProject,
            )
        }
        val projectJavaScriptPlugin = projectScripts?.let { scripts ->
            com.cordiact.app.file.ProjectJavaScriptPlugin(
                registry,
                com.cordiact.core.development.ProjectJavaScriptVerification(fileManager, workspaceProjects, sessionProjects),
                scripts,
                projectChangeSets,
                projectVisible,
            )
        }
        skillPlugin = SkillPlugin(AndroidSkillFileSource(fileManager), packageSkills = packageAgentContributions::skills)
        registerSkillTools(registry, skillPlugin)
        val classifier = com.cordiact.app.security.BuiltInToolEffectClassifier()
        toolManagerPlugin = ToolManagerPlugin(
            registry = registry,
            preferences = conversationStore,
            workspaces = workspaceManager,
            pluginStates = stateLookup,
            capabilities = capabilityGate,
            executionPolicy = com.cordiact.core.tool.ToolExecutionAuthorizationPolicy(approvalGateway),
            autoReview = autoReview,
            toolPreflight = packageToolPolicies::preflight,
            catalogPolicy = com.cordiact.core.settings.WorkspaceDefaults(fileManager)::toolCatalogPolicy,
            sessionWorkspace = { id -> conversationStore.get(id)?.takeIf { it.archivedAtMillis == null }?.workspaceId },
            accessPolicy = com.cordiact.core.security.EnvelopeToolAccessPolicy(classifier),
            sessionToolAdmission = { workspace, session, definition ->
                session == null || !isPlanning(workspace, session) ||
                    classifier.classify(definition.descriptor.id, definition.descriptor.ownerPluginId) ==
                    com.cordiact.core.security.ToolEffectClass.BOUNDED_WORKSPACE_READ
            },
        )

        val searchPolicies = AndroidSearchPolicyStore(conversationStore, com.cordiact.core.settings.WorkspaceToolPreferences(fileManagerPlugin))
        val searchUsage = AndroidSearchUsageStore(conversationStore)
        val providerSettings = configuredSearchProviderSettings
        val searchKeys = configuredSearchApiKeys
        fun key(providerId: String): () -> String? = {
            when (providerId) {
                // The bundled DeepSeek route reuses the model key so one credential covers both.
                "deepseek" -> searchKeys?.get(providerId) ?: providerCredentialFor(providerId).apiKey()
                else -> searchKeys?.get(providerId)
            }
        }
        val deepSeekWeb = DeepSeekWebConfig(
            baseUrl = providerSettings?.baseUrl("deepseek") ?: "https://api.deepseek.com/v1/tools",
            apiKey = key("deepseek"),
        )
        val tavilyConfig = TavilyConfig(
            baseUrl = providerSettings?.baseUrl("tavily") ?: "https://api.tavily.com",
            apiKey = key("tavily"),
            searchDepth = providerSettings?.searchDepth() ?: "basic",
            includeAnswer = providerSettings?.includeAnswer() ?: true,
        )
        val braveConfig = BraveConfig(
            baseUrl = providerSettings?.baseUrl("brave") ?: "https://api.search.brave.com/res/v1/web/search",
            apiKey = key("brave"),
            country = providerSettings?.braveCountry(),
        )
        val exaConfig = ExaConfig(
            baseUrl = providerSettings?.baseUrl("exa") ?: "https://api.exa.ai",
            apiKey = key("exa"),
            type = providerSettings?.exaType() ?: "auto",
            includeContents = providerSettings?.exaContents() ?: true,
        )
        val bochaConfig = BochaConfig(
            baseUrl = providerSettings?.baseUrl("bocha") ?: "https://api.bochaai.com/v1/web-search",
            apiKey = key("bocha"),
            freshness = providerSettings?.bochaFreshness() ?: "noLimit",
        )
        val searxngConfig = SearxngConfig(
            baseUrl = providerSettings?.baseUrl("searxng") ?: "",
            engines = providerSettings?.searxngEngines(),
        )
        // Read once per call so a settings change applies without re-registering providers.
        val nativeOptions: () -> NativeSearchOptions = { providerSettings?.nativeOptions() ?: NativeSearchOptions.DEFAULT }
        val searchProviders = SearchProviderRegistry().apply {
            registerSearch(DeepSeekSearchApiProvider(deepSeekWeb))
            registerFetch(DeepSeekFetchApiProvider(deepSeekWeb))
            registerSearch(
                DeepSeekNativeSearchProvider(
                    apiKey = key("deepseek"),
                    // The route's model id wins; this fallback is only for a pinned route-less call.
                    model = { null as String? },
                    options = nativeOptions,
                ),
            )
            // Native providers for the other routes: same auxiliary-call shape, different protocol.
            registerSearch(AnthropicNativeSearchProvider(apiKey = key("anthropic-native"), options = nativeOptions))
            registerSearch(OpenAiNativeSearchProvider(apiKey = key("openai-native"), options = nativeOptions))
            registerSearch(GeminiNativeSearchProvider(apiKey = key("gemini-native"), options = nativeOptions))
            registerSearch(com.cordiact.search.providers.DynamicSearchProvider { ExaSearchProvider(exaConfig.copy(baseUrl = providerSettings?.baseUrl("exa") ?: exaConfig.baseUrl)) })
            registerSearch(com.cordiact.search.providers.DynamicSearchProvider { BochaSearchProvider(bochaConfig.copy(baseUrl = providerSettings?.baseUrl("bocha") ?: bochaConfig.baseUrl)) })
            registerSearch(com.cordiact.search.providers.DynamicSearchProvider { SearxngSearchProvider(searxngConfig.copy(baseUrl = providerSettings?.baseUrl("searxng") ?: searxngConfig.baseUrl)) })
            // Off unless enabled: a device-side fetch is an opt-in network capability, and
            // leaving it off keeps fetch-provider auto-selection unambiguous.
            registerFetch(
                LocalFetchProvider(
                    LocalFetchConfig(enabled = { providerSettings?.localFetchEnabled() == true }),
                ),
            )
        }
        val tavilySearch = com.cordiact.app.search.BundledSearchProviderPlugin(
            com.cordiact.app.search.bundledSearchProviderSpec("tavily"), pluginKernel, searchProviders,
            com.cordiact.search.providers.DynamicSearchProvider {
                TavilySearchProvider(tavilyConfig.copy(baseUrl = providerSettings?.baseUrl("tavily") ?: tavilyConfig.baseUrl))
            },
        )
        val braveSearch = com.cordiact.app.search.BundledSearchProviderPlugin(
            com.cordiact.app.search.bundledSearchProviderSpec("brave"), pluginKernel, searchProviders,
            com.cordiact.search.providers.DynamicSearchProvider {
                BraveSearchProvider(braveConfig.copy(baseUrl = providerSettings?.baseUrl("brave") ?: braveConfig.baseUrl))
            },
        )
        val searchService = DefaultSearchService(
            registry = searchProviders,
            policies = searchPolicies,
            usage = searchUsage,
            maxQueries = 4,
            maxResults = 8,
            summaryMaxChars = 800,
            searchTimeoutMs = 30_000,
            fetchTimeoutMs = 30_000,
        )
        searchPolicyStore = searchPolicies
        searchUsageStore = searchUsage
        searchRegistry = searchProviders
        searchPlugin = SearchPlugin(searchService, pluginKernel)
        registerSearchTools(registry, searchService, spillStore)
        registry.registerVisibility(SEARCH_TOOL_ID) { context ->
            searchService.shouldExposeSearch(context.workspaceId, context.searchRoute())
        }
        registry.registerVisibility(FETCH_TOOL_ID) { context ->
            searchService.shouldExposeFetch(context.workspaceId, context.searchRoute())
        }

        // The plugin manager tool is registered with the other tools but wired in the app host,
        // because only the host owns the lifecycle manager and the plugin factories.
        pluginManagerService?.let { service ->
            registerPluginManagerTools(registry, service, ::declareWorkspaceMcp)
        }

        attachmentGc = com.cordiact.core.attachment.AttachmentGarbageCollector(
            catalog = attachmentCatalog,
            references = attachmentCatalog,
            audit = attachmentAudit,
        )
        val modelAdapter = ModelAdapterPlugin(pluginKernel)
        modelProviderRegistryPlugin = ModelProviderRegistryPlugin(
            modelAdapter,
            providerCredentialFor,
            providerConfigStore,
            forgetProviderCredential,
            attachmentReader = attachmentCatalog,
            attachmentPolicy = attachmentImportService.attachmentPolicy,
            attachmentAudit = attachmentAudit,
            saveCredential = saveProviderCredential,
            promptCacheResources = providerConfigStore as? com.cordiact.model.providers.PromptCacheResourceStore,
        )
        val sessionManager = SessionManagerPlugin(conversationStore, workspaceManager,
            invalidateSessionResources = invalidateSessionResources)
        val commandRegistry = InteractionCommandRegistry { context ->
            val session = sessionManager.getSession(context.sessionId)
            session != null && session.workspaceId == context.workspaceId &&
                session.kind == com.cordiact.core.conversation.SessionKind.USER && session.archivedAtMillis == null &&
                workspaceManager.findSessionWorkspace(context.workspaceId) != null
        }
        interactionDirectory = AndroidInteractionDirectory(workspaceManager, fileManager, sessionManager)
        val interactionAuthorization = WorkspaceInteractionAuthorization(
            sessions = sessionManager,
            workspaces = workspaceManager,
            directory = interactionDirectory,
            commands = commandRegistry,
        )
        val interactionService = InteractionService(
            commands = commandRegistry,
            mentions = interactionDirectory,
            fills = fillValues,
            authorization = interactionAuthorization,
        )
        val builtInCommands = listOf(
            CommandDescriptor(
                id = "core.interaction.target",
                name = "目标",
                ownerPluginId = INTERACTION_PLUGIN_ID,
                allowedMentionTypes = MentionType.entries.toSet(),
                requiredCapabilities = setOf("interaction.execute"),
                requiresMention = false,
                executor = InteractionCommandExecutor { envelope, modelId, submitter, onEvent ->
                    requireNotNull(targetTaskExecutor) { "自动化任务执行器尚未就绪" }
                        .execute(envelope, modelId, submitter, onEvent)
                },
            ),
            CommandDescriptor(
                id = "core.interaction.compact",
                name = "compact",
                ownerPluginId = INTERACTION_PLUGIN_ID,
                aliases = setOf("压缩"),
                allowedMentionTypes = emptySet(),
                requiredCapabilities = setOf("interaction.execute"),
                requiresMention = false,
                allowsEmptyBody = true,
                executor = InteractionCommandExecutor { envelope, modelId, submitter, onEvent ->
                    require(envelope.attachments.isEmpty()) { "压缩指令不接受附件" }
                    requireNotNull(manualCompactionExecutor) { "上下文压缩尚未就绪" }
                        .execute(envelope, modelId, submitter, onEvent)
                },
            ),
            codeReviewCommand(fileManager, fileManagerPlugin.projectedDirectory, workspaceProjects, sessionProjects, pullRequestReviews,
                projectImports::reviewChanges, reviewHostTask),
        )
        val memoryCommand = openMemorySettings?.let { showMemorySettings ->
            CommandDescriptor(
                id = "core.interaction.memories", name = "memories", aliases = setOf("记忆"),
                ownerPluginId = INTERACTION_PLUGIN_ID, allowedMentionTypes = emptySet(),
                requiredCapabilities = setOf("interaction.execute"), requiresMention = false, allowsEmptyBody = true,
                executor = InteractionCommandExecutor { envelope, _, _, _ ->
                    require(envelope.commandInput.isBlank() && envelope.attachments.isEmpty())
                    showMemorySettings(envelope.context.sessionId)
                    com.cordiact.interaction.CommandExecutionResult(completed = true)
                },
            )
        }
        interactionPlugin = InteractionPlugin(interactionService, commandRegistry, pluginKernel, builtInCommands + listOfNotNull(memoryCommand))
        val bundledDeclarativePackage = DeclarativePackagePlugin(
            manifest = BundledDeclarativePackages.manifest,
            kernel = pluginKernel,
            tools = toolContributions,
            commands = interactionPlugin.commandContributions,
            grantedCapabilities = BundledDeclarativePackages.manifest.capabilities,
        )
        return listOf(
            workspacePlugin,
            fileManagerPlugin,
            skillPlugin,
            toolManagerPlugin,
            searchPlugin,
            tavilySearch,
            braveSearch,
            modelAdapter,
            sessionManager,
            modelProviderRegistryPlugin,
            interactionPlugin,
            bundledDeclarativePackage,
            com.cordiact.app.experience.tabs.BuiltinWorkbenchTabs(pluginKernel, workbenchTabs, clientComponentSlots),
            com.cordiact.app.experience.BuiltinToolResultCards(pluginKernel, toolResultCards),
        ) + listOfNotNull(projectJavaScriptPlugin) + extraPlugins
    }

    companion object {
        fun create(
            context: Context,
            attachmentAudit: com.cordiact.core.attachment.AttachmentAuditSink =
                com.cordiact.core.attachment.NoopAttachmentAuditSink,
            storageProvider: ConversationStorageProvider = AndroidConversationStorageProvider,
            fileBackend: com.cordiact.core.file.WorkspaceFileBackend = AndroidWorkspaceFileBackend(),
            fileProjection: com.cordiact.core.file.WorkspaceFileProjection? = null,
            openMemorySettings: ((String) -> Unit)? = null,
        ): BundledConversationPlugins {
            val privateRoot = File(context.noBackupFilesDir, "cordiact")
            val store = storageProvider.open(context, privateRoot)
            val providerKeys = AndroidProviderApiKeyStore(context)
            val providerConfigs = AndroidModelProviderConfigStore(context)
            // Preserve an existing installation; a fresh install has no phantom model provider.
            if (com.cordiact.app.security.AndroidSystemCredentials.get(context).has("model", "deepseek") &&
                providerConfigs.load().none { it.providerId == "deepseek" }) {
                providerConfigs.save(DeepSeekPreset.config())
            }
            return create(
                store,
                privateRoot,
                providerConfigs,
                providerKeys::provider,
                providerKeys::clear,
                AndroidFillValueStore(context),
                AndroidSearchProviderSettings(context),
                AndroidSearchApiKeyStore(context),
                attachmentAudit = attachmentAudit,
                context = context,
                saveProviderCredential = providerKeys::set,
                fileBackend = fileBackend,
                fileProjection = fileProjection,
                openMemorySettings = openMemorySettings,
            )
        }

        fun create(
            store: ConversationStorage,
            privateRoot: File,
            providerConfigStore: ModelProviderConfigStore = InMemoryModelProviderConfigStore(),
            providerCredentialFor: ((String) -> ApiKeyProvider)? = null,
            forgetProviderCredential: (String) -> Unit = {},
            fillValues: MutableFillValueStore = InMemoryFillValueStore(),
            searchProviderSettings: AndroidSearchProviderSettings? = null,
            searchApiKeys: AndroidSearchApiKeyStore? = null,
            spillStoreDir: File? = File(privateRoot, "spills"),
            attachmentAudit: com.cordiact.core.attachment.AttachmentAuditSink =
                com.cordiact.core.attachment.NoopAttachmentAuditSink,
            context: android.content.Context? = null,
            saveProviderCredential: ((String, String) -> Unit)? = null,
            fileBackend: com.cordiact.core.file.WorkspaceFileBackend = AndroidWorkspaceFileBackend(),
            fileProjection: com.cordiact.core.file.WorkspaceFileProjection? = null,
            openMemorySettings: ((String) -> Unit)? = null,
        ): BundledConversationPlugins {
            val workspace = WorkspaceManagerPlugin(store, privateRoot)
            val fileManager = FileManagerPlugin(workspace, fileBackend, fileProjection)
            val attachmentBlobs = LocalAttachmentBlobStore(File(privateRoot, "attachments"))
            val attachmentCatalog = store.attachments(attachmentBlobs, attachmentAudit)
            val attachmentImportService = AndroidAttachmentImportService(
                context = context,
                blobs = attachmentBlobs,
                catalog = attachmentCatalog,
                audit = attachmentAudit,
                imageNormalizer = AndroidImageNormalizer(),
                attachmentPolicy = context?.let { com.cordiact.app.settings.AttachmentSettingsStore(it) },
            )
            return BundledConversationPlugins(
                store,
                workspace,
                fileManager,
                openMemorySettings,
                InMemoryToolDefinitionRegistry(),
                providerConfigStore,
                providerCredentialFor ?: { ApiKeyProvider { null } },
                forgetProviderCredential,
                saveProviderCredential,
                fillValues,
                searchProviderSettings,
                searchApiKeys,
                spillStoreDir,
                attachmentCatalog,
                attachmentImportService,
                attachmentAudit,
                context?.let { com.cordiact.app.sandbox.AndroidPackageScriptRuntime(it, allowLegacyProjectWorker = true) },
                File(privateRoot, "project-changes"),
                context,
            )
        }
    }
}
