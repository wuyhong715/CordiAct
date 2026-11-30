package com.cordiact.interaction

import com.cordiact.core.conversation.GenerationParameters
import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginTarget
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

const val INTERACTION_PLUGIN_ID = "core.interaction"
const val INTERACTION_PLUGIN_VERSION = "0.1.0"

fun interactionPluginSpec() = PluginSpec(
    id = INTERACTION_PLUGIN_ID,
    version = INTERACTION_PLUGIN_VERSION,
    target = PluginTarget.ANDROID_NATIVE,
    dependencies = setOf(
        "core.workspace-manager",
        "core.file-manager",
        "core.tool-manager",
        "core.model-adapter",
        "core.session-manager",
    ),
)

enum class MentionType {
    AGENT, WORKSPACE, PROJECT, FOLDER, FILE, SKILL, MCP, PLUGIN, OTHER,

    /**
     * A Workspace's memory subtree.
     *
     * A separate type from [FILE] on purpose: memory is data that may be stale and is injected
     * as such, whereas a file is addressed individually. Collapsing the two would let a
     * cross-Workspace memory grant be satisfied by any file.
     */
    MEMORY,
}
enum class InteractionTokenKind { COMMAND, MENTION, PRONOUN, FILL }
enum class TokenStatus { VALID, INVALID, INCOMPLETE, CONFIRMATION_REQUIRED }

/** Context is captured from the active persisted Session, never inferred from message text. */
data class InteractionContext(val sessionId: String, val workspaceId: String) {
    init {
        require(sessionId.isNotBlank())
        require(workspaceId.isNotBlank())
    }
}

data class MentionDescriptor(
    val id: String,
    val type: MentionType,
    val label: String,
    val workspaceId: String,
    val parentId: String? = null,
    val relativePath: String? = null,
    /**
     * The subtree this reference authorizes, as a Workspace-relative prefix.
     *
     * Null means the whole Workspace (`@workspace`); `"memory/"` means only memory
     * (`@workspace：记忆`). The grant is the reference path itself rather than a separate
     * capability flag, so what the user picked and what they authorized cannot drift apart.
     */
    val authorizedPrefix: String? = null,
    val requiredCapabilities: Set<String> = emptySet(),
) {
    init {
        require(id.isNotBlank() && label.isNotBlank() && workspaceId.isNotBlank())
        require(authorizedPrefix == null || !authorizedPrefix.startsWith("/")) {
            "Authorized prefix must be Workspace-relative: $authorizedPrefix"
        }
    }

    /** True when [path] falls inside this reference's granted subtree. */
    fun authorizes(path: String): Boolean {
        val prefix = authorizedPrefix ?: return true
        return path.startsWith(prefix) || path == prefix.trimEnd('/')
    }
}

/** Implementations must return only entities visible in this persisted Workspace. */
interface MentionDirectory {
    fun children(context: InteractionContext, parentId: String? = null): List<MentionDescriptor>
    fun find(context: InteractionContext, id: String): MentionDescriptor?
}

data class MentionReference(
    val entities: List<MentionDescriptor>,
    val start: Int,
    val endExclusive: Int,
) {
    init {
        require(entities.isNotEmpty())
        require(endExclusive > start)
        require(entities.size <= 2)
    }

    val leaf: MentionDescriptor get() = entities.last()
}

data class InteractionToken(
    val kind: InteractionTokenKind,
    val start: Int,
    val endExclusive: Int,
    val status: TokenStatus,
    val value: String? = null,
)

data class InteractionDiagnostic(
    val code: String,
    val message: String,
    val start: Int,
    val endExclusive: Int,
)

data class CommandDescriptor(
    val id: String,
    val name: String,
    val ownerPluginId: String,
    val aliases: Set<String> = emptySet(),
    val allowedMentionTypes: Set<MentionType> = emptySet(),
    val requiredCapabilities: Set<String> = emptySet(),
    val requiresMention: Boolean = false,
    val allowsEmptyBody: Boolean = false,
    val executor: InteractionCommandExecutor,
) {
    init {
        require(id.isNotBlank() && name.isNotBlank() && ownerPluginId.isNotBlank())
        require((aliases + name).all { it.isNotBlank() && !it.startsWith('/') })
    }
}

