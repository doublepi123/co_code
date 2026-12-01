package io.cocode.app.runtime.storage

import android.util.Log
import io.cocode.app.runtime.RuntimePaths
import io.cocode.app.runtime.SharedStorageController
import io.cocode.app.runtime.SharedStorageState
import io.cocode.app.runtime.SharedStorageStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE

interface SharedStoragePrefs {
    fun enabled(): Boolean
    fun setEnabled(enabled: Boolean)
}

fun interface SharedStoragePermission {
    fun granted(): Boolean
}

/** Persists project sharing and tracks whether the running server needs new binds. */
class SharedStorageControllerImpl(
    private val paths: RuntimePaths,
    private val hostRoot: File,
    private val prefs: SharedStoragePrefs,
    private val permission: SharedStoragePermission,
) : SharedStorageController {
    @Volatile private var startedBinds: GuestBinds? = null
    private val mutableState = MutableStateFlow(compute())
    override val state: StateFlow<SharedStorageState> = mutableState.asStateFlow()

    override fun setEnabled(enabled: Boolean) {
        prefs.setEnabled(enabled)
        refreshPermission()
    }

    override fun refreshPermission() {
        mutableState.value = compute()
    }

    fun prepareForStart(): GuestBinds {
        val status = decideStatus()
        if (status == SharedStorageStatus.Active) {
            runCatching {
                val readme = File(hostRoot, SharedStorageLayout.README)
                val content = SharedStorageLayout.readme()
                if (!Files.isRegularFile(readme.toPath(), NOFOLLOW_LINKS) || readme.readText() != content) {
                    Files.newOutputStream(readme.toPath(), NOFOLLOW_LINKS, CREATE, TRUNCATE_EXISTING, WRITE).use {
                        it.write(content.toByteArray())
                    }
                }
            }.onFailure { Log.w("CoCode", "Could not write the shared projects README", it) }
        }
        val binds = bindsFor(status)
        runCatching { LegacyAgentStorage.restoreCodex(paths.home) }
            .onFailure { Log.w("CoCode", "Could not restore private Codex configuration", it) }
        runCatching { LegacyAgentStorage.restoreOpenCode(paths) }
            .onFailure { Log.w("CoCode", "Could not restore private OpenCode files", it) }
        runCatching { GitConfigWriter.apply(paths.home) }
            .onFailure { Log.w("CoCode", "Could not write the git config", it) }
        SharedStorageLayout.mountPointsFor(paths.home, binds).forEach { it.mkdirs() }
        return binds
    }

    fun recordStarted(binds: GuestBinds) {
        startedBinds = binds
        refreshPermission()
    }

    fun recordStopped() {
        startedBinds = null
        refreshPermission()
    }

    private fun compute(): SharedStorageState {
        val status = decideStatus()
        return SharedStorageState(
            status = status,
            hostRoot = hostRoot.absolutePath,
            restartRequired = startedBinds?.let { it != bindsFor(status) } ?: false,
        )
    }

    private fun bindsFor(status: SharedStorageStatus) =
        SharedStorageDecision.binds(status, paths.home, paths.workspace, hostRoot)

    private fun decideStatus(): SharedStorageStatus {
        val enabled = prefs.enabled()
        val granted = enabled && permission.granted()
        return SharedStorageDecision.status(enabled, granted, sharedRootUsable = granted && prepareProjects())
    }

    private fun prepareProjects(): Boolean =
        runCatching {
            val projects = SharedStorageLayout.projectsDir(hostRoot)
            projects.mkdirs()
            Files.isDirectory(projects.toPath(), NOFOLLOW_LINKS) && projects.canWrite()
        }.getOrDefault(false)
}
