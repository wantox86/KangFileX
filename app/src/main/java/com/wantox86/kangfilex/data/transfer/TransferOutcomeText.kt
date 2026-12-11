package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.domain.transfer.TransferFailureMessages
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferResult
import com.wantox86.kangfilex.util.Formatters

data class TransferOutcomeText(
    val title: String,
    val collapsed: String,
    val expanded: String
)

data class TransferReport(
    val jobId: String,
    val title: String,
    val summary: String,
    val items: List<String>
)

object TransferOutcomeTexts {

    const val PARTIAL_PREFIX = "File parsial tertinggal di tujuan: "
    const val MAX_REASONS_IN_NOTIFICATION = 3
    const val MAX_LINE_CHARS = 120
    const val MAX_REPORT_ITEMS = 200
    const val MAX_REPORT_ITEM_CHARS = 500

    private const val MAX_COLLAPSED_CHARS = 160
    private const val MAX_FAILED_EXPANDED_CHARS = 400
    private const val MAX_PARTIALS_SHOWN = 3
    private const val MAX_PARTIALS_IN_REPORT = 20
    private const val MAX_PARTIAL_NAME_CHARS = 60
    private const val BULLET_PREFIX = "\u2022 "
    private const val TITLE_FAILED = "Transfer gagal"
    private const val TITLE_CANCELLED = "Transfer dibatalkan"
    private const val CANCELLED_BODY = "Operasi transfer dihentikan oleh pengguna"

    fun notification(outcome: TransferOutcome): TransferOutcomeText = when (outcome) {
        is TransferOutcome.Completed -> buildCompletedNotification(outcome)
        is TransferOutcome.Failed -> buildFailedNotification(outcome)
        is TransferOutcome.Cancelled -> buildCancelledNotification(outcome)
    }

    fun snackbar(outcome: TransferOutcome): String = when (outcome) {
        is TransferOutcome.Completed -> {
            val result = outcome.result
            val (failures, partials) = splitCompletedErrors(result.errors)
            val base = (if (result.filesSkipped > 0) {
                "${result.filesTransferred} file selesai (${result.filesSkipped} dilewati)"
            } else {
                "${result.filesTransferred} file selesai"
            }) + symlinkSuffix(result, outcome.operation)
            when {
                failures.isNotEmpty() -> "$base, ${failures.size} gagal"
                partials.isNotEmpty() -> "$base, ${partials.size} file parsial tertinggal"
                else -> base
            }
        }
        is TransferOutcome.Failed -> {
            val message = TransferFailureMessages.truncate(
                TransferFailureMessages.sanitize(outcome.message),
                MAX_COLLAPSED_CHARS
            )
            val partials = sanitizePartials(outcome.leftoverPartials)
            if (partials.isNotEmpty()) {
                "$message. ${formatPartialsSummary(partials)}"
            } else {
                message
            }
        }
        is TransferOutcome.Cancelled -> {
            val partials = sanitizePartials(outcome.leftoverPartials)
            if (partials.isNotEmpty()) {
                "$TITLE_CANCELLED. ${formatPartialsSummary(partials)}"
            } else {
                TITLE_CANCELLED
            }
        }
    }

    fun report(outcome: TransferOutcome): TransferReport? = when (outcome) {
        is TransferOutcome.Completed -> {
            val (failures, partials) = splitCompletedErrors(outcome.result.errors)
            val symlinkItems = symlinkReportItems(outcome)
            if (failures.isEmpty() && partials.isEmpty() && symlinkItems.isEmpty()) {
                null
            } else {
                val failureItems = failures.map { failure ->
                    TransferFailureMessages.truncate(failure, MAX_REPORT_ITEM_CHARS)
                }
                val partialItems = partials.map { partial ->
                    TransferFailureMessages.truncate("$PARTIAL_PREFIX$partial", MAX_REPORT_ITEM_CHARS)
                }
                TransferReport(
                    jobId = outcome.jobId,
                    title = completedTitle(outcome.operation, hasProblems = failures.isNotEmpty() || partials.isNotEmpty()),
                    summary = if (failures.isEmpty() && partials.isEmpty()) {
                        "${outcome.result.filesTransferred} file selesai${symlinkSuffix(outcome.result, outcome.operation)}"
                    } else {
                        completedFailureSummary(outcome.result, outcome.operation, failures.size, partials.size)
                    },
                    items = capReportItems(failureItems, partialItems) + symlinkItems
                )
            }
        }
        is TransferOutcome.Failed -> {
            val message = TransferFailureMessages.sanitize(outcome.message)
            val partials = sanitizePartials(outcome.leftoverPartials)
            val failureItems = if (message.isNotEmpty()) {
                listOf(TransferFailureMessages.truncate(message, MAX_REPORT_ITEM_CHARS))
            } else {
                emptyList()
            }
            val partialItems = partials.map { partial ->
                TransferFailureMessages.truncate("$PARTIAL_PREFIX$partial", MAX_REPORT_ITEM_CHARS)
            }
            TransferReport(
                jobId = outcome.jobId,
                title = TITLE_FAILED,
                summary = TITLE_FAILED,
                items = capReportItems(failureItems, partialItems)
            )
        }
        is TransferOutcome.Cancelled -> {
            val partials = sanitizePartials(outcome.leftoverPartials)
            if (partials.isEmpty()) {
                null
            } else {
                val partialItems = partials.map { partial ->
                    TransferFailureMessages.truncate("$PARTIAL_PREFIX$partial", MAX_REPORT_ITEM_CHARS)
                }
                TransferReport(
                    jobId = outcome.jobId,
                    title = TITLE_CANCELLED,
                    summary = TITLE_CANCELLED,
                    items = capReportItems(emptyList(), partialItems)
                )
            }
        }
    }

