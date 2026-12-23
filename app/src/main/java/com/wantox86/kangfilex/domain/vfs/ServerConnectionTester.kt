package com.wantox86.kangfilex.domain.vfs

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.FileNotFoundException
import java.util.UUID

sealed interface ServerTestResult {
    data object Success : ServerTestResult
    /** [canStillSave] false bila Simpan juga akan menolak konfigurasi ini. */
    data class Failure(
        val kind: ConnectionErrorKind,
        val message: String,
        val canStillSave: Boolean = true
    ) : ServerTestResult
}

class ServerConnectionTester(
    private val factory: VfsProviderFactory,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeoutMillis: Long = 25_000L
) {
    /**
     * Membuat provider sementara (config disalin dengan id unik "test-<uuid>" agar tidak bentrok
     * dengan registry), connect, lalu listFiles(root) sebagai bukti akses, kemudian SELALU
     * disconnect. Tidak mendaftarkan apa pun ke registry. Tidak menyimpan apa pun.
     */
    suspend fun test(config: ServerConfig, secret: String?): ServerTestResult {
        validateConfig(config)?.let { return it }

        return withContext(ioDispatcher) {
            val tempConfig = config.copy(id = "test-${UUID.randomUUID()}")
            var provider: VfsProvider? = null
            try {
                val activeProvider = try {
                    factory.create(tempConfig, secret)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: VfsConnectionException) {
                    return@withContext ServerTestResult.Failure(
                        kind = e.kind,
                        message = sanitizeMessage(
                            raw = e.message,
                            secret = secret,
                            fallback = VfsConnectionException.defaultMessage(e.kind)
                        )
                    )
                } catch (_: Throwable) {
                    return@withContext ServerTestResult.Failure(
                        kind = ConnectionErrorKind.UNKNOWN,
                        message = "Gagal terhubung ke server"
                    )
                }
                provider = activeProvider

                withTimeout(timeoutMillis) {
                    val connectResult = try {
                        activeProvider.connect()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }

                    if (connectResult.isFailure) {
                        return@withTimeout mapConnectFailure(connectResult.exceptionOrNull(), secret)
                    }

                    val rootPath = resolveRootPath(config)
                    val listResult = try {
                        activeProvider.listFiles(rootPath)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }

                    if (listResult.isFailure) {
                        return@withTimeout mapListFailure(listResult.exceptionOrNull(), secret)
                    }

                    ServerTestResult.Success
                }
            } catch (_: TimeoutCancellationException) {
                ServerTestResult.Failure(
                    kind = ConnectionErrorKind.TIMEOUT,
                    message = VfsConnectionException.defaultMessage(ConnectionErrorKind.TIMEOUT)
                )
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                val created = provider
                if (created != null) {
                    withContext(NonCancellable) {
                        try {
                            created.disconnect()
                        } catch (_: Throwable) {
                            // Abaikan error saat menutup koneksi sementara
                        }
                    }
                }
            }
        }
    }

    private fun validateConfig(config: ServerConfig): ServerTestResult.Failure? {
        if (config.host.isBlank()) {
            return ServerTestResult.Failure(
                kind = ConnectionErrorKind.CONFIG_INVALID,
                message = "Host belum diisi"
            )
        }
        if (config.protocol == ProtocolType.SMB && config.shareName.isNullOrBlank()) {
            return ServerTestResult.Failure(
                kind = ConnectionErrorKind.CONFIG_INVALID,
                message = "Nama share belum diisi"
            )
        }
        if ((config.protocol.isFtpFamily || config.protocol == ProtocolType.SFTP) && config.port !in 1..65535) {
            return ServerTestResult.Failure(
                kind = ConnectionErrorKind.CONFIG_INVALID,
                message = "Port tidak valid (1-65535)"
            )
        }
        if (config.protocol == ProtocolType.SFTP && config.username.isNullOrBlank()) {
            return ServerTestResult.Failure(
                kind = ConnectionErrorKind.CONFIG_INVALID,
                message = "Username belum diisi"
            )
        }
        return null
    }

    private fun resolveRootPath(config: ServerConfig): String {
        return when {
            config.protocol == ProtocolType.SMB -> "/"
            config.rootPath.isBlank() -> "/"
            else -> config.rootPath.trim()
        }
    }

    private fun mapConnectFailure(error: Throwable?, secret: String?): ServerTestResult.Failure {
        return if (error is VfsConnectionException) {
            val fallback = VfsConnectionException.defaultMessage(error.kind)
            ServerTestResult.Failure(
                kind = error.kind,
                message = sanitizeMessage(error.message, secret, fallback)
            )
        } else {
            ServerTestResult.Failure(
                kind = ConnectionErrorKind.UNKNOWN,
                message = "Gagal terhubung ke server"
            )
        }
    }

    private fun mapListFailure(error: Throwable?, secret: String?): ServerTestResult.Failure {
        if (error is VfsConnectionException) {
            if (error.kind == ConnectionErrorKind.SHARE_NOT_FOUND) {
                return ServerTestResult.Failure(
                    kind = ConnectionErrorKind.SHARE_NOT_FOUND,
                    message = "Folder root tidak ditemukan"
                )
            }
            val fallback = VfsConnectionException.defaultMessage(error.kind)
            return ServerTestResult.Failure(
                kind = error.kind,
                message = sanitizeMessage(error.message, secret, fallback)
            )
        }
        if (isNotFoundError(error)) {
            return ServerTestResult.Failure(
                kind = ConnectionErrorKind.SHARE_NOT_FOUND,
                message = "Folder root tidak ditemukan"
            )
        }
        return ServerTestResult.Failure(
            kind = ConnectionErrorKind.UNKNOWN,
            message = "Terhubung, tetapi gagal membaca folder root"
        )
    }

    private fun isNotFoundError(error: Throwable?): Boolean {
        if (error == null) return false
        if (error is FileNotFoundException) return true
        val message = error.message?.lowercase() ?: return false
        return message.contains("not found") ||
            message.contains("not-found") ||
            message.contains("tidak ditemukan") ||
            message.contains("no such file") ||
            message.contains("550")
    }

    private fun sanitizeMessage(raw: String?, secret: String?, fallback: String): String {
        val text = raw?.takeIf { it.isNotBlank() } ?: return fallback
        if (!secret.isNullOrEmpty() && text.contains(secret)) {
            return text.replace(secret, "***")
        }
        return text
    }
}
