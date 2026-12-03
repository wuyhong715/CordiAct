package com.cordiact.app.conversation

import android.util.Log
import com.cordiact.app.CordiActApplication
import com.cordiact.core.conversation.CONVERSATION_TURN_COMPLETED
import com.cordiact.core.plugin.ContextPlugin
import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.PluginInstanceId
import com.cordiact.core.plugin.PluginKernel

internal fun scheduleConversationStorageCleanup(app: CordiActApplication) {
    // Reference-aware attachment retention runs off the startup path; it only removes objects
    // that no message and no draft reference and that are at least a day old.
    kotlin.concurrent.thread(name = "attachment-gc", isDaemon = true) {
        runCatching { app.conversationCatalog.runAttachmentGc() }
        runCatching {
            val cameraDir = java.io.File(app.cacheDir, "composer_camera")
            val cutoff = System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(1)
            cameraDir.listFiles().orEmpty().filter {
                it.isFile && it.name.startsWith("capture-") && it.name.endsWith(".jpg") && it.lastModified() < cutoff
            }.forEach { it.delete() }
        }
        runCatching {
            (app.conversationCatalog.spillStore as? com.cordiact.core.context.StandardSpillStore)?.pruneOlderThan(
                System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(app.contextPolicy.spillRetentionDays.toLong()),
                app.conversationCatalog.jobRegistry.listActive().mapNotNull { it.outputPath }.toSet(),
            )
        }
    }
}

internal fun observeConversationTurns(app: CordiActApplication, kernel: PluginKernel) {
    val turnObserver = PluginInstanceId("core.turn-observer")
    kernel.register(turnObserver, object : ContextPlugin {
        override fun start(context: PluginContext) {
            context.on(CONVERSATION_TURN_COMPLETED) {
                synchronized(app.transcriptChanges) { app.transcriptChanges.value++ }
            }
            context.on(CONVERSATION_TURN_COMPLETED) { sessionId ->
                com.cordiact.app.context.ContextCompactionWorker.enqueue(app, sessionId)
                app.workspaceMemory.turnCompleted(sessionId)
            }
        }
    })
    kernel.enable(turnObserver)
    app.turnService.onTurnCompleted = { sessionId ->
        kernel.emit(CONVERSATION_TURN_COMPLETED, sessionId).forEach {
            Log.e(TAG, "Conversation turn observer failed", it)
        }
    }
}

private const val TAG = "CordiActPluginHost"
