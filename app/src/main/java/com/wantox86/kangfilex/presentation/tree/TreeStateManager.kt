package com.wantox86.kangfilex.presentation.tree

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.model.displayUri
import com.wantox86.kangfilex.presentation.model.BreadcrumbSegment
import com.wantox86.kangfilex.presentation.model.TreeNodeUiState
import java.io.File

/** Server yang sedang terhubung dan tampil sebagai root tambahan. */
data class ServerRootInfo(val config: ServerConfig) {
    val providerId: String get() = config.id
    val label: String get() = config.label
    val rootPath: String get() = normalizeServerRoot(config)
    fun displayUri(path: String = rootPath): String = config.displayUri(path)
}

private fun normalizeServerRoot(config: ServerConfig): String {
    if (config.protocol == ProtocolType.SMB) return "/"
    return normalizeServerPathValue(config.rootPath)
}

private val MULTI_SLASH = Regex("/+")

private fun normalizeServerPathValue(raw: String): String {
    // Jalur cepat (hampir semua path dari provider): sudah absolut, tanpa '//' dan tanpa '/' penutup/spasi tepi.
    // flatten() memanggil ini per node; tanpa jalur cepat tiap panggilan membuat trim()+replace() berulang.
    val n = raw.length
    if (n > 0 && raw[0] == '/' && (n == 1 || (raw[n - 1] != '/' && !raw[n - 1].isWhitespace() && !raw.contains("//")))) {
        return raw
    }
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "/") return "/"
    val withLeading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    val collapsed = withLeading.replace(MULTI_SLASH, "/")
    return if (collapsed.length > 1) collapsed.trimEnd('/') else "/"
}

