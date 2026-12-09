package com.wantox86.kangfilex.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDatabaseMigrationTest {

    @Test
    fun migrationRangeIs1To2() {
        assertEquals(1, AppDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, AppDatabase.MIGRATION_1_2.endVersion)
    }

    @Test
    fun migrationCreatesKnownHostsTableWithCompositePrimaryKeyAndAllColumns() {
        val sql = AppDatabase.MIGRATION_1_2_SQL.joinToString(" ")
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS `known_hosts`"))
        for (col in listOf("`host` TEXT NOT NULL", "`port` INTEGER NOT NULL", "`keyType` TEXT NOT NULL",
            "`fingerprintSha256` TEXT NOT NULL", "`trustedAt` INTEGER NOT NULL")) {
            assertTrue("kolom hilang: $col", sql.contains(col))
        }
        assertTrue(sql.contains("PRIMARY KEY(`host`, `port`, `keyType`)"))
    }

    @Test
    fun migrationNeverTouchesServersTable() {
        val sql = AppDatabase.MIGRATION_1_2_SQL.joinToString(" ").lowercase()
        assertFalse(sql.contains("servers"))
        assertFalse(sql.contains("drop "))
        assertFalse(sql.contains("delete "))
    }

    @Test
    fun entityMappingRoundTrips() {
        val e = KnownHostEntity("h", 22, "ssh-ed25519", "SHA256:x", 5L)
        assertEquals(e, e.toModel().toEntity())
    }
}
