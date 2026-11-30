package com.cordiact.interaction

import com.cordiact.core.plugin.ExtensionPackageManifest
import com.cordiact.core.plugin.ExtensionPackageComponent
import com.cordiact.core.plugin.ExtensionPackageMessageEvent
import com.cordiact.core.conversation.ToolHistoryFormat
import com.cordiact.core.conversation.ToolHistoryProvenance
import com.cordiact.core.conversation.ToolHistorySource
import com.cordiact.core.plugin.ExtensionPackageSessionAction
import com.cordiact.core.plugin.ExtensionPackageSettingsPage
import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.ExtensionPackageVerificationView
import com.cordiact.core.plugin.PackageScriptRuntime
import com.cordiact.core.plugin.PackageScriptSession
import com.cordiact.core.plugin.VerificationViewReport
import com.cordiact.core.plugin.VerificationViewContent
import com.cordiact.core.plugin.extensionPackageSpec
import java.util.Collections
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * App-owned directory for declarative client slots. Registration grants no write,
 * navigation, send, or execution authority. The UI must use an offer tied to the session it showed.
 */
class WorkspaceClientContributions(
    private val commands: InteractionCommandRegistry,
    private val publishComponent: ((PluginContext, SlotComponent, () -> Boolean) -> Unit)? = null,
    private val publishPanel: ((PluginContext, WorkbenchPanel, () -> Boolean) -> Unit)? = null,
) {
    class SettingsPage internal constructor(
        val ownerPluginId: String,
        val description: ExtensionPackageSettingsPage,
        val sha256: String,
        val isCurrent: () -> Boolean,
    )

    class SessionAction internal constructor(
        val ownerPluginId: String,
        val description: ExtensionPackageSessionAction,
    )

    class SessionActionOffer internal constructor(
        val context: InteractionContext,
        val action: SessionAction,
    )

    class SlotComponent internal constructor(
        val description: ExtensionPackageComponent,
        private val workspaceId: String,
        private val actions: Map<String, SessionAction>,
        private val worker: PackageScriptSession?,
        private val active: () -> Boolean,
    ) {
        private val calls = ReentrantLock()
        fun isCurrent(): Boolean = active()

        fun render(state: String, action: String?, landscape: Boolean): VerificationViewContent {
            val script = checkNotNull(description.script)
            calls.lockInterruptibly()
            try {
                check(active()) { "Client component was withdrawn" }
                val output = checkNotNull(worker).evaluate(
                    script.toByteArray(), VerificationViewContent.componentInput(state, action, landscape),
                )
                check(active()) { "Client component was withdrawn" }
                return VerificationViewContent.decode(output, allowSource = false)
            } finally {
                calls.unlock()
            }
        }

        fun offer(actionId: String, context: InteractionContext): SessionActionOffer? {
            if (context.workspaceId != workspaceId || !active()) return null
            return actions[actionId]?.let { SessionActionOffer(context, it) }
        }
    }

    class WorkbenchPanel internal constructor(
        val description: ExtensionPackageSettingsPage,
        private val workspaceId: String,
        private val actions: Map<String, SessionAction>,
        private val active: () -> Boolean,
    ) {
        private val expandedIds = MutableStateFlow<Set<String>>(
            Collections.unmodifiableSet(description.controls.filter { it.initiallyExpanded }.mapTo(linkedSetOf()) { it.id }),
        )
        val expanded = expandedIds.asStateFlow()

        @Synchronized fun setExpanded(id: String, expanded: Boolean) {
            if (!active() || description.controls.none { it.id == id }) return
            expandedIds.value = Collections.unmodifiableSet(
                if (expanded) expandedIds.value + id else expandedIds.value - id,
            )
        }

        fun action(id: String, context: InteractionContext): SessionActionOffer? {
            if (!active() || context.workspaceId != workspaceId || id !in expanded.value) return null
            val actionId = description.controls.firstOrNull { it.id == id }?.action ?: return null
            return actions[actionId]?.let { SessionActionOffer(context, it) }
        }
    }

    class VerificationView internal constructor(
        val ownerPluginId: String,
        val profileKey: String,
        private val declaration: ExtensionPackageVerificationView,
        private val worker: PackageScriptSession,
        private val active: () -> Boolean,
    ) {
        val title = declaration.title
        private val calls = ReentrantLock()
        fun isCurrent(): Boolean = active()

        /** No script receives a host handle. An action may only target this report's own entrypoint. */
        fun render(report: VerificationViewReport, state: String, action: String?): VerificationViewContent {
            calls.lockInterruptibly()
            try {
                check(active()) { "Verification view was withdrawn" }
                val content = VerificationViewContent.decode(worker.evaluate(
                    declaration.script.toByteArray(), report.input(state, action),
                ))
                check(active()) { "Verification view was withdrawn" }
                return if (action == null || report.status == "PASSED") content.copy(openSource = false) else content
            } finally {
                calls.unlock()
            }
        }
    }

    data class MessageNode(val source: String, val card: ToolResultCard)

    class Snapshot internal constructor(private val groups: List<Group>) {
        fun settingsPages(workspaceId: String): List<SettingsPage> = Collections.unmodifiableList(
            groups.asSequence().filter { it.workspaceId == workspaceId && it.active() }.mapNotNull { it.settings }.toList(),
        )

        fun sessionActions(context: InteractionContext): List<SessionActionOffer> = Collections.unmodifiableList(
            groups.asSequence().filter { it.workspaceId == context.workspaceId && it.active() }
                .flatMap { it.actions.asSequence() }.map { SessionActionOffer(context, it) }.toList(),
        )

        fun verificationViews(workspaceId: String): List<VerificationView> = groups.asSequence()
            .filter { it.workspaceId == workspaceId && it.active() }.mapNotNull { it.verificationView }.toList()

        fun messageNodes(workspaceId: String, event: ExtensionPackageMessageEvent): List<MessageNode> =
            groups.asSequence().filter { it.workspaceId == workspaceId && it.active() }
                .mapNotNull { it.messageNodes[event] }.toList()

        fun toolResultCard(workspaceId: String, trace: ToolHistoryProvenance): ToolResultCard? =
            groups.asSequence().filter { it.workspaceId == workspaceId && it.active() }
                .firstNotNullOfOrNull { it.toolResultCards[trace] }
    }

    internal class Group(
        val workspaceId: String,
        val settings: SettingsPage?,
        val actions: List<SessionAction>,
        val messageNodes: Map<ExtensionPackageMessageEvent, MessageNode>,
        val toolResultCards: Map<ToolHistoryProvenance, ToolResultCard>,
        val verificationView: VerificationView?,
        val componentSlots: Set<com.cordiact.core.plugin.ExtensionPackageComponentSlot>,
        val active: () -> Boolean,
    )

    private class Registration(
        val publisher: PluginContext,
        val admitted: () -> Boolean,
        val group: Group,
        val actionCommands: Map<SessionAction, CommandDescriptor>,
    ) {
        fun isActive() = publisher.isContributionActive() && admitted()
    }

    private val lock = Any()
    private val registrations = mutableMapOf<com.cordiact.core.plugin.PluginInstanceId, Registration>()
    private val snapshots = MutableStateFlow(Snapshot(emptyList()))
    val snapshot = snapshots.asStateFlow()

    internal fun register(
        context: PluginContext, manifest: ExtensionPackageManifest,
        commandPublications: Map<String, CommandDescriptor>, admitted: () -> Boolean,
        scriptRuntime: PackageScriptRuntime? = null,
    ) {
        val client = manifest.client ?: return
        context.scope.requireOpen()
        val instance = context.id
        val workspace = requireNotNull(instance.workspaceId) { "Client contributions require a workspace" }
        require(instance.sessionId == null && instance.pluginId == extensionPackageSpec(manifest).id) {
            "Client contributions must belong to this installed workspace package"
        }
        require(client.sessionActions.map { it.id }.toSet().size == client.sessionActions.size)
        val actions = client.sessionActions.sortedBy { it.id }.map { SessionAction(instance.pluginId, it) }
        val actionCommands = actions.associateWith { action ->
            requireNotNull(commandPublications[action.description.command]).also {
                require(it.name == action.description.command && it.ownerPluginId == instance.pluginId)
            }
        }
        val active = { context.isContributionActive() && admitted() }
        val verificationView = client.verificationView?.let {
            val runtime = checkNotNull(scriptRuntime) { "Isolated script runtime unavailable" }
            VerificationView(
                instance.pluginId, "${instance.pluginId}@${manifest.version}#${manifest.sha256}", it,
                context.scope.own(runtime.open(instance)), active,
            )
        }
        val registration = Registration(context, admitted, Group(
            workspaceId = workspace,
            settings = client.settingsPage?.let {
                SettingsPage(instance.pluginId, it.copy(rows = Collections.unmodifiableList(it.rows.toList())), manifest.sha256) {
                    context.isContributionActive() && admitted()
                }
            },
            actions = actions,
            messageNodes = client.conversation?.messages.orEmpty().associate { view ->
                view.selector to MessageNode("${manifest.id}@${manifest.version}", ToolResultCard(view.title, view.lines))
            },
            toolResultCards = client.conversation?.toolResults.orEmpty().associate { view ->
                require(manifest.tools.any { it.name == view.selector }) { "Tool card must belong to its own package" }
                ToolHistoryProvenance(instance.pluginId, "extension.${instance.pluginId}.${view.selector}",
                    ToolHistorySource.HOST_REGISTRATION, ToolHistoryFormat.BOUNDED_SUMMARY_V1, manifest.sha256) to ToolResultCard(view.title, view.lines)
            },
            verificationView = verificationView,
            componentSlots = client.components.mapTo(linkedSetOf()) { it.slot },
            active = active,
        ), actionCommands)
        synchronized(lock) {
            check(instance !in registrations) { "Client contributions already registered: $instance" }
            require(registration.group.messageNodes.keys.all { event ->
                registrations.values.count { it.group.workspaceId == workspace && event in it.group.messageNodes } < 4
            }) { "Too many package nodes for the same message event" }
            require(registration.group.componentSlots.all { slot ->
                registrations.values.count { it.group.workspaceId == workspace && slot in it.group.componentSlots } < 2
            }) { "Too many package components for this slot" }
            registrations[instance] = registration
        }
        context.effect {
            synchronized(lock) { registrations.remove(instance, registration) }
            refreshAdmission()
        }
        val actionsById = actions.associateBy { it.description.id }
        client.workbenchPanel?.let { panel ->
            val publication = WorkbenchPanel(panel, workspace, actionsById, registration::isActive)
            checkNotNull(publishPanel) { "Host does not provide declarative workbench panels" }(context, publication, admitted)
        }
        client.components.forEach { component ->
            val worker = component.script?.let {
                val runtime = checkNotNull(scriptRuntime) { "Isolated script runtime unavailable" }
                context.scope.own(runtime.open(instance))
            }
            val publication = SlotComponent(component, workspace, actionsById, worker, registration::isActive)
            checkNotNull(publishComponent) { "Host does not provide declarative slot components" }(context, publication, admitted)
        }
    }

    /** Called by the workspace runtime at admission edges, before any stop disposer can block. */
    fun refreshAdmission() = synchronized(lock) {
        snapshots.value = Snapshot(registrations.values.asSequence().filter(Registration::isActive)
            .sortedWith(compareBy({ it.group.workspaceId }, { it.publisher.id.pluginId }))
            .map { it.group }.toList())
    }

    /** A fast final recheck after [draftInsertion] returned from IO. No workspace or session reads. */
    fun isInsertionCurrent(offer: SessionActionOffer): Boolean {
        val (registration, command) = binding(offer) ?: return false
        return commands.remainsPublishedLocalPrimary(command, registration.publisher) && registration.isActive()
    }

    private fun binding(offer: SessionActionOffer): Pair<Registration, CommandDescriptor>? = synchronized(lock) {
        val instance = com.cordiact.core.plugin.PluginInstanceId(offer.action.ownerPluginId, offer.context.workspaceId)
        val registration = registrations[instance]?.takeIf { it.isActive() } ?: return@synchronized null
        registration.actionCommands[offer.action]?.let { registration to it }
    }

    /** Return only the exact bare command for an unchanged, empty draft. Never dispatch it. */
    fun draftInsertion(
        offer: SessionActionOffer,
        currentContext: InteractionContext,
        draft: String,
        hasAttachments: Boolean,
    ): String? {
        if (offer.context != currentContext || draft.isNotEmpty() || hasAttachments) return null
        val (registration, command) = binding(offer) ?: return null
        if (!commands.isCurrentLocalPrimary(command, currentContext, registration.publisher)) return null
        return "/${command.name}".takeIf { registration.isActive() }
    }
}