fun interface InteractionCommandExecutor {
    fun execute(
        envelope: InteractionEnvelope,
        modelId: ModelId,
        submitter: InteractionModelSubmitter,
        onEvent: (ModelEvent) -> Unit,
    ): CommandExecutionResult
}

data class CommandExecutionResult(
    val completed: Boolean,
    val message: String? = null,
    val modelCall: ModelCall? = null,
    /** The service already forwarded a model terminal event, so the UI must not synthesize one. */
    val modelTerminalEvent: Boolean = false,
)

enum class InteractionTaskState { RUNNING, COMPLETED, FAILED, CANCELLED }

data class InteractionTask(
    val id: String,
    val commandId: String,
    val sessionId: String,
    val workspaceId: String,
    val startedAtMillis: Long,
    val state: InteractionTaskState,
    val message: String? = null,
)

interface InteractionTaskTracker {
    fun start(command: CommandDescriptor, context: InteractionContext): InteractionTask
    fun finish(taskId: String, state: InteractionTaskState, message: String? = null)
    fun cancel(taskId: String)
    fun active(): List<InteractionTask>
}

class InMemoryInteractionTaskTracker(
    private val clockMillis: () -> Long = System::currentTimeMillis,
) : InteractionTaskTracker {
    private val tasks = ConcurrentHashMap<String, InteractionTask>()

    override fun start(command: CommandDescriptor, context: InteractionContext): InteractionTask {
        val task = InteractionTask(UUID.randomUUID().toString(), command.id, context.sessionId, context.workspaceId,
            clockMillis(), InteractionTaskState.RUNNING)
        tasks[task.id] = task
        return task
    }

    override fun finish(taskId: String, state: InteractionTaskState, message: String?) {
        require(state != InteractionTaskState.RUNNING) { "Task terminal state is required" }
        tasks.computeIfPresent(taskId) { _, current ->
            if (current.state == InteractionTaskState.RUNNING) current.copy(state = state, message = message) else current
        }
    }

    override fun cancel(taskId: String) {
        finish(taskId, InteractionTaskState.CANCELLED, "Cancelled by user")
    }

    override fun active(): List<InteractionTask> = tasks.values
        .filter { it.state == InteractionTaskState.RUNNING }
        .sortedBy { it.startedAtMillis }
}

/** The only object passed to an interaction command after the preflight gate succeeds. */
data class InteractionEnvelope(
    val context: InteractionContext,
    val originalText: String,
    val submittedText: String,
    val commandInput: String,
    val command: CommandDescriptor?,
    val mentions: List<MentionReference>,
    val pronounBindings: Map<String, String>,
    val requiredCapabilities: Set<String>,
    /**
     * Attachments the user chose for this turn, already resolved to an interpretation the target
     * model accepts. LOCAL_ONLY explicitly persists an item without transmitting its bytes.
     */
    val attachments: List<com.cordiact.core.attachment.MessagePart.Attachment> = emptyList(),
    /** Host-only notification, never serialized or passed to a model. */
    val onUserMessagePersisted: (() -> Unit)? = null,
    /** Issued by the composer at send time; parsed text and commands cannot supply it. */
    @Transient val authoredPluginTurn: com.cordiact.core.plugin.AuthoredPluginTurn? = null,
    /** Delivers the exact controller before synchronous tool rounds begin. Host only. */
    @Transient val onModelCallStarted: ((ModelCall) -> Unit)? = null,
    /** Host-only attribution from the snapshot stored with this user message. */
    @Transient val onPackageContextSources: ((List<String>) -> Unit)? = null,
    /** A fixed input resolved by the trusted code review command. The parser cannot provide it. */
    @Transient val codeReview: com.cordiact.core.development.CodeReviewInput? = null,
    /** Original command body for commands that bind an explicit target. */
    val literalCommandInput: String = commandInput,
)

