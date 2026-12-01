package io.cocode.app.runtime.storage

import java.io.File

/** PRoot binds the private home first, then the project directories inside it. */
data class GuestBinds(
    val homeHostPath: File,
    val projectsHostPath: File,
    val privateProjectsHostPath: File?,
) {
    fun specs(): List<String> =
        buildList {
            add("${homeHostPath.absolutePath}:${SharedStorageLayout.GUEST_HOME}")
            add("${projectsHostPath.absolutePath}:${SharedStorageLayout.GUEST_PROJECTS}")
            privateProjectsHostPath?.let { add("${it.absolutePath}:${SharedStorageLayout.GUEST_PRIVATE_PROJECTS}") }
        }

    companion object {
        fun privateOnly(home: File, privateWorkspace: File) = GuestBinds(home, privateWorkspace, null)
    }
}