    private fun buildCompletedNotification(outcome: TransferOutcome.Completed): TransferOutcomeText {
        val result = outcome.result
        val (failures, partials) = splitCompletedErrors(result.errors)
        val hasProblems = failures.isNotEmpty() || partials.isNotEmpty()
        val title = completedTitle(outcome.operation, hasProblems)

        if (!hasProblems) {
            val summary = (if (result.filesSkipped > 0) {
                "${result.filesTransferred} file selesai, ${result.filesSkipped} dilewati (${Formatters.formatFileSize(result.bytesTransferred)})"
            } else {
                "${result.filesTransferred} file (${Formatters.formatFileSize(result.bytesTransferred)})"
            }) + symlinkSuffix(result, outcome.operation)
            return TransferOutcomeText(
                title = title,
                collapsed = summary,
                expanded = summary
            )
        }

        val summary = completedFailureSummary(result, outcome.operation, failures.size, partials.size)
        val collapsed = if (failures.size == 1) {
            val firstReason = TransferFailureMessages.truncate(failures.first(), MAX_LINE_CHARS)
            TransferFailureMessages.truncate("$summary: $firstReason", MAX_COLLAPSED_CHARS)
        } else {
            TransferFailureMessages.truncate(summary, MAX_COLLAPSED_CHARS)
        }

        val lines = mutableListOf(summary)
        val shownFailures = failures.take(MAX_REASONS_IN_NOTIFICATION)
        for (reason in shownFailures) {
            lines.add(TransferFailureMessages.truncate("$BULLET_PREFIX$reason", MAX_LINE_CHARS))
        }
        val remainingFailures = failures.size - shownFailures.size
        if (remainingFailures > 0) {
            lines.add("dan $remainingFailures lainnya")
        }
        if (partials.isNotEmpty()) {
            lines.add(formatPartialsSummary(partials, maxNameChars = MAX_PARTIAL_NAME_CHARS))
        }

        return TransferOutcomeText(
            title = title,
            collapsed = collapsed,
            expanded = lines.joinToString("\n")
        )
    }

    private fun buildFailedNotification(outcome: TransferOutcome.Failed): TransferOutcomeText {
        val message = TransferFailureMessages.sanitize(outcome.message)
        val partials = sanitizePartials(outcome.leftoverPartials)
        val collapsedMessage = TransferFailureMessages.truncate(message, MAX_COLLAPSED_CHARS)
        val collapsed = if (partials.isNotEmpty()) {
            "$collapsedMessage. ${formatPartialsSummary(partials, maxNameChars = MAX_PARTIAL_NAME_CHARS)}"
        } else {
            collapsedMessage
        }
        val expandedMessage = TransferFailureMessages.truncate(message, MAX_FAILED_EXPANDED_CHARS)
        val expanded = if (partials.isNotEmpty()) {
            "$expandedMessage\n${formatPartialsSummary(partials, maxNameChars = MAX_PARTIAL_NAME_CHARS)}"
        } else {
            expandedMessage
        }
        return TransferOutcomeText(
            title = TITLE_FAILED,
            collapsed = collapsed,
            expanded = expanded
        )
    }

    private fun buildCancelledNotification(outcome: TransferOutcome.Cancelled): TransferOutcomeText {
        val partials = sanitizePartials(outcome.leftoverPartials)
        val collapsed = if (partials.isNotEmpty()) {
            "$CANCELLED_BODY. ${formatPartialsSummary(partials, maxNameChars = MAX_PARTIAL_NAME_CHARS)}"
        } else {
            CANCELLED_BODY
        }
        val expanded = if (partials.isNotEmpty()) {
            "$CANCELLED_BODY\n${formatPartialsSummary(partials, maxNameChars = MAX_PARTIAL_NAME_CHARS)}"
        } else {
            CANCELLED_BODY
        }
        return TransferOutcomeText(
            title = TITLE_CANCELLED,
            collapsed = collapsed,
            expanded = expanded
        )
    }