/** Host-owned adapter to the existing ConversationTurnService; model choice stays provider-neutral. */
fun interface InteractionModelSubmitter {
    /**
     * [parameters] carries this turn's sampling overrides; null means "use the provider defaults".
     * Kept as the single abstract method so SAM conversion stays unambiguous.
     */
    fun submit(
        envelope: InteractionEnvelope,
        modelId: ModelId,
        parameters: GenerationParameters?,
        onEvent: (ModelEvent) -> Unit,
    ): ModelCall
}

data class PreparedInteraction(
    val envelope: InteractionEnvelope?,
    val tokens: List<InteractionToken>,
    val diagnostics: List<InteractionDiagnostic>,
) {
    val valid: Boolean get() = envelope != null && diagnostics.isEmpty()
}

fun interface InteractionAuthorization {
    fun authorize(context: InteractionContext, command: CommandDescriptor?, targets: List<MentionDescriptor>): AuthorizationDecision
}

data class AuthorizationDecision(val allowed: Boolean, val requiresConfirmation: Boolean = false, val reason: String? = null)

/** Must perform live plugin, capability, session, Workspace and policy checks at dispatch time. */
class InteractionService(
    private val commands: InteractionCommandRegistry,
    private val mentions: MentionDirectory,
    private val fills: FillValueStore,
    private val authorization: InteractionAuthorization,
    modelSubmitter: InteractionModelSubmitter? = null,
    private val taskTracker: InteractionTaskTracker = InMemoryInteractionTaskTracker(),
) {
    private val parser = InteractionParser(commands, mentions, fills)
    private val activeCalls = ConcurrentHashMap<String, ModelCall>()
    private val callLifecycleLock = Any()
    @Volatile private var enabled = false
    @Volatile private var modelSubmitter: InteractionModelSubmitter? = modelSubmitter

    fun setEnabled(value: Boolean) {
        val calls = synchronized(callLifecycleLock) {
            enabled = value
            if (value) emptyMap() else activeCalls.toMap().also { activeCalls.clear() }
        }
        calls.forEach { (taskId, call) ->
            call.cancel()
            taskTracker.cancel(taskId)
        }
    }

    fun attachModelSubmitter(submitter: InteractionModelSubmitter) { modelSubmitter = submitter }

    fun cancelActiveCalls() {
        val calls = synchronized(callLifecycleLock) {
            activeCalls.toMap().also { activeCalls.clear() }
        }
        calls.forEach { (taskId, call) ->
            call.cancel()
            taskTracker.cancel(taskId)
        }
    }

    fun commandCandidates(context: InteractionContext? = null): List<CommandDescriptor> =
        if (enabled) commands.candidates(context) else emptyList()

    fun mentionCandidates(context: InteractionContext, parentId: String? = null): List<MentionDescriptor> {
        check(enabled) { "Interaction plugin is disabled" }
        return mentions.children(context, parentId)
    }

    fun prepare(text: String, context: InteractionContext): PreparedInteraction {
        check(enabled) { "Interaction plugin is disabled" }
        return parser.parse(text, context)
    }

    /** Empty text is valid only with explicit attachments; all other parser diagnostics remain. */
    fun prepare(text: String, context: InteractionContext, attachments: List<com.cordiact.core.attachment.MessagePart.Attachment>): PreparedInteraction {
        check(enabled) { "Interaction plugin is disabled" }
        return parser.parse(text, context, allowEmptyWithAttachments = attachments.isNotEmpty())
    }

    /** Offers an exact bare command or alias; no attachments, references, fill expansion or model. */
    fun prepareLocalCommand(text: String, context: InteractionContext): PreparedInteraction? {
        val name = text.trim().removePrefix("/")
        if (!enabled || !text.trim().startsWith('/') || name.isEmpty() || name.any { it.isWhitespace() || it in "/:：" }) return null
        val command = commands.find(name, context) ?: return null
        if (commands.localText(command, context) == null) return null
        val prepared = parser.parse(text.trim(), context)
        return prepared.takeIf { it.valid && it.envelope?.command === command }
    }

    /** No plugin executor or model submitter is reachable from this path. */
    fun dispatchLocalCommand(prepared: PreparedInteraction): CommandExecutionResult {
        check(enabled) { "Interaction plugin is disabled" }
        require(prepared.valid) { "Interaction has syntax errors" }
        val envelope = requireNotNull(prepared.envelope)
        val command = requireNotNull(envelope.command)
        require((command.aliases + command.name).any { envelope.originalText == "/$it" } &&
            envelope.commandInput.isEmpty() && envelope.attachments.isEmpty() && envelope.mentions.isEmpty() &&
            envelope.pronounBindings.isEmpty() && envelope.requiredCapabilities.isEmpty()) { "Only a bare local command is supported" }
        check(commands.localText(command, envelope.context) != null) { "Local command is unavailable" }
        val decision = authorization.authorize(envelope.context, command, emptyList())
        check(decision.allowed && !decision.requiresConfirmation) { decision.reason ?: "Interaction is not authorized" }
        val task = taskTracker.start(command, envelope.context)
        try {
            val text = if (enabled) commands.localText(command, envelope.context) else null
            check(text != null) { "Command registration is no longer active in this session" }
            taskTracker.finish(task.id, InteractionTaskState.COMPLETED)
            return CommandExecutionResult(true, text)
        } catch (failure: Exception) {
            taskTracker.finish(task.id, InteractionTaskState.FAILED, failure.message)
            throw failure
        }
    }

    fun dispatch(
        prepared: PreparedInteraction,
        modelId: ModelId,
        parameters: GenerationParameters? = null,
        onCodeReviewInput: ((com.cordiact.core.development.CodeReviewInput) -> Unit)? = null,
        onEvent: (ModelEvent) -> Unit,
    ): CommandExecutionResult {
        check(enabled) { "Interaction plugin is disabled" }
        val envelope = requireNotNull(prepared.envelope) { "Interaction has syntax errors" }
        require(prepared.diagnostics.isEmpty()) { "Interaction has syntax errors" }
        val command = requireNotNull(envelope.command) { "No registered behavior command was selected" }
        fun requireCurrentRegistration() {
            check(enabled && commands.find(command.name, envelope.context) === command) {
                "Command registration is no longer active in this session"
            }
        }
        fun authorize(current: InteractionEnvelope) {
            val decision = authorization.authorize(current.context, command, current.mentions.flatMap { it.entities })
            check(decision.allowed && !decision.requiresConfirmation) { decision.reason ?: "Interaction is not authorized" }
            requireCurrentRegistration() // user or host policy can block; recheck publication afterwards
        }
        requireCurrentRegistration()
        authorize(envelope)
        val submitter = requireNotNull(modelSubmitter) { "Model submission is not configured" }
        // Bind this turn's registration and overrides; a command cannot resubmit into another view.
        val boundSubmitter = InteractionModelSubmitter { envelopeToSubmit, id, overrides, onEvent ->
            require(envelopeToSubmit.context == envelope.context && envelopeToSubmit.command === command) {
                "Command submission must use the same registered command and session"
            }
            authorize(envelopeToSubmit)
            envelopeToSubmit.codeReview?.let { review ->
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Code review was cancelled")
                onCodeReviewInput?.invoke(review)
            }
            submitter.submit(envelopeToSubmit, id, overrides ?: parameters, onEvent)
        }
        val task = taskTracker.start(command, envelope.context)
        val terminal = java.util.concurrent.atomic.AtomicBoolean(false)
        val modelTerminalEvent = java.util.concurrent.atomic.AtomicBoolean(false)
        val result = try {
            authorize(envelope)
            command.executor.execute(envelope, modelId, boundSubmitter) { event ->
                if (event is ModelEvent.Completed || event is ModelEvent.Failed) modelTerminalEvent.set(true)
                when (event) {
                    is ModelEvent.Completed -> if (terminal.compareAndSet(false, true)) {
                        synchronized(callLifecycleLock) { activeCalls.remove(task.id) }
                        taskTracker.finish(task.id, InteractionTaskState.COMPLETED)
                    }
                    // Tool rounds are internal to the turn; this layer only tracks completion.
                    is ModelEvent.ToolCallsRequested -> Unit
                    is ModelEvent.Failed -> if (terminal.compareAndSet(false, true)) {
                        synchronized(callLifecycleLock) { activeCalls.remove(task.id) }
                        taskTracker.finish(task.id, InteractionTaskState.FAILED, event.message)
                    }
                    is ModelEvent.Delta -> Unit
                    else -> Unit
                }
                onEvent(event)
            }
        } catch (failure: Exception) {
            if (terminal.compareAndSet(false, true)) {
                taskTracker.finish(task.id, InteractionTaskState.FAILED, failure.message)
            }
            throw failure
        }
        val trackedCall = result.modelCall?.let { delegate ->
            val callId = task.id
            val wrapper = ModelCall {
                val call = synchronized(callLifecycleLock) { activeCalls.remove(callId) }
                call?.cancel()
                taskTracker.cancel(task.id)
            }
            val registration = synchronized(callLifecycleLock) {
                when {
                    terminal.get() -> 0
                    !enabled -> 1
                    else -> {
                        activeCalls[callId] = delegate
                        2
                    }
                }
            }
            when (registration) {
                2 -> wrapper
                1 -> {
                    delegate.cancel()
                    if (terminal.compareAndSet(false, true)) taskTracker.cancel(task.id)
                    null
                }
                else -> {
                    delegate.cancel()
                    null
                }
            }
        }
        if (result.completed && terminal.compareAndSet(false, true)) {
            synchronized(callLifecycleLock) { activeCalls.remove(task.id) }
            taskTracker.finish(task.id, InteractionTaskState.COMPLETED, result.message)
        }
        return result.copy(modelCall = trackedCall, modelTerminalEvent = modelTerminalEvent.get())
    }

    /** Ordinary input may use the model but never dispatches a registered behavior command. */
    fun submitOrdinary(
        prepared: PreparedInteraction,
        modelId: ModelId,
        parameters: GenerationParameters? = null,
        attachments: List<com.cordiact.core.attachment.MessagePart.Attachment> = emptyList(),
        onUserMessagePersisted: (() -> Unit)? = null,
        authoredPluginTurn: com.cordiact.core.plugin.AuthoredPluginTurn? = null,
        onModelCallStarted: ((ModelCall) -> Unit)? = null,
        onPackageContextSources: ((List<String>) -> Unit)? = null,
        onEvent: (ModelEvent) -> Unit,
    ): ModelCall {
        check(enabled) { "Interaction plugin is disabled" }
        val envelope = requireNotNull(prepared.envelope) { "Interaction has syntax errors" }
            .copy(attachments = attachments, onUserMessagePersisted = onUserMessagePersisted,
                authoredPluginTurn = authoredPluginTurn, onModelCallStarted = onModelCallStarted,
                onPackageContextSources = onPackageContextSources)
        require(prepared.diagnostics.isEmpty()) { "Interaction has syntax errors" }
        require(envelope.command == null) { "Behavior commands must be dispatched, not sent as ordinary prompts" }
        require(envelope.submittedText.isNotBlank() || attachments.isNotEmpty()) { "Message must not be blank" }
        val targets = envelope.mentions.flatMap { it.entities }
        val decision = authorization.authorize(envelope.context, null, targets)
        check(decision.allowed && !decision.requiresConfirmation) {
            decision.reason ?: "Ordinary interaction is not authorized"
        }
        val submitter = requireNotNull(modelSubmitter) { "Model submission is not configured" }
        val current = authorization.authorize(envelope.context, null, targets)
        check(current.allowed && !current.requiresConfirmation) {
            current.reason ?: "Authorization was revoked before model submission"
        }
        val callId = "ordinary:${java.util.UUID.randomUUID()}"
        val terminal = java.util.concurrent.atomic.AtomicBoolean(false)
        val delegate = submitter.submit(envelope, modelId, parameters) { event ->
            when (event) {
                is ModelEvent.Completed, is ModelEvent.Failed -> if (terminal.compareAndSet(false, true)) {
                    synchronized(callLifecycleLock) { activeCalls.remove(callId) }
                }
                is ModelEvent.Delta -> Unit
                is ModelEvent.ToolCallsRequested -> Unit
                else -> Unit
            }
            onEvent(event)
        }
        val registered = synchronized(callLifecycleLock) {
            if (terminal.get() || !enabled) {
                false
            } else {
                activeCalls[callId] = delegate
                true
            }
        }
        if (registered) {
            return ModelCall {
                val call = synchronized(callLifecycleLock) { activeCalls.remove(callId) }
                if (call != null && terminal.compareAndSet(false, true)) call.cancel()
            }
        }
        if (!terminal.get()) {
            delegate.cancel()
            terminal.compareAndSet(false, true)
        }
        return ModelCall { }
    }
}

