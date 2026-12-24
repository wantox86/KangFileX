package com.wantox86.kangfilex.data.transfer

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Penyimpanan [TransferReport] agar Detail tetap bisa dibuka setelah Activity/proses mati. */
interface TransferReportStore {
    /** Best-effort: kegagalan menulis tidak boleh mengganggu transfer maupun notifikasinya. */
    fun save(report: TransferReport)

    fun find(jobId: String): TransferReport?
}

/**
 * Satu berkas biner berisi maksimal [maxReports] laporan (terlama dibuang), ditulis atomik
 * (berkas sementara lalu rename). Berkas rusak dianggap kosong dan ditimpa pada [save] berikutnya.
 * Laporan memuat nama berkas, jadi [file] wajib berada di `noBackupFilesDir`.
 */
class FileTransferReportStore(
    private val fileProvider: () -> File,
    private val maxReports: Int = MAX_REPORTS
) : TransferReportStore {

    private val file: File by lazy { fileProvider() }
    private val lock = Any()

    override fun save(report: TransferReport) {
        synchronized(lock) {
            val reports = (read().filterNot { it.jobId == report.jobId } + report).takeLast(maxReports)
            try {
                write(reports)
            } catch (_: IOException) {
                // Penyimpanan penuh/tak bisa ditulis: Detail hanya tersedia selama proses hidup.
            } catch (_: SecurityException) {
            }
        }
    }

    override fun find(jobId: String): TransferReport? = synchronized(lock) {
        read().firstOrNull { it.jobId == jobId }
    }

    private fun read(): List<TransferReport> = try {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) {
            emptyList()
        } else {
            DataInputStream(file.readBytes().inputStream()).use { input ->
                if (input.readInt() != MAGIC) throw IOException("format tidak dikenal")
                List(input.readCount(maxReports)) {
                    TransferReport(
                        jobId = input.readText(),
                        title = input.readText(),
                        summary = input.readText(),
                        items = List(input.readCount(MAX_ITEMS)) { input.readText() }
                    )
                }
            }
        }
    } catch (_: IOException) {
        emptyList()
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun write(reports: List<TransferReport>) {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeInt(MAGIC)
            output.writeInt(reports.size)
            for (report in reports) {
                output.writeText(report.jobId)
                output.writeText(report.title)
                output.writeText(report.summary)
                output.writeInt(report.items.size)
                report.items.forEach { output.writeText(it) }
            }
        }
        val temp = File(file.path + ".tmp")
        FileOutputStream(temp).use { output ->
            output.write(buffer.toByteArray())
            output.fd.sync()
        }
        Files.move(
            temp.toPath(),
            file.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING
        )
    }

    // writeUTF dibatasi 65535 byte, jadi panjang ditulis sendiri.
    private fun DataOutputStream.writeText(text: String) {
        val bytes = text.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    /** Panjang divalidasi terhadap sisa data agar berkas rusak tidak memicu alokasi raksasa. */
    private fun DataInputStream.readText(): String {
        val length = readInt()
        if (length < 0 || length > available()) throw IOException("panjang teks tidak valid")
        return ByteArray(length).also { readFully(it) }.decodeToString()
    }

    private fun DataInputStream.readCount(max: Int): Int {
        val count = readInt()
        if (count < 0 || count > max) throw IOException("jumlah tidak valid")
        return count
    }

    companion object {
        const val MAX_REPORTS = 20
        const val FILE_NAME = "transfer_reports.bin"
        private const val MAGIC = 0x4B465231 // "KFR1"
        private const val MAX_FILE_BYTES = 16L * 1024 * 1024

        // Di atas MAX_REPORT_ITEMS karena item symlink ditambahkan setelah pembatasan.
        private const val MAX_ITEMS = 1_000
    }
}
