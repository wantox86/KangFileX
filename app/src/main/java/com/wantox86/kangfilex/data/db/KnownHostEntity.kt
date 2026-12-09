package com.wantox86.kangfilex.data.db

import androidx.room.Entity
import com.wantox86.kangfilex.data.ssh.KnownHost

@Entity(tableName = "known_hosts", primaryKeys = ["host", "port", "keyType"])
data class KnownHostEntity(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprintSha256: String,
    val trustedAt: Long
)

fun KnownHostEntity.toModel(): KnownHost =
    KnownHost(host, port, keyType, fingerprintSha256, trustedAt)

fun KnownHost.toEntity(): KnownHostEntity =
    KnownHostEntity(host, port, keyType, fingerprintSha256, trustedAt)