interface FillValueStore {
    fun get(key: String): String?
    fun keys(): Set<String>
}

interface MutableFillValueStore : FillValueStore {
    fun set(key: String, value: String)
    fun remove(key: String)
}

class InMemoryFillValueStore(initial: Map<String, String> = emptyMap()) : MutableFillValueStore {
    private val values = ConcurrentHashMap<String, String>()

    init {
        initial.forEach { (key, value) -> set(key, value) }
    }

    @Synchronized
    override fun set(key: String, value: String) {
        require(InputSyntax.validFillKey(key)) { "Invalid fill key" }
        values[key] = value
    }

    @Synchronized
    override fun remove(key: String) {
        values.remove(key)
    }

    override fun get(key: String): String? = values[key]
    override fun keys(): Set<String> = values.keys.toSet()
}

/** Protected system plugin which owns the command registry and exposes parser/dispatch services. */
class InteractionPlugin(
    val service: InteractionService,
    val commandRegistry: InteractionCommandRegistry,
    kernel: com.cordiact.core.plugin.PluginKernel = com.cordiact.core.plugin.PluginKernel(),
    builtInCommands: List<CommandDescriptor> = emptyList(),
) : com.cordiact.core.plugin.RuntimeAwarePlugin {
    override val spec: PluginSpec = interactionPluginSpec()
    val commandContributions = PluginCommandContributions(commandRegistry)
    private val commandDefinitions = builtInCommands.toList()
    @Volatile private var enabled = false

    private val runtime = com.cordiact.core.plugin.ContextManagedPlugin(spec, kernel,
        object : com.cordiact.core.plugin.ContextPlugin {
            override fun start(context: com.cordiact.core.plugin.PluginContext) {
                context.provide(COMMAND_REGISTRY, commandRegistry)
                context.provide(SERVICE, service)
                commandDefinitions.forEach { commandContributions.register(context, it) }
                context.effect { commandRegistry.setOwnerEnabled(spec.id, false) }
                context.effect { service.setEnabled(false) }
                context.effect { enabled = false }
                commandRegistry.setOwnerEnabled(spec.id, true)
                service.setEnabled(true)
                enabled = true
            }
        })

    override fun runtimeStatus() = runtime.runtimeStatus()
    override fun onRegister() = runtime.onRegister()
    override fun onEnable() {
        runtime.onRegister() // preserves standalone host use as well as durable lifecycle registration
        runtime.onEnable()
    }
    override fun onDisable() = runtime.onDisable()
    override fun onUninstall() = runtime.onUninstall()

    fun isEnabled(): Boolean = enabled

    companion object {
        val COMMAND_REGISTRY = com.cordiact.core.plugin.ServiceKey("core.interaction.commands", InteractionCommandRegistry::class.java)
        val SERVICE = com.cordiact.core.plugin.ServiceKey("core.interaction.service", InteractionService::class.java)
    }
}
