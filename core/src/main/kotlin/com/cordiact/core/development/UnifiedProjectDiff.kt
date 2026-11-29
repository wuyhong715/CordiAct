package com.cordiact.core.development

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.diff.HistogramDiff
import org.eclipse.jgit.diff.RawText
import org.eclipse.jgit.diff.RawTextComparator
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.util.QuotedString

/** Formats an in-memory diff without opening a Git repository or using a JGit file loader. */
internal class UnifiedProjectDiff(private val limit: Int) : AutoCloseable {
    private val buffer = ByteArrayOutputStream()
    private val algorithm = HistogramDiff()
    private val output = object : OutputStream() {
        override fun write(value: Int) {
            checkBudget(1)
            buffer.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            checkBudget(length)
            buffer.write(bytes, offset, length)
        }
    }
    private val formatter = DiffFormatter(output)

    init { require(limit in 1..CodeReviewSource.MAX_PATCH_BYTES) }

    fun add(path: String, old: ObjectId?, new: ObjectId?, before: RawText, after: RawText) {
        val a = QuotedString.GIT_PATH.quote("a/$path")
        val b = QuotedString.GIT_PATH.quote("b/$path")
        val header = buildString {
            append("diff --git ").append(a).append(' ').appendLine(b)
            if (old == null) appendLine("new file mode 100644")
            if (new == null) appendLine("deleted file mode 100644")
            append("index ").append((old ?: ObjectId.zeroId()).name).append("..").append((new ?: ObjectId.zeroId()).name)
            if (old != null && new != null) append(" 100644")
            appendLine()
            append("--- ").appendLine(if (old == null) "/dev/null" else a)
            append("+++ ").appendLine(if (new == null) "/dev/null" else b)
        }
        output.write(header.encodeToByteArray())
        formatter.format(algorithm.diff(RawTextComparator.DEFAULT, before, after), before, after)
    }

    fun bytes(): ByteArray = buffer.toByteArray()

    override fun close() = formatter.close()

    private fun checkBudget(length: Int) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Project diff capture was cancelled")
        require(length <= limit - buffer.size()) { "Project diff exceeds the review limit of $limit bytes" }
    }
}
