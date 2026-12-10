package com.wantox86.kangfilex.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Formatters {

    private val dateFormatter: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
        SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
    }

    /** Ukuran tampilan entri: symlink dengan target tak diketahui (size < 0) tampil "\u2014", bukan "0 B". */
    fun formatEntrySize(file: com.wantox86.kangfilex.domain.model.VfsFile): String =
        if (file.isSymlink && file.size < 0L) "\u2014" else formatFileSize(file.size)

    private val SIZE_UNITS = arrayOf("KB", "MB", "GB", "TB", "PB", "EB")

    /**
     * Format ukuran byte (basis 1024). Murni Long -> Double (tanpa Int): benar untuk >= 2 GiB / >= 4 GiB hingga
     * Long.MAX_VALUE. Tanpa logaritma (rawan salah pembulatan di batas 1024^n); unit naik bila hasil pembulatan
     * tampilan mencapai 1024 (mis. 1023.96 MB -> "1.0 GB", bukan "1024 MB").
     */
    fun formatFileSize(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        if (bytes < 1024L) return "$bytes B"
        var value = bytes.toDouble() / 1024.0
        var unit = 0
        while (unit < SIZE_UNITS.size - 1 && roundedForDisplay(value) >= 1024.0) {
            value /= 1024.0
            unit++
        }
        return if (value >= 100.0) {
            String.format(Locale.US, "%.0f %s", value, SIZE_UNITS[unit])
        } else {
            String.format(Locale.US, "%.1f %s", value, SIZE_UNITS[unit])
        }
    }

    private fun roundedForDisplay(value: Double): Double =
        if (value >= 100.0) Math.round(value).toDouble() else Math.round(value * 10.0) / 10.0

    fun formatTimestamp(millis: Long): String {
        if (millis <= 0L) return ""
        return dateFormatter.get()?.format(Date(millis)).orEmpty()
    }

    fun formatFolderCounts(dirCount: Int?, fileCount: Int?): String {
        if (dirCount == null && fileCount == null) return "Folder"
        val dirs = dirCount ?: 0
        val files = fileCount ?: 0
        if (dirs == 0 && files == 0) return "Kosong"
        return buildString {
            if (dirs > 0) append("$dirs folder")
            if (dirs > 0 && files > 0) append(", ")
            if (files > 0) append("$files file")
        }
    }
}
