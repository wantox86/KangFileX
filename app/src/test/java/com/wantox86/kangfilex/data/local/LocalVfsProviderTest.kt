package com.wantox86.kangfilex.data.local

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class LocalVfsProviderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun connectDisconnectAndIsConnected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(ioDispatcher = dispatcher)

        assertTrue(provider.isConnected())
        provider.disconnect()
        assertFalse(provider.isConnected())
        assertTrue(provider.connect().isSuccess)
        assertTrue(provider.isConnected())
    }

    @Test
    fun listFilesSortsFoldersFirstCaseInsensitiveAndCountsDirectChildren() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(ioDispatcher = dispatcher)

        val root = tempFolder.newFolder("root")
        val dirBeta = File(root, "beta").apply { mkdir() }
        File(dirBeta, "sub1").mkdir()
        File(dirBeta, "doc1.txt").writeText("hello")
        File(dirBeta, "doc2.txt").writeText("world")

        File(root, "Alpha").mkdir()
        File(root, "zeta.txt").writeText("12345")
        File(root, "Apple.apk").writeText("123")

        val result = provider.listFiles(root.absolutePath)
        assertTrue(result.isSuccess)
        val items = result.getOrThrow()

        assertEquals(listOf("Alpha", "beta", "Apple.apk", "zeta.txt"), items.map { it.name })
        assertTrue(items[0].isDirectory)
        assertTrue(items[1].isDirectory)
        assertFalse(items[2].isDirectory)
        assertFalse(items[3].isDirectory)

        // KF-31: listing awal tak lagi menghitung anak subfolder (lazy lewat countChildren)
        val betaItem = items[1]
        assertNull(betaItem.childDirCount)
        assertNull(betaItem.childFileCount)
        assertEquals(1 to 2, provider.countChildren(dirBeta.absolutePath))
        assertEquals(5L, items[3].size)
    }

    @Test
    fun createDirectoryExistsRenameAndDelete() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(ioDispatcher = dispatcher)

        val nestedDir = File(tempFolder.root, "parent/child").absolutePath
        assertFalse(provider.exists(nestedDir))

        assertTrue(provider.createDirectory(nestedDir).isSuccess)
        assertTrue(provider.exists(nestedDir))

        val renamedDir = File(tempFolder.root, "parent/child_renamed").absolutePath
        assertTrue(provider.rename(nestedDir, renamedDir).isSuccess)
        assertFalse(provider.exists(nestedDir))
        assertTrue(provider.exists(renamedDir))

        // Add a file inside so non-recursive delete fails
        val innerFile = File(renamedDir, "note.txt").absolutePath
        provider.openOutputStream(innerFile, overwrite = false).use { it.write("hi".toByteArray()) }

        assertTrue(provider.delete(renamedDir, recursive = false).isFailure)
        assertTrue(provider.exists(renamedDir))

        assertTrue(provider.delete(renamedDir, recursive = true).isSuccess)
        assertFalse(provider.exists(renamedDir))
    }

    @Test
    fun streamReadWriteAndOverwriteGuard() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(ioDispatcher = dispatcher)

        val filePath = File(tempFolder.root, "sub/data.bin").absolutePath
        provider.openOutputStream(filePath, overwrite = false).use { out ->
            out.write("KangFileX-v1".toByteArray())
        }

        val read1 = provider.openInputStream(filePath).use { it.readBytes().decodeToString() }
        assertEquals("KangFileX-v1", read1)

        var threwOnNoOverwrite = false
        try {
            provider.openOutputStream(filePath, overwrite = false).close()
        } catch (_: IOException) {
            threwOnNoOverwrite = true
        }
        assertTrue(threwOnNoOverwrite)

        provider.openOutputStream(filePath, overwrite = true).use { out ->
            out.write("KangFileX-v2".toByteArray())
        }
        val read2 = provider.openInputStream(filePath).use { it.readBytes().decodeToString() }
        assertEquals("KangFileX-v2", read2)
    }

    @Test
    fun renameCaseOnlySucceedsAndUpdatesFileName() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(ioDispatcher = dispatcher)

        val dir = tempFolder.newFolder("case_only_rename")
        val source = File(dir, "a").apply { writeText("hello-case") }
        val dest = File(dir, "A")

        val result = provider.rename(source.absolutePath, dest.absolutePath)
        assertTrue(result.isSuccess)
        assertTrue(dest.exists())
        assertEquals("hello-case", dest.readText())

        val names = dir.listFiles()?.map { it.name }.orEmpty()
        assertTrue(names.contains("A"))
        assertFalse(names.contains("a"))
    }

    @Test
    fun renameCaseOnlyRejectsDistinctExistingFileOnCaseSensitiveFilesystem() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(ioDispatcher = dispatcher)

        val dir = tempFolder.newFolder("case_sensitive_collision")
        val source = File(dir, "a").apply { writeText("lower-content") }
        val dest = File(dir, "A")

        Assume.assumeFalse("Filesystem is case-insensitive", dest.exists())
        dest.writeText("upper-content")
        Assume.assumeFalse(
            "Filesystem treats 'a' and 'A' as the same file",
            Files.isSameFile(source.toPath(), dest.toPath())
        )

        val result = provider.rename(source.absolutePath, dest.absolutePath)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(source.exists())
        assertEquals("lower-content", source.readText())
        assertTrue(dest.exists())
        assertEquals("upper-content", dest.readText())
    }

    @Test
    fun renameCaseOnlyRollsBackWhenSecondStepFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                if (to.name == "A") false else from.renameTo(to)
            }
        )

        val dir = tempFolder.newFolder("case_only_rollback")
        val source = File(dir, "a").apply { writeText("x") }
        val dest = File(dir, "A")
        Assume.assumeTrue("Filesystem is case-insensitive", dest.exists())

        val result = provider.rename(source.absolutePath, dest.absolutePath)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)

        val names = dir.list().orEmpty().toList()
        assertTrue(names.contains("a"))
        assertFalse(names.any { it.startsWith(".kfx-rename-") })
        assertEquals("x", source.readText())
    }

    @Test
    fun renameCaseOnlyUsesTwoStepRenameOnCaseInsensitiveFilesystem() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recordedSteps = mutableListOf<Pair<String, String>>()
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                recordedSteps += from.name to to.name
                from.renameTo(to)
            }
        )

        val dir = tempFolder.newFolder("case_only_two_step_success")
        val source = File(dir, "a").apply { writeText("two-step") }
        val dest = File(dir, "A")
        Assume.assumeTrue("Filesystem is case-insensitive", dest.exists())

        val result = provider.rename(source.absolutePath, dest.absolutePath)
        assertTrue(result.isSuccess)
        assertEquals(2, recordedSteps.size)
        assertEquals("a", recordedSteps[0].first)
        assertTrue(recordedSteps[0].second.startsWith(".kfx-rename-"))
        assertEquals(recordedSteps[0].second, recordedSteps[1].first)
        assertEquals("A", recordedSteps[1].second)

        val names = dir.list().orEmpty().toList()
        assertTrue(names.contains("A"))
        assertFalse(names.contains("a"))
        assertFalse(names.any { it.startsWith(".kfx-rename-") })
        assertEquals("two-step", dest.readText())
    }

    @Test
    fun renameCaseOnlyFailsWhenFilesystemNameDoesNotChange() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                if (to.name == "A") true else from.renameTo(to)
            }
        )

        val dir = tempFolder.newFolder("case_only_verify_fail")
        val source = File(dir, "a").apply { writeText("verify-content") }
        val dest = File(dir, "A")
        Assume.assumeTrue("Filesystem is case-insensitive", dest.exists())

        val result = provider.rename(source.absolutePath, dest.absolutePath)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)

        val files = dir.listFiles().orEmpty()
        assertTrue(files.any { it.isFile && it.readText() == "verify-content" })
    }

    @Test
    fun renameCaseOnlyRejectsSymlinkDestinationOnCaseSensitiveFilesystem() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(ioDispatcher = dispatcher)

        val dir = tempFolder.newFolder("case_sensitive_symlink_collision")
        val source = File(dir, "a").apply { writeText("t") }
        val dest = File(dir, "A")

        Assume.assumeFalse("Filesystem is case-insensitive", dest.exists())
        try {
            Files.createSymbolicLink(dest.toPath(), source.toPath())
        } catch (e: Throwable) {
            Assume.assumeNoException("Symbolic links are not supported", e)
        }

        val result = provider.rename(source.absolutePath, dest.absolutePath)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(source.exists())
        assertEquals("t", source.readText())
        assertTrue(Files.isSymbolicLink(dest.toPath()))
    }

    @Test
    fun renameCaseOnlyDirectRollbackSucceedsWhenStep2Fails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("direct_case_only_rollback_success")
        val source = File(dir, "alpha.txt").apply { writeText("rollback-ok") }
        val dest = File(dir, "ALPHA.txt")
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                if (to.name == dest.name) false else from.renameTo(to)
            }
        )

        val result = runCatching { provider.renameCaseOnly(source, dest) }
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull()
        assertTrue(ex is IOException)
        assertTrue(ex?.message.orEmpty().contains("restored"))

        val names = dir.list().orEmpty().toList()
        assertTrue(names.contains("alpha.txt"))
        assertFalse(names.any { it.startsWith(".kfx-rename-") })
        assertEquals("rollback-ok", source.readText())
    }

    @Test
    fun renameCaseOnlyDirectReportsTempNameWhenRollbackFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("direct_case_only_rollback_fail")
        val source = File(dir, "alpha.txt").apply { writeText("rollback-fail") }
        val dest = File(dir, "ALPHA.txt")
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                if (to.name == dest.name || to == source) false else from.renameTo(to)
            }
        )

        val result = runCatching { provider.renameCaseOnly(source, dest) }
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull()
        assertTrue(ex is IOException)

        val names = dir.list().orEmpty().toList()
        val tempNames = names.filter { it.startsWith(".kfx-rename-") }
        assertEquals(1, tempNames.size)
        val tempName = tempNames.single()

        val message = ex?.message.orEmpty()
        assertTrue(message.contains(tempName))
        assertFalse(message.contains("restored original name"))
        assertEquals("rollback-fail", File(dir, tempName).readText())
    }

    @Test
    fun renameCaseOnlyDirectRestoresSourceWhenStep2IsNoOp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("direct_case_only_verify_fail_restore")
        val source = File(dir, "alpha.txt").apply { writeText("noop-restore") }
        val dest = File(dir, "ALPHA.txt")
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                if (to.name == dest.name) true else from.renameTo(to)
            }
        )

        val result = runCatching { provider.renameCaseOnly(source, dest) }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)

        val names = dir.list().orEmpty().toList()
        assertTrue(names.contains("alpha.txt"))
        assertFalse(names.any { it.startsWith(".kfx-rename-") })
        assertEquals("noop-restore", source.readText())
    }

    @Test
    fun renameCaseOnlyDirectReportsTempNameWhenStep2IsNoOpAndRestoreFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("direct_case_only_verify_fail_restore_fail")
        val source = File(dir, "alpha.txt").apply { writeText("noop-restore-fail") }
        val dest = File(dir, "ALPHA.txt")
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                when {
                    to.name == dest.name -> true
                    to == source -> false
                    else -> from.renameTo(to)
                }
            }
        )

        val result = runCatching { provider.renameCaseOnly(source, dest) }
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull()
        assertTrue(ex is IOException)

        val names = dir.list().orEmpty().toList()
        val tempNames = names.filter { it.startsWith(".kfx-rename-") }
        assertEquals(1, tempNames.size)
        val tempName = tempNames.single()

        val message = ex?.message.orEmpty()
        assertTrue(message.contains(tempName))
        assertFalse(message.contains("restored original name"))
        assertEquals("noop-restore-fail", File(dir, tempName).readText())
    }

    @Test
    fun renameCaseOnlyDoesNotClaimRestoredWhenRestoreRenameLiesWithoutEffect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = tempFolder.newFolder("direct_case_only_restore_lies")
        val source = File(dir, "alpha.txt").apply { writeText("restore-lies") }
        val dest = File(dir, "ALPHA.txt")
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                when {
                    to.name == dest.name -> true
                    to == source -> true // klaim sukses tanpa memindahkan apa pun
                    else -> from.renameTo(to)
                }
            }
        )

        val result = runCatching { provider.renameCaseOnly(source, dest) }
        assertTrue(result.isFailure)
        val ex = result.exceptionOrNull()
        assertTrue(ex is IOException)

        val tempNames = dir.list().orEmpty().filter { it.startsWith(".kfx-rename-") }
        assertEquals(1, tempNames.size)
        val message = ex?.message.orEmpty()
        assertTrue(message.contains(tempNames.single()))
        assertFalse(message.contains("restored original name"))
        assertEquals("restore-lies", File(dir, tempNames.single()).readText())
    }

    @Test
    fun renameCaseOnlyFailsAndRestoresWhenDestinationIsHardLink() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = LocalVfsProvider(ioDispatcher = dispatcher)

        val dir = tempFolder.newFolder("case_only_hardlink")
        val source = File(dir, "alpha.txt").apply { writeText("hardlink-data") }
        val dest = File(dir, "ALPHA.txt")

        Assume.assumeTrue("Filesystem supports distinct case names", !dest.exists())
        try {
            Files.createLink(dest.toPath(), source.toPath())
        } catch (e: Throwable) {
            Assume.assumeNoException("Hard links are not supported", e)
        }

        val result = provider.rename(source.absolutePath, dest.absolutePath)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)

        val names = dir.list().orEmpty().toList()
        assertTrue(names.contains("alpha.txt"))
        assertTrue(names.contains("ALPHA.txt"))
        assertFalse(names.any { it.startsWith(".kfx-rename-") })
        assertEquals("hardlink-data", source.readText())
        assertEquals("hardlink-data", dest.readText())
    }

    @Test
    fun renameCaseOnlyDirectDirectoryPreservesContents() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recordedSteps = mutableListOf<Pair<String, String>>()
        val provider = LocalVfsProvider(
            ioDispatcher = dispatcher,
            renameOp = { from, to ->
                recordedSteps += from.name to to.name
                from.renameTo(to)
            }
        )

        val dir = tempFolder.newFolder("direct_case_only_dir")
        val sourceDir = File(dir, "folder").apply { mkdir() }
        File(sourceDir, "inside.txt").writeText("inside-content")
        val destDir = File(dir, "FOLDER")

        provider.renameCaseOnly(sourceDir, destDir)

        assertEquals(2, recordedSteps.size)
        assertEquals("folder", recordedSteps[0].first)
        assertTrue(recordedSteps[0].second.startsWith(".kfx-rename-"))
        assertEquals(recordedSteps[0].second, recordedSteps[1].first)
        assertEquals("FOLDER", recordedSteps[1].second)

        val names = dir.list().orEmpty().toList()
        assertTrue(names.contains("FOLDER"))
        assertFalse(names.contains("folder"))
        assertFalse(names.any { it.startsWith(".kfx-rename-") })
        assertTrue(destDir.isDirectory)
        val innerFile = File(destDir, "inside.txt")
        assertTrue(innerFile.exists())
        assertEquals("inside-content", innerFile.readText())
    }
}
