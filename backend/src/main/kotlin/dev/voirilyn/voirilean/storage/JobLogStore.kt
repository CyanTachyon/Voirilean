package dev.voirilyn.voirilean.storage

import dev.voirilyn.voirilean.dataClass.JobId
import dev.voirilyn.voirilean.dataClass.JobLogSlice
import dev.voirilyn.voirilean.dataClass.JobSummary
import dev.voirilyn.voirilean.dataDir
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Dedicated storage component for job log files (`<dataDir>/jobs/<jobId>.log`)
 * with UTF-8 multi-byte boundary alignment on tail/slice reads and retention GC.
 */
class JobLogStore(
    private val customJobsDir: File? = null,
) {
    val jobsDir: File get() = customJobsDir ?: File(dataDir, "jobs")

    fun logFile(jobId: JobId): File = File(jobsDir, "${jobId.value}.log")

    fun currentSize(jobId: JobId): Long = logFile(jobId).takeIf { it.isFile }?.length() ?: 0L

    fun ensureLogFile(jobId: JobId): File {
        val file = logFile(jobId)
        file.parentFile?.mkdirs()
        file.writeText("")
        return file
    }

    fun appendLog(jobId: JobId, chunk: String) {
        if (chunk.isEmpty()) return
        val file = logFile(jobId)
        val currentLen = if (file.exists()) file.length() else 0L
        if (currentLen >= MAX_LOG_FILE_BYTES) return
        file.parentFile?.mkdirs()
        val bytes = chunk.toByteArray(Charsets.UTF_8)
        FileOutputStream(file, true).use { fos ->
            if (currentLen + bytes.size > MAX_LOG_FILE_BYTES) {
                val remaining = (MAX_LOG_FILE_BYTES - currentLen).toInt().coerceAtLeast(0)
                if (remaining > 0) {
                    val slice = bytes.copyOf(remaining)
                    val (s, e) = alignUtf8Bounds(slice, atFileStart = true, mayHaveMore = true)
                    if (e > s) fos.write(slice, s, e - s)
                }
                fos.write(TRUNCATION_NOTICE_BYTES)
            } else {
                fos.write(bytes)
            }
        }
    }

    fun readLogTail(jobId: JobId, maxBytes: Int = 4096): String {
        val file = logFile(jobId)
        if (!file.isFile) return ""
        val len = file.length()
        val toRead = minOf(len, maxBytes.coerceAtLeast(1).toLong()).toInt()
        if (toRead <= 0) return ""
        val buf = try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(len - toRead)
                ByteArray(toRead).also { raf.readFully(it) }
            }
        } catch (_: FileNotFoundException) {
            return ""
        } catch (_: EOFException) {
            return ""
        }
        val (startIdx, endIdx) = alignUtf8Bounds(buf, atFileStart = (len == toRead.toLong()), mayHaveMore = false)
        return if (endIdx <= startIdx) "" else String(buf, startIdx, endIdx - startIdx, Charsets.UTF_8)
    }

    fun readLogSlice(job: JobSummary, offset: Long, limit: Int): JobLogSlice {
        val file = logFile(job.id)
        val total = if (file.isFile) file.length() else 0L
        val safeOff = offset.coerceIn(0L, total)
        val safeLim = limit.coerceIn(1, 262144)
        val toRead = minOf(safeLim.toLong(), total - safeOff).toInt()
        val (content, consumedBytes) = if (toRead > 0 && file.isFile) {
            val buf = try {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(safeOff)
                    ByteArray(toRead).also { raf.readFully(it) }
                }
            } catch (_: FileNotFoundException) {
                return JobLogSlice(
                    jobId = job.id.value,
                    state = job.state.name,
                    phase = job.phase,
                    offset = 0L,
                    nextOffset = 0L,
                    eof = job.state.isTerminal(),
                    content = "",
                )
            } catch (_: EOFException) {
                return JobLogSlice(
                    jobId = job.id.value,
                    state = job.state.name,
                    phase = job.phase,
                    offset = safeOff,
                    nextOffset = safeOff,
                    eof = job.state.isTerminal(),
                    content = "",
                )
            }
            val hasMore = (safeOff + toRead) < total || !job.state.isTerminal()
            val (startIdx, endIdx) = alignUtf8Bounds(buf, atFileStart = (safeOff == 0L), mayHaveMore = hasMore)
            when {
                endIdx > startIdx -> String(buf, startIdx, endIdx - startIdx, Charsets.UTF_8) to endIdx
                startIdx >= buf.size -> "" to toRead
                safeLim >= 4 -> "" to startIdx
                else -> String(buf, startIdx, buf.size - startIdx, Charsets.UTF_8) to toRead
            }
        } else {
            "" to 0
        }
        val nextOffset = safeOff + consumedBytes
        val eof = job.state.isTerminal() && nextOffset >= total
        return JobLogSlice(
            jobId = job.id.value,
            state = job.state.name,
            phase = job.phase,
            offset = safeOff,
            nextOffset = nextOffset,
            eof = eof,
            content = content,
        )
    }

    fun gcExpiredLogs(activeJobIds: Set<String>, retentionMs: Long = DEFAULT_RETENTION_MS): Int {
        val dir = jobsDir
        if (!dir.isDirectory) return 0
        val cutoffMs = System.currentTimeMillis() - retentionMs
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".log")) {
                val jobId = f.name.removeSuffix(".log")
                if (f.lastModified() < cutoffMs && jobId !in activeJobIds) {
                    if (f.delete()) removed++
                }
            }
        }
        return removed
    }

    companion object {
        const val MAX_LOG_FILE_BYTES = 32L * 1024 * 1024
        const val DEFAULT_RETENTION_MS = 7L * 24 * 60 * 60 * 1000L
        private const val TRUNCATION_NOTICE = "\n[Voirilean] Log file reached 32 MiB limit; further output truncated.\n"
        private val TRUNCATION_NOTICE_BYTES = TRUNCATION_NOTICE.toByteArray(Charsets.UTF_8)

        /**
         * Returns `(startIdx, endIdx)` slice bounds inside [buf] that avoid splitting UTF-8 multi-byte
         * characters across chunk or tail boundaries.
         */
        @JvmStatic
        fun alignUtf8Bounds(buf: ByteArray, atFileStart: Boolean, mayHaveMore: Boolean): Pair<Int, Int> {
            if (buf.isEmpty()) return 0 to 0
            var startIdx = 0
            if (!atFileStart) {
                while (startIdx < buf.size && (buf[startIdx].toInt() and 0xC0) == 0x80) {
                    startIdx++
                }
            }
            var endIdx = buf.size
            if (mayHaveMore && endIdx > startIdx) {
                // Walk back at most 3 continuation bytes to find the lead byte of the final sequence.
                var leadIdx = endIdx - 1
                var back = 0
                while (leadIdx > startIdx && back < 3 && (buf[leadIdx].toInt() and 0xC0) == 0x80) {
                    leadIdx--
                    back++
                }
                val lead = buf[leadIdx].toInt() and 0xFF
                val expectedLen = when {
                    (lead and 0x80) == 0 -> 1
                    (lead and 0xE0) == 0xC0 -> 2
                    (lead and 0xF0) == 0xE0 -> 3
                    (lead and 0xF8) == 0xF0 -> 4
                    else -> 1
                }
                if (expectedLen > 1 && leadIdx + expectedLen > endIdx) {
                    endIdx = leadIdx
                }
            }
            return startIdx to endIdx
        }
    }
}