    private fun completedTitle(operation: TransferOperation, hasProblems: Boolean): String {
        val actionLabel = if (operation == TransferOperation.MOVE) {
            "Pemindahan"
        } else {
            "Penyalinan"
        }
        return if (hasProblems) {
            "$actionLabel selesai dengan kesalahan"
        } else {
            "$actionLabel selesai"
        }
    }

    private fun completedFailureSummary(
        result: TransferResult,
        operation: TransferOperation,
        failureCount: Int,
        partialCount: Int
    ): String =
        buildString {
            if (failureCount == 0 && partialCount > 0) {
                append("${result.filesTransferred} file selesai, $partialCount file parsial tertinggal di tujuan")
            } else {
                append("${result.filesTransferred} file selesai, $failureCount gagal")
            }
            if (result.filesSkipped > 0) {
                append(", ${result.filesSkipped} dilewati")
            }
            append(symlinkSuffix(result, operation))
        }

    /** Symlink dilewati dilaporkan terpisah dari file dilewati/gagal (tidak terhitung ganda). */
    private fun symlinkSuffix(result: TransferResult, operation: TransferOperation): String =
        when {
            result.symlinksSkipped <= 0 -> ""
            // MOVE: link tidak dipindahkan/dihapus, jadi tetap di sumber (folder induknya ikut dipertahankan).
            operation == TransferOperation.MOVE -> ", ${result.symlinksSkipped} symlink dilewati (tetap di sumber)"
            else -> ", ${result.symlinksSkipped} symlink dilewati"
        }

    /** Item laporan symlink: nama contoh (maks 20), sisa dilaporkan "dan N lainnya", plus catatan MOVE. */
    private fun symlinkReportItems(outcome: TransferOutcome.Completed): List<String> {
        val result = outcome.result
        if (result.symlinksSkipped <= 0 && result.skippedSymlinkNames.isEmpty()) return emptyList()
        val items = result.skippedSymlinkNames.map { name ->
            TransferFailureMessages.truncate("Symlink dilewati (tidak diikuti/disalin/dihapus): $name", MAX_REPORT_ITEM_CHARS)
        }.toMutableList()
        val unnamed = result.symlinksSkipped - result.skippedSymlinkNames.size
        if (unnamed > 0) items.add("\u2026dan $unnamed symlink lainnya dilewati")
        if (outcome.operation == TransferOperation.MOVE) {
            items.add("Pemindahan: symlink tidak dipindahkan dan folder sumber yang memuatnya sengaja dipertahankan")
        }
        return items
    }

    private fun splitCompletedErrors(errors: List<String>): Pair<List<String>, List<String>> {
        if (errors.isEmpty()) return emptyList<String>() to emptyList()
        val failures = mutableListOf<String>()
        val partials = mutableListOf<String>()
        for (rawEntry in errors) {
            val sanitized = TransferFailureMessages.sanitize(rawEntry)
            if (sanitized.startsWith(PARTIAL_PREFIX)) {
                val name = sanitized.removePrefix(PARTIAL_PREFIX).trim()
                if (name.isNotEmpty()) {
                    partials.add(name)
                }
            } else if (sanitized.isNotEmpty()) {
                failures.add(sanitized)
            }
        }
        return failures to partials
    }

    private fun sanitizePartials(leftoverPartials: List<String>): List<String> =
        leftoverPartials.mapNotNull { entry ->
            TransferFailureMessages.sanitize(entry).takeIf { it.isNotEmpty() }
        }

    private fun formatPartialsSummary(partials: List<String>, maxNameChars: Int? = null): String {
        val shown = partials.take(MAX_PARTIALS_SHOWN).joinToString(", ") { name ->
            if (maxNameChars != null) {
                TransferFailureMessages.truncate(name, maxNameChars)
            } else {
                name
            }
        }
        val remaining = partials.size - MAX_PARTIALS_SHOWN
        return if (remaining > 0) {
            "$PARTIAL_PREFIX$shown dan $remaining lainnya"
        } else {
            "$PARTIAL_PREFIX$shown"
        }
    }

    private fun capReportItems(failures: List<String>, partials: List<String>): List<String> {
        val total = failures.size + partials.size
        if (total <= MAX_REPORT_ITEMS) return failures + partials
        val available = MAX_REPORT_ITEMS - 1
        val minPartials = minOf(partials.size, MAX_PARTIALS_IN_REPORT)
        val slotFailures = available - minPartials
        val failuresKept = failures.take(slotFailures)
        val partialsKept = partials.take(available - failuresKept.size)
        val remaining = total - (partialsKept.size + failuresKept.size)
        return failuresKept + partialsKept + "dan $remaining lainnya"
    }
}
