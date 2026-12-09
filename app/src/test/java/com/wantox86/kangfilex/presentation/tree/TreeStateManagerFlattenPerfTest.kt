package com.wantox86.kangfilex.presentation.tree

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Benchmark JVM sederhana untuk `flatten()` pada folder 1.000+ node. Sengaja TIDAK memakai angka rapuh:
 * (1) kebenaran/urutan/kunci unik, (2) batas waktu sangat longgar, (3) skala mendekati linear (rasio 10x data
 * tidak boleh > 40x waktu, mendeteksi kompleksitas kuadratik / alokasi per-node yang mahal).
 */
class TreeStateManagerFlattenPerfTest {

    private val volume = StorageVolumeInfo("v", "Internal", "/storage/emulated/0", 100L, 10L, 90L)
    private val sftp = ServerConfig(
        id = "sftp-1", label = "SFTP", protocol = ProtocolType.SFTP,
        host = "h.example.test", port = 22, rootPath = "/srv"
    )

    private fun children(providerId: String, parent: String, n: Int) = (0 until n).map { i ->
        val dir = i % 5 == 0
        VfsFile(
            name = "item-%05d".format(i),
            path = "$parent/item-%05d".format(i),
            isDirectory = dir,
            size = if (dir) 0L else 1234L + i,
            lastModified = 1_700_000_000_000L + i,
            providerId = providerId
        )
    }

    private fun managerWith(n: Int, server: Boolean): TreeStateManager {
        val m = TreeStateManager("local")
        m.setVolumes(listOf(volume))
        m.setServerRoots(listOf(ServerRootInfo(sftp)))
        val (pid, root) = if (server) "sftp-1" to "/srv" else "local" to volume.rootPath
        val rootId = m.nodeId(pid, root)
        m.setExpanded(rootId, true)
        m.setChildren(rootId, children(pid, root, n))
        m.setFocusedTarget(root + "/item-00010", pid)
        return m
    }

    private fun timeFlatten(m: TreeStateManager, reps: Int): Long {
        // warm-up JIT berbasis waktu (supaya hasil tak bergantung urutan tes / seberapa cepat JIT matang)
        val warmUntil = System.nanoTime() + 700_000_000L
        while (System.nanoTime() < warmUntil) m.flatten()
        val t0 = System.nanoTime()
        repeat(reps) { m.flatten() }
        return (System.nanoTime() - t0) / reps
    }

    @Test
    fun flatten5000NodesIsCorrectAndFast_server() {
        val m = managerWith(5_000, server = true)
        val nodes = m.flatten()
        // 1 root lokal + 1 root server + 5.000 anak
        assertEquals(5_002, nodes.size)
        assertEquals("keys harus unik & stabil", nodes.size, nodes.map { it.id }.toSet().size)
        assertEquals(1, nodes.count { it.isFocusedTarget })
        val perCall = timeFlatten(m, reps = 20)
        println("PERF flatten(5000 server nodes) = ${perCall / 1_000} us/call")
        assertTrue("flatten 5000 node terlalu lambat: ${perCall / 1_000_000} ms", perCall < 200_000_000L)
    }

    @Test
    fun flatten5000NodesIsCorrectAndFast_local() {
        val m = managerWith(5_000, server = false)
        val nodes = m.flatten()
        assertEquals(5_002, nodes.size)
        assertEquals(nodes.size, nodes.map { it.id }.toSet().size)
        assertEquals(1, nodes.count { it.isFocusedTarget })
        val perCall = timeFlatten(m, reps = 20)
        println("PERF flatten(5000 local nodes) = ${perCall / 1_000} us/call")
        assertTrue(perCall < 200_000_000L)
    }

    @Test
    fun flattenScalesRoughlyLinearly() {
        val small = managerWith(1_000, server = true)
        val large = managerWith(10_000, server = true)
        val tSmall = timeFlatten(small, reps = 30).coerceAtLeast(1L)
        val tLarge = timeFlatten(large, reps = 30)
        println("PERF scale 1k=${tSmall / 1_000}us 10k=${tLarge / 1_000}us ratio=${tLarge / tSmall}")
        assertTrue("rasio waktu ${tLarge / tSmall}x untuk 10x data (harapan ~10x)", tLarge / tSmall < 40L)
    }

    /**
     * Regresi relatif (tahan beban mesin): path server dulu ~12-45x lebih lambat dari lokal (revert parsial: ~6x) karena Regex+trim dibuat
     * per node di tiap flatten(). Setelah jalur cepat, selisihnya kecil (satu digit).
     */
    @Test
    fun serverPathsAreNotDisproportionatelySlowerThanLocal() {
        val server = managerWith(5_000, server = true)
        val local = managerWith(5_000, server = false)
        val tServer = timeFlatten(server, reps = 30).coerceAtLeast(1L)
        val tLocal = timeFlatten(local, reps = 30).coerceAtLeast(1L)
        println("PERF ratio server/local = ${tServer.toDouble() / tLocal}")
        assertTrue("server ${tServer / 1000}us vs lokal ${tLocal / 1000}us", tServer < tLocal * 4)
    }

    @Test
    fun flattenKeepsOrderFocusAndExpansion() {
        val m = managerWith(50, server = true)
        val nodes = m.flatten()
        val names = nodes.drop(2).map { it.file.name }
        // direktori dulu (urut nama), lalu file (urut nama)
        val sorted = names.sortedWith(
            compareByDescending<String> { n -> nodes.first { it.file.name == n }.file.isDirectory }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it }
        )
        assertEquals(sorted, names)
        val focused = nodes.single { it.isFocusedTarget }
        assertEquals("item-00010", focused.file.name)
        assertEquals(1, focused.depth)
    }

    @Test
    fun applyChildCountsFillsLazilyWithoutReorderingAndStopsWhenNodeGone() {
        val m = managerWith(10, server = false)
        val rootId = m.nodeId("local", volume.rootPath)
        val target = children("local", volume.rootPath, 10).first { it.isDirectory }
        val ok = m.applyChildCounts(rootId, mapOf(target.path to (3 to 4)))
        assertTrue(ok)
        val updated = m.flatten().first { it.file.path == target.path }
        assertEquals(3, updated.file.childDirCount)
        assertEquals(4, updated.file.childFileCount)
        m.collapse(rootId)
        m.invalidateCollapsedChildren()
        assertEquals(false, m.applyChildCounts(rootId, mapOf(target.path to (1 to 1))))
    }
}
