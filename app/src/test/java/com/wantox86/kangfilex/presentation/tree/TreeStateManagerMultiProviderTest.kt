package com.wantox86.kangfilex.presentation.tree

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.presentation.model.BreadcrumbSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeStateManagerMultiProviderTest {

    private val internalVolume = StorageVolumeInfo(
        id = "local_internal",
        label = "Internal Storage",
        rootPath = "/storage/emulated/0",
        totalBytes = 100_000L,
        usedBytes = 40_000L,
        availableBytes = 60_000L
    )

    private val smbConfig1 = ServerConfig(
        id = "smb-1",
        label = "NAS Kantor",
        protocol = ProtocolType.SMB,
        host = "192.168.1.5",
        port = 445,
        rootPath = "/",
        shareName = "Share"
    )

    private val smbConfig2 = ServerConfig(
        id = "smb-2",
        label = "NAS Rumah",
        protocol = ProtocolType.SMB,
        host = "192.168.1.6",
        port = 445,
        rootPath = "/",
        shareName = "Media"
    )

    private val ftpConfig = ServerConfig(
        id = "ftp-1",
        label = "FTP Publik",
        protocol = ProtocolType.FTP,
        host = "ftp.example.test",
        port = 21,
        rootPath = "/pub"
    )

    private fun dir(providerId: String, path: String, name: String) = VfsFile(
        name = name,
        path = path,
        isDirectory = true,
        size = 0L,
        lastModified = 0L,
        providerId = providerId
    )

    private fun file(providerId: String, path: String, name: String, size: Long = 100L) = VfsFile(
        name = name,
        path = path,
        isDirectory = false,
        size = size,
        lastModified = 1000L,
        providerId = providerId
    )

    @Test
    fun serverRootsAppearAfterLocalRootsAndSamePathServersDoNotCollide() {
        val manager = TreeStateManager("local")
        manager.setVolumes(listOf(internalVolume))
        manager.setServerRoots(
            listOf(
                ServerRootInfo(smbConfig1),
                ServerRootInfo(smbConfig2),
                ServerRootInfo(ftpConfig)
            )
        )

        assertTrue(manager.hasServerRoot("smb-1"))
        assertTrue(manager.hasServerRoot("smb-2"))
        assertTrue(manager.hasServerRoot("ftp-1"))
        assertFalse(manager.hasServerRoot("unknown"))
        assertEquals(3, manager.getServerRoots().size)

        val initialFlat = manager.flatten()
        assertEquals(
            listOf("local:/storage/emulated/0", "smb-1:/", "smb-2:/", "ftp-1:/pub"),
            initialFlat.map { it.id }
        )
        assertEquals(listOf(0, 0, 0, 0), initialFlat.map { it.depth })

        // Expand smb-1:/ only; smb-2:/ must remain collapsed and independent
        val smb1RootId = manager.nodeId("smb-1", "/")
        val smb2RootId = manager.nodeId("smb-2", "/")
        manager.setExpanded(smb1RootId, true)
        manager.setChildren(smb1RootId, listOf(dir("smb-1", "/docs", "docs")))
        manager.setChildren(smb2RootId, listOf(dir("smb-2", "/movies", "movies")))

        assertTrue(manager.isExpanded(smb1RootId))
        assertFalse(manager.isExpanded(smb2RootId))

        val flatAfterExpand = manager.flatten()
        assertEquals(
            listOf("local:/storage/emulated/0", "smb-1:/", "smb-1:/docs", "smb-2:/", "ftp-1:/pub"),
            flatAfterExpand.map { it.id }
        )
        assertEquals(listOf(0, 0, 1, 0, 0), flatAfterExpand.map { it.depth })
    }

    @Test
    fun expandAndSetChildrenOnServerOrdersFoldersFirstAndFocusMatchesProviderAndPath() {
        val localRootVolume = StorageVolumeInfo(
            id = "local_root",
            label = "Root",
            rootPath = "/",
            totalBytes = 100_000L,
            usedBytes = 10_000L,
            availableBytes = 90_000L
        )
        val manager = TreeStateManager("local")
        manager.setVolumes(listOf(localRootVolume))
        manager.setServerRoots(listOf(ServerRootInfo(smbConfig1)))

        val smbRootId = manager.nodeId("smb-1", "/")
        val docsId = manager.nodeId("smb-1", "/docs")
        manager.setExpanded(smbRootId, true)
        manager.setChildren(
            smbRootId,
            listOf(
                file("smb-1", "/readme.txt", "readme.txt"),
                dir("smb-1", "/docs", "docs"),
                dir("smb-1", "/Alpha", "Alpha")
            )
        )
        manager.setExpanded(docsId, true)
        manager.setChildren(
            docsId,
            listOf(file("smb-1", "/docs/spec.pdf", "spec.pdf"))
        )

        // Focus server root "/" — must NOT mark local root "/" as focused
        manager.setFocusedTarget("/", "smb-1")

        val flat = manager.flatten()
        assertEquals(
            listOf("Root", "NAS Kantor", "Alpha", "docs", "spec.pdf", "readme.txt"),
            flat.map { it.file.name }
        )
        assertEquals(listOf(0, 0, 1, 1, 2, 1), flat.map { it.depth })

        // Server root metadata counts updated by setChildren
        val smbRootNode = flat[1]
        assertEquals(2, smbRootNode.file.childDirCount)
        assertEquals(1, smbRootNode.file.childFileCount)

        // isFocusedTarget is true ONLY for smb-1:/, false for local:/
        assertFalse(flat[0].isFocusedTarget)
        assertTrue(flat[1].isFocusedTarget)
        assertEquals(1, manager.findNodeIndexByPath("/"))
        assertEquals(0, manager.findNodeIndexByPath("/", "local"))
    }

    @Test
    fun buildBreadcrumbsForSmbFtpAndLocal() {
        val manager = TreeStateManager("local")
        manager.setVolumes(listOf(internalVolume))
        manager.setServerRoots(listOf(ServerRootInfo(smbConfig1), ServerRootInfo(ftpConfig)))

        // Local breadcrumbs keep providerId == null
        manager.setFocusedTarget("/storage/emulated/0/Download")
        val localCrumbs = manager.buildBreadcrumbs()
        assertEquals(
            listOf(
                BreadcrumbSegment("Internal Storage", "/storage/emulated/0", isRoot = true, providerId = null),
                BreadcrumbSegment("Download", "/storage/emulated/0/Download", isRoot = false, providerId = null)
            ),
            localCrumbs
        )
        assertTrue(localCrumbs.all { it.providerId == null })

        // SMB root "/" focused at "/docs/sub"
        manager.setFocusedTarget("/docs/sub", "smb-1")
        val smbCrumbs = manager.buildBreadcrumbs()
        assertEquals(
            listOf(
                BreadcrumbSegment("smb://192.168.1.5/Share", "/", isRoot = true, providerId = "smb-1"),
                BreadcrumbSegment("docs", "/docs", isRoot = false, providerId = "smb-1"),
                BreadcrumbSegment("sub", "/docs/sub", isRoot = false, providerId = "smb-1")
            ),
            smbCrumbs
        )

        // FTP root "/pub" focused at "/pub/a"
        manager.setFocusedTarget("/pub/a", "ftp-1")
        val ftpCrumbs = manager.buildBreadcrumbs()
        assertEquals(
            listOf(
                BreadcrumbSegment("ftp://ftp.example.test:21/pub", "/pub", isRoot = true, providerId = "ftp-1"),
                BreadcrumbSegment("a", "/pub/a", isRoot = false, providerId = "ftp-1")
            ),
            ftpCrumbs
        )
    }

    @Test
    fun focusedDisplayUriAndActiveVolumeForFocusDifferBetweenLocalAndServer() {
        val manager = TreeStateManager("local")
        assertNull(manager.getFocusedDisplayUri())

        manager.setVolumes(listOf(internalVolume))
        manager.setServerRoots(listOf(ServerRootInfo(smbConfig1), ServerRootInfo(ftpConfig)))

        // Local focus
        manager.setFocusedTarget("/storage/emulated/0/Music")
        assertEquals("local", manager.getFocusedProviderId())
        assertEquals("/storage/emulated/0/Music", manager.getFocusedDisplayUri())
        assertEquals(internalVolume, manager.activeVolumeForFocus())

        // SMB focus
        manager.setFocusedTarget("/docs/sub", "smb-1")
        assertEquals("smb-1", manager.getFocusedProviderId())
        assertEquals("smb://192.168.1.5/Share/docs/sub", manager.getFocusedDisplayUri())
        assertNull(manager.activeVolumeForFocus())

        // FTP focus
        manager.setFocusedTarget("/pub/a", "ftp-1")
        assertEquals("ftp-1", manager.getFocusedProviderId())
        assertEquals("ftp://ftp.example.test:21/pub/a", manager.getFocusedDisplayUri())
        assertNull(manager.activeVolumeForFocus())

        // Updating local volumes must NOT disturb server focus
        manager.setVolumes(listOf(internalVolume))
        assertEquals("ftp-1", manager.getFocusedProviderId())
        assertEquals("/pub/a", manager.getFocusedPath())
    }

    @Test
    fun navigateUpOnServerRespectsServerRootBoundary() {
        val manager = TreeStateManager("local")
        manager.setVolumes(listOf(internalVolume))
        manager.setServerRoots(listOf(ServerRootInfo(smbConfig1), ServerRootInfo(ftpConfig)))

        // SMB: /docs/sub -> /docs -> / -> collapse root
        manager.setExpanded(manager.nodeId("smb-1", "/"), true)
        manager.setExpanded(manager.nodeId("smb-1", "/docs"), true)
        manager.setExpanded(manager.nodeId("smb-1", "/docs/sub"), true)
        manager.setFocusedTarget("/docs/sub", "smb-1")

        assertEquals("/docs", manager.navigateUp())
        assertFalse(manager.isExpanded(manager.nodeId("smb-1", "/docs/sub")))

        assertEquals("/", manager.navigateUp())
        assertFalse(manager.isExpanded(manager.nodeId("smb-1", "/docs")))
        assertTrue(manager.isExpanded(manager.nodeId("smb-1", "/")))

        assertEquals("/", manager.navigateUp())
        assertFalse(manager.isExpanded(manager.nodeId("smb-1", "/")))
        assertEquals("/", manager.getFocusedPath())
        assertEquals("smb-1", manager.getFocusedProviderId())

        // FTP with rootPath /pub must NOT navigate above /pub to /
        manager.setExpanded(manager.nodeId("ftp-1", "/pub"), true)
        manager.setExpanded(manager.nodeId("ftp-1", "/pub/a"), true)
        manager.setFocusedTarget("/pub/a", "ftp-1")

        assertEquals("/pub", manager.navigateUp())
        assertFalse(manager.isExpanded(manager.nodeId("ftp-1", "/pub/a")))
        assertTrue(manager.isExpanded(manager.nodeId("ftp-1", "/pub")))

        assertEquals("/pub", manager.navigateUp())
        assertFalse(manager.isExpanded(manager.nodeId("ftp-1", "/pub")))
        assertEquals("/pub", manager.getFocusedPath())
    }

    @Test
    fun removingFocusedExpandedSelectedServerCleansItsStateAndKeepsLocalStateIntact() {
        val manager = TreeStateManager("local")
        manager.setVolumes(listOf(internalVolume))
        manager.setServerRoots(listOf(ServerRootInfo(smbConfig1), ServerRootInfo(ftpConfig)))

        val localRootId = manager.nodeId("/storage/emulated/0")
        val localFile = file("local", "/storage/emulated/0/local.txt", "local.txt")
        manager.setExpanded(localRootId, true)
        manager.setChildren(localRootId, listOf(localFile))
        manager.toggleSelection(manager.nodeId(localFile))

        val smbRootId = manager.nodeId("smb-1", "/")
        val smbFile = file("smb-1", "/remote.txt", "remote.txt")
        manager.setExpanded(smbRootId, true)
        manager.setLoading(smbRootId, true)
        manager.setChildren(smbRootId, listOf(smbFile))
        manager.toggleSelection(manager.nodeId(smbFile))
        manager.setFocusedTarget("/", "smb-1")

        // Remove smb-1, keep ftp-1
        manager.setServerRoots(listOf(ServerRootInfo(ftpConfig)))

        assertFalse(manager.hasServerRoot("smb-1"))
        assertFalse(manager.isExpanded(smbRootId))
        assertFalse(manager.hasLoadedChildren(smbRootId))
        assertFalse(manager.getSelectedIds().contains(manager.nodeId(smbFile)))

        // Focus returned to first local volume with default provider
        assertEquals("local", manager.getFocusedProviderId())
        assertEquals("/storage/emulated/0", manager.getFocusedPath())

        // Local state remains untouched
        assertTrue(manager.isExpanded(localRootId))
        assertTrue(manager.hasLoadedChildren(localRootId))
        assertEquals(listOf(localFile), manager.getSelectedFiles())
    }

    @Test
    fun selectAllClearActionModeOnServerAndMixedSelectedFiles() {
        val manager = TreeStateManager("local")
        manager.setVolumes(listOf(internalVolume))
        manager.setServerRoots(listOf(ServerRootInfo(smbConfig1)))

        val localRootId = manager.nodeId("/storage/emulated/0")
        val localFile = file("local", "/storage/emulated/0/a.txt", "a.txt")
        manager.setExpanded(localRootId, true)
        manager.setChildren(localRootId, listOf(localFile))

        val smbRootId = manager.nodeId("smb-1", "/")
        val smbFile1 = file("smb-1", "/s1.txt", "s1.txt")
        val smbFile2 = file("smb-1", "/s2.txt", "s2.txt")
        manager.setExpanded(smbRootId, true)
        manager.setChildren(smbRootId, listOf(smbFile1, smbFile2))
        manager.setFocusedTarget("/", "smb-1")

        // Select one local file + one server file -> mixed selection, not all in focused server dir
        manager.toggleSelection(manager.nodeId(localFile))
        manager.toggleSelection(manager.nodeId(smbFile1))
        assertEquals(listOf(localFile, smbFile1), manager.getSelectedFiles())
        assertFalse(manager.isAllSelectedInFocusedDir())
        assertFalse(manager.isClearActionMode())

        // Select all in focused server dir -> adds remaining server file; now in Clear mode
        assertTrue(manager.toggleSelectAllOrClear())
        assertTrue(manager.isAllSelectedInFocusedDir())
        assertTrue(manager.isClearActionMode())
        assertEquals(listOf(localFile, smbFile1, smbFile2), manager.getSelectedFiles())

        // Toggle again -> clears all selections (both local & server)
        assertFalse(manager.toggleSelectAllOrClear())
        assertTrue(manager.getSelectedIds().isEmpty())
        assertFalse(manager.isClearActionMode())
    }

    @Test
    fun getExpandedNodesIncludesAllProvidersInInsertionOrder() {
        val manager = TreeStateManager("local")
        manager.setVolumes(listOf(internalVolume))
        manager.setServerRoots(listOf(ServerRootInfo(smbConfig1), ServerRootInfo(ftpConfig)))

        manager.setExpanded(manager.nodeId("local", "/storage/emulated/0"), true)
        manager.setExpanded(manager.nodeId("smb-1", "/"), true)
        manager.setExpanded(manager.nodeId("smb-1", "/docs"), true)
        manager.setExpanded(manager.nodeId("ftp-1", "/pub"), true)

        assertEquals(
            listOf(
                "local" to "/storage/emulated/0",
                "smb-1" to "/",
                "smb-1" to "/docs",
                "ftp-1" to "/pub"
            ),
            manager.getExpandedNodes()
        )
        // Legacy getExpandedPaths still returns only default provider paths
        assertEquals(listOf("/storage/emulated/0"), manager.getExpandedPaths())
    }
}
