package com.wantox86.kangfilex.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
abstract class KnownHostDao {

    @Query("SELECT * FROM known_hosts ORDER BY host ASC, port ASC, keyType ASC")
    abstract fun observeAll(): Flow<List<KnownHostEntity>>

    /** BLOCKING: hanya dari thread I/O (dipanggil dari thread JSch). */
    @Query("SELECT * FROM known_hosts WHERE host = :host AND port = :port")
    abstract fun findByHostPort(host: String, port: Int): List<KnownHostEntity>

    @Query("DELETE FROM known_hosts WHERE host = :host AND port = :port")
    abstract fun deleteByHostPort(host: String, port: Int)

    @Query("DELETE FROM known_hosts WHERE host = :host AND port = :port AND keyType = :keyType")
    abstract fun delete(host: String, port: Int, keyType: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun insert(entity: KnownHostEntity)

    @Transaction
    open fun replaceAll(entity: KnownHostEntity) {
        deleteByHostPort(entity.host, entity.port)
        insert(entity)
    }
}
