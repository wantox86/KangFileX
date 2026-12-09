package com.wantox86.kangfilex.data.ssh

import com.wantox86.kangfilex.data.db.KnownHostDao
import com.wantox86.kangfilex.data.db.toEntity
import com.wantox86.kangfilex.data.db.toModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomKnownHostStore(private val dao: KnownHostDao) : KnownHostStore {
    override fun findByHostPort(host: String, port: Int): List<KnownHost> =
        dao.findByHostPort(host, port).map { it.toModel() }

    override fun replaceAll(entry: KnownHost) = dao.replaceAll(entry.toEntity())

    override fun remove(host: String, port: Int, keyType: String) = dao.delete(host, port, keyType)

    override fun observeAll(): Flow<List<KnownHost>> =
        dao.observeAll().map { list -> list.map { it.toModel() } }
}
