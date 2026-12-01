package io.cocode.app.runtime

import kotlinx.coroutines.flow.StateFlow

/** Optional mapping from Android shared storage's CoCode/projects/ to guest ~/projects. */
enum class SharedStorageStatus {
    /** The user has not turned the feature on. Guest ~/projects is private storage. */
    Off,

    /** Turned on, but all-files access is not granted (or was revoked). Falls back to private. */
    NeedsPermission,

    /** Turned on and granted: binds are active from the next server start. */
    Active,
}

data class SharedStorageState(
    val status: SharedStorageStatus,
    /** Host path of the shared root, e.g. /storage/emulated/0/CoCode. */
    val hostRoot: String,
    /** True when the running server was started with a different binding than the current setting. */
    val restartRequired: Boolean,
)

interface SharedStorageController {
    val state: StateFlow<SharedStorageState>

    /** Turn the feature on or off. Takes effect on the next server start (UI offers a restart). */
    fun setEnabled(enabled: Boolean)

    /** Re-check the permission, e.g. after returning from the system settings screen. */
    fun refreshPermission()
}
