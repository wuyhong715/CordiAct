package com.cordiact.app.mission

import android.content.Context
import com.cordiact.core.mission.CordiCoordinatorPlugin
import com.cordiact.core.mission.InMemoryCordiCoordinator
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginToolContributions

internal fun createAndroidCordiCoordinatorPlugin(
    context: Context,
    kernel: PluginKernel,
    tools: PluginToolContributions,
): CordiCoordinatorPlugin = CordiCoordinatorPlugin(
    InMemoryCordiCoordinator(stateStore = AndroidMissionStateStore(context)),
    kernel,
    tools,
)
