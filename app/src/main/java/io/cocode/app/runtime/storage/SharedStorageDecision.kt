package io.cocode.app.runtime.storage

import io.cocode.app.runtime.SharedStorageStatus
import java.io.File

object SharedStorageDecision {
    fun status(
        enabled: Boolean,
        permissionGranted: Boolean,
        sharedRootUsable: Boolean,
    ): SharedStorageStatus =
        when {
            !enabled -> SharedStorageStatus.Off
            !permissionGranted || !sharedRootUsable -> SharedStorageStatus.NeedsPermission
            else -> SharedStorageStatus.Active
        }

    fun binds(
        status: SharedStorageStatus,
        home: File,
        privateWorkspace: File,
        hostRoot: File,
    ): GuestBinds =
        if (status == SharedStorageStatus.Active) {
            GuestBinds(home, SharedStorageLayout.projectsDir(hostRoot), privateWorkspace)
        } else {
            GuestBinds.privateOnly(home, privateWorkspace)
        }
}