class TreeStateManager(
    private val providerId: String
) {
    private var volumes: List<StorageVolumeInfo> = emptyList()
    private var rootFiles: List<VfsFile> = emptyList()
    private var serverRoots: List<ServerRootInfo> = emptyList()
    private var serverRootFiles: List<VfsFile> = emptyList()
    private val childrenByNodeId: MutableMap<String, List<VfsFile>> = linkedMapOf()
    private val expandedIds: MutableSet<String> = linkedSetOf()
    private val loadingIds: MutableSet<String> = linkedSetOf()
    private val selectedIds: MutableSet<String> = linkedSetOf()
    private var focusedProviderId: String = providerId
    private var focusedTargetPath: String? = null

    fun setVolumes(newVolumes: List<StorageVolumeInfo>) {
        volumes = newVolumes
        rootFiles = newVolumes.map { vol ->
            val id = nodeId(providerId, vol.rootPath)
            val existingChildren = childrenByNodeId[id]
            val dirs = existingChildren?.count { it.isDirectory }
            val files = existingChildren?.let { it.size - (dirs ?: 0) }
            VfsFile(
                name = vol.label,
                path = vol.rootPath,
                isDirectory = true,
                size = vol.totalBytes,
                lastModified = 0L,
                providerId = providerId,
                childDirCount = dirs,
                childFileCount = files
            )
        }
        if (focusedProviderId == providerId) {
            val currentFocused = focusedTargetPath
            if (currentFocused == null || findMatchingVolumeForPath(currentFocused) == null) {
                focusedTargetPath = newVolumes.firstOrNull()?.rootPath
            }
        }
    }

    fun setServerRoots(roots: List<ServerRootInfo>) {
        val newProviderIds = roots.map { it.providerId }.toSet()
        val removedProviderIds = serverRoots
            .map { it.providerId }
            .filter { it !in newProviderIds }

        for (removedId in removedProviderIds) {
            val prefix = "$removedId:"
            childrenByNodeId.keys.removeAll { it.startsWith(prefix) }
            expandedIds.removeAll { it.startsWith(prefix) }
            loadingIds.removeAll { it.startsWith(prefix) }
            selectedIds.removeAll { it.startsWith(prefix) }
        }

        serverRoots = roots.toList()
        serverRootFiles = roots.map { server ->
            val id = nodeId(server.providerId, server.rootPath)
            val existingChildren = childrenByNodeId[id]
            val dirs = existingChildren?.count { it.isDirectory }
            val files = existingChildren?.let { it.size - (dirs ?: 0) }
            VfsFile(
                name = server.label,
                path = server.rootPath,
                isDirectory = true,
                size = 0L,
                lastModified = 0L,
                providerId = server.providerId,
                childDirCount = dirs,
                childFileCount = files
            )
        }

        if (focusedProviderId != providerId && focusedProviderId !in newProviderIds) {
            focusedProviderId = providerId
            focusedTargetPath = volumes.firstOrNull()?.rootPath
        }
    }

    fun hasServerRoot(providerId: String): Boolean = serverRoots.any { it.providerId == providerId }

    fun getServerRoots(): List<ServerRootInfo> = serverRoots

    fun getVolumes(): List<StorageVolumeInfo> = volumes

    fun getFocusedProviderId(): String = focusedProviderId

    fun getFocusedPath(): String? = focusedTargetPath

    fun getFocusedDisplayUri(): String? {
        val focused = focusedTargetPath ?: return null
        if (focusedProviderId == providerId) {
            return focused
        }
        val server = findServerRoot(focusedProviderId) ?: return focused
        return server.displayUri(focused)
    }

    fun setFocusedTarget(path: String, providerId: String = this.providerId) {
        focusedProviderId = providerId
        focusedTargetPath = normalizePathForProvider(path, providerId)
    }

    fun isExpanded(nodeId: String): Boolean = expandedIds.contains(nodeId)

    fun hasLoadedChildren(nodeId: String): Boolean = childrenByNodeId.containsKey(nodeId)

    /** Anak yang sedang di-cache untuk [nodeId] (bisa dipakai ulang saat expand tanpa reload), atau `null`. */
    fun cachedChildren(nodeId: String): List<VfsFile>? = childrenByNodeId[nodeId]

    fun getExpandedPaths(): List<String> {
        val prefix = "$providerId:"
        return expandedIds.mapNotNull { id ->
            if (id.startsWith(prefix)) id.removePrefix(prefix) else null
        }
    }

    fun getExpandedNodes(): List<Pair<String, String>> {
        return expandedIds.mapNotNull { id ->
            val sep = id.indexOf(':')
            if (sep > 0 && sep < id.length - 1) {
                id.substring(0, sep) to id.substring(sep + 1)
            } else {
                null
            }
        }
    }

    fun setLoading(nodeId: String, loading: Boolean) {
        if (loading) {
            loadingIds.add(nodeId)
        } else {
            loadingIds.remove(nodeId)
        }
    }

    fun setExpanded(nodeId: String, expanded: Boolean) {
        if (expanded) {
            expandedIds.add(nodeId)
        } else {
            expandedIds.remove(nodeId)
        }
    }

    fun setChildren(parentNodeId: String, children: List<VfsFile>) {
        val sorted = children.sortedWith(FILE_COMPARATOR)
        childrenByNodeId[parentNodeId] = sorted
        loadingIds.remove(parentNodeId)
        val dirs = sorted.count { it.isDirectory }
        val files = sorted.size - dirs
        // Update local root metadata counts if parentNodeId is a local root node
        val rootIdx = rootFiles.indexOfFirst { nodeId(it) == parentNodeId }
        if (rootIdx >= 0) {
            rootFiles = rootFiles.toMutableList().apply {
                this[rootIdx] = this[rootIdx].copy(
                    childDirCount = dirs,
                    childFileCount = files
                )
            }
        }
        // Update server root metadata counts if parentNodeId is a server root node
        val serverRootIdx = serverRootFiles.indexOfFirst { nodeId(it) == parentNodeId }
        if (serverRootIdx >= 0) {
            serverRootFiles = serverRootFiles.toMutableList().apply {
                this[serverRootIdx] = this[serverRootIdx].copy(
                    childDirCount = dirs,
                    childFileCount = files
                )
            }
        }
    }

    /**
     * Mengisi hitungan anak (folder, file) yang datang menyusul (lazy) ke anak-anak [parentNodeId] yang sudah di-cache.
     * Urutan anak tidak berubah (hitungan tidak ikut comparator). Mengembalikan `false` bila node induk sudah tidak
     * relevan (cache dibuang, atau tidak lagi expanded/fokus) sehingga pemanggil harus berhenti.
     */
    fun applyChildCounts(parentNodeId: String, countsByPath: Map<String, Pair<Int, Int>>): Boolean {
        val current = childrenByNodeId[parentNodeId] ?: return false
        if (!expandedIds.contains(parentNodeId) && parentNodeId != focusedNodeId()) return false
        if (countsByPath.isEmpty()) return true
        childrenByNodeId[parentNodeId] = current.map { child ->
            val counts = countsByPath[child.path]
            if (counts != null && child.isDirectory) {
                child.copy(childDirCount = counts.first, childFileCount = counts.second)
            } else {
                child
            }
        }
        return true
    }

    fun collapse(nodeId: String) {
        expandedIds.remove(nodeId)
        loadingIds.remove(nodeId)
    }

    fun collapseAll() {
        expandedIds.clear()
        loadingIds.clear()
        focusedProviderId = providerId
        focusedTargetPath = volumes.firstOrNull()?.rootPath
    }

    /**
     * Menghapus cache anak ([childrenByNodeId]) untuk node yang tidak sedang expanded
     * dan bukan node fokus saat ini agar dimuat ulang saat di-expand kembali.
     */
    fun invalidateCollapsedChildren() {
        val focusedId = focusedNodeId()
        childrenByNodeId.keys.retainAll { id ->
            expandedIds.contains(id) || id == focusedId
        }
    }

    fun toggleSelection(nodeId: String) {
        if (!selectedIds.add(nodeId)) {
            selectedIds.remove(nodeId)
        }
    }

    fun clearSelection() {
        selectedIds.clear()
    }

    fun getSelectedIds(): Set<String> = selectedIds.toSet()

    fun getSelectedFiles(): List<VfsFile> {
        if (selectedIds.isEmpty()) return emptyList()
        val filesById = LinkedHashMap<String, VfsFile>()
        for (root in rootFiles) {
            filesById[nodeId(root)] = root
        }
        for (serverRoot in serverRootFiles) {
            filesById[nodeId(serverRoot)] = serverRoot
        }
        for (children in childrenByNodeId.values) {
            for (child in children) {
                filesById[nodeId(child)] = child
            }
        }
        return selectedIds.mapNotNull { filesById[it] }
    }

    fun isAllSelectedInFocusedDir(): Boolean {
        val focusedId = focusedNodeId() ?: return false
        val children = childrenByNodeId[focusedId] ?: return false
        if (children.isEmpty()) return false
        return children.all { selectedIds.contains(nodeId(it)) }
    }

    /**
     * Returns true if calling [toggleSelectAllOrClear] will clear the current selection
     * rather than selecting all children in the focused directory.
     */
    fun isClearActionMode(): Boolean {
        val children = focusedNodeId()?.let { childrenByNodeId[it] }.orEmpty()
        val allFocusedSelected = children.isNotEmpty() && children.all { selectedIds.contains(nodeId(it)) }
        return allFocusedSelected || (selectedIds.isNotEmpty() && children.isEmpty())
    }

    /**
     * Toggles Select All / Clear:
     * - If [isClearActionMode] is true -> clear all selections.
     * - Otherwise select all direct children of the focused directory.
     */
    fun toggleSelectAllOrClear(): Boolean {
        val children = focusedNodeId()?.let { childrenByNodeId[it] }.orEmpty()

        return if (isClearActionMode()) {
            selectedIds.clear()
            false
        } else if (children.isNotEmpty()) {
            children.forEach { selectedIds.add(nodeId(it)) }
            true
        } else {
            false
        }
    }

    /**
     * Navigates up one directory level from the current focused path.
     * - If focused path is below its root: collapses focused folder (if expanded) and moves focus to parent.
     * - If focused path is already at root and expanded: collapses the root.
     * Returns the new focused path.
     */
    fun navigateUp(): String? {
        val current = focusedTargetPath ?: return null

        if (focusedProviderId == providerId) {
            val volume = findVolumeForPath(current) ?: return current
            val rootPath = normalizePath(volume.rootPath)
            val normalizedCurrent = normalizePath(current)

            val currentId = nodeId(providerId, normalizedCurrent)
            if (normalizedCurrent == rootPath) {
                if (expandedIds.contains(currentId)) {
                    expandedIds.remove(currentId)
                }
                return rootPath
            }

            expandedIds.remove(currentId)
            val parentPath = File(normalizedCurrent).parent?.let(::normalizePath) ?: rootPath
            val target = if (parentPath.startsWith(rootPath)) parentPath else rootPath
            focusedTargetPath = target
            return target
        }

        val server = findServerRoot(focusedProviderId) ?: return current
        val rootPath = server.rootPath
        val normalizedCurrent = normalizeServerPathValue(current)
        val currentId = nodeId(focusedProviderId, normalizedCurrent)

        if (normalizedCurrent == rootPath) {
            expandedIds.remove(currentId)
            return rootPath
        }

        expandedIds.remove(currentId)
        val lastSlash = normalizedCurrent.lastIndexOf('/')
        val rawParent = if (lastSlash <= 0) "/" else normalizedCurrent.substring(0, lastSlash)
        val target = if (isWithinRoot(rawParent, rootPath)) rawParent else rootPath
        focusedTargetPath = target
        return target
    }

    fun findVolumeForPath(path: String?): StorageVolumeInfo? {
        if (path == null) return volumes.firstOrNull()
        return findMatchingVolumeForPath(path) ?: volumes.firstOrNull()
    }

    fun activeVolumeForFocus(): StorageVolumeInfo? {
        if (focusedProviderId != providerId) return null
        return findVolumeForPath(focusedTargetPath)
    }

    private fun findMatchingVolumeForPath(path: String): StorageVolumeInfo? {
        val normalized = normalizePath(path)
        return volumes
            .sortedByDescending { it.rootPath.length }
            .firstOrNull { vol ->
                val root = normalizePath(vol.rootPath)
                normalized == root || normalized.startsWith("$root/")
            }
    }

    private fun findServerRoot(targetProviderId: String): ServerRootInfo? {
        return serverRoots.firstOrNull { it.providerId == targetProviderId }
    }

    fun getFocusedDirChildCount(): Pair<Int, Int>? {
        val focusedId = focusedNodeId() ?: return null
        val children = childrenByNodeId[focusedId] ?: return null
        val dirs = children.count { it.isDirectory }
        val files = children.size - dirs
        return dirs to files
    }

    fun buildBreadcrumbs(): List<BreadcrumbSegment> {
        val focused = focusedTargetPath ?: return emptyList()

        if (focusedProviderId == providerId) {
            val volume = findVolumeForPath(focused) ?: return emptyList()
            val rootPath = normalizePath(volume.rootPath)
            val normalizedFocused = normalizePath(focused)

            val segments = mutableListOf(
                BreadcrumbSegment(
                    label = volume.label,
                    path = rootPath,
                    isRoot = true
                )
            )

            if (normalizedFocused == rootPath || !normalizedFocused.startsWith("$rootPath/")) {
                return segments
            }

            val relative = normalizedFocused.removePrefix("$rootPath/")
            var runningPath = rootPath
            for (part in relative.split('/').filter { it.isNotEmpty() }) {
                runningPath = "$runningPath/$part"
                segments.add(
                    BreadcrumbSegment(
                        label = part,
                        path = runningPath,
                        isRoot = false
                    )
                )
            }
            return segments
        }

        val server = findServerRoot(focusedProviderId) ?: return emptyList()
        val rootPath = server.rootPath
        val normalizedFocused = normalizeServerPathValue(focused)

        val segments = mutableListOf(
            BreadcrumbSegment(
                label = server.displayUri(rootPath),
                path = rootPath,
                isRoot = true,
                providerId = server.providerId
            )
        )

        if (normalizedFocused == rootPath || !isWithinRoot(normalizedFocused, rootPath)) {
            return segments
        }

        val relative = if (rootPath == "/") {
            normalizedFocused.removePrefix("/")
        } else {
            normalizedFocused.removePrefix("$rootPath/")
        }

        var runningPath = rootPath
        for (part in relative.split('/').filter { it.isNotEmpty() }) {
            runningPath = if (runningPath == "/") "/$part" else "$runningPath/$part"
            segments.add(
                BreadcrumbSegment(
                    label = part,
                    path = runningPath,
                    isRoot = false,
                    providerId = server.providerId
                )
            )
        }
        return segments
    }

    fun flatten(): List<TreeNodeUiState> {
        val result = ArrayList<TreeNodeUiState>(rootFiles.size + serverRootFiles.size + 16)
        // id node fokus dihitung SEKALI (bukan dinormalisasi ulang per node).
        val focusedId = focusedNodeId()
        for (root in rootFiles) {
            appendNodeRecursively(file = root, depth = 0, out = result, focusedId = focusedId)
        }
        for (serverRoot in serverRootFiles) {
            appendNodeRecursively(file = serverRoot, depth = 0, out = result, focusedId = focusedId)
        }
        return result
    }

    fun findNodeIndexByPath(path: String, providerId: String = focusedProviderId): Int {
        val targetId = nodeId(providerId, path)
        return flatten().indexOfFirst { it.id == targetId }
    }

    fun nodeId(file: VfsFile): String = nodeId(file.providerId, file.path)

    fun nodeId(path: String): String = nodeId(providerId, path)

    fun nodeId(providerId: String, path: String): String {
        return "$providerId:${normalizePathForProvider(path, providerId)}"
    }

    private fun focusedNodeId(): String? {
        val focused = focusedTargetPath ?: return null
        return nodeId(focusedProviderId, focused)
    }

    private fun appendNodeRecursively(
        file: VfsFile,
        depth: Int,
        out: MutableList<TreeNodeUiState>,
        focusedId: String?
    ) {
        val id = nodeId(file)
        val expanded = expandedIds.contains(id)
        // Sama persis dengan pembandingan (providerId, path ternormalisasi) lama: id = "providerId:pathTernormalisasi".
        val focused = focusedId != null && id == focusedId

        out.add(
            TreeNodeUiState(
                id = id,
                file = file,
                depth = depth,
                isExpanded = expanded,
                isLoadingChildren = loadingIds.contains(id),
                isSelected = selectedIds.contains(id),
                isFocusedTarget = focused
            )
        )

        if (file.isDirectory && expanded) {
            val children = childrenByNodeId[id] ?: return
            for (child in children) {
                appendNodeRecursively(file = child, depth = depth + 1, out = out, focusedId = focusedId)
            }
        }
    }

    private fun normalizePathForProvider(path: String, targetProviderId: String): String {
        return if (targetProviderId == providerId) {
            normalizePath(path)
        } else {
            normalizeServerPathValue(path)
        }
    }

    private fun isWithinRoot(candidate: String, rootPath: String): Boolean {
        if (rootPath == "/") return candidate.startsWith("/")
        return candidate == rootPath || candidate.startsWith("$rootPath/")
    }

    private fun normalizePath(path: String): String {
        if (path == "/") return "/"
        return path.trimEnd('/')
    }

    companion object {
        val FILE_COMPARATOR: Comparator<VfsFile> =
            compareByDescending<VfsFile> { it.isDirectory }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    }
}
