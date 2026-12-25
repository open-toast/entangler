package com.toasttab.entangler.engine

import protokt.v1.com.toasttab.entangler.store.v1.StoredAnalysis
import protokt.v1.com.toasttab.entangler.store.v1.StoredFinding
import protokt.v1.com.toasttab.entangler.store.v1.StoredOutcome
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.HexFormat
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.path.createDirectories

internal class ResultStore private constructor(
    private val file: Path,
    private val writing: Connection,
    private val ttlMillis: Long,
    private val rowLimit: Int,
    private val now: () -> Long,
) : AutoCloseable {
    private class Reader(
        val connection: Connection
    ) {
        val select: PreparedStatement = connection.prepareStatement("SELECT value FROM results WHERE key = ?")
        val count: PreparedStatement = connection.prepareStatement("SELECT count(*) FROM results")
    }

    private val readers = ConcurrentLinkedQueue<Reader>()

    @Volatile
    private var closed = false

    private val upsert = writing.prepareStatement(
        "INSERT INTO results (key, value, used) VALUES (?, ?, ?) ON CONFLICT (key) DO UPDATE SET value = excluded.value, used = excluded.used"
    )
    private val touch = writing.prepareStatement("UPDATE results SET used = ? WHERE key = ?")
    private val expire = writing.prepareStatement("DELETE FROM results WHERE used < ?")
    private val cap = writing.prepareStatement(
        "DELETE FROM results WHERE key IN (SELECT key FROM results ORDER BY used LIMIT max(0, (SELECT count(*) FROM results) - ?))"
    )

    fun read(key: String): Analysis? =
        reading { reader ->
            reader.select.setBytes(1, HEX.parseHex(key))
            reader.select.executeQuery().use { rows -> if (rows.next()) decode(StoredAnalysis.deserialize(rows.getBytes(1))) else null }
        }

    fun rows(): Long =
        reading { reader -> reader.count.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0 } }

    /**
     * Serialize writes because they share prepared statements and a single connection. One writer could
     * commit or roll back another's changes.
     */
    fun write(results: List<Pair<String, Analysis>>, used: List<String>) {
        val now = now()
        try {
            for ((key, analysis) in results) {
                upsert.setBytes(1, HEX.parseHex(key))
                upsert.setBytes(2, encode(analysis).serialize())
                upsert.setLong(3, now)
                upsert.addBatch()
            }
            upsert.executeBatch()
            for (key in used) {
                touch.setLong(1, now)
                touch.setBytes(2, HEX.parseHex(key))
                touch.addBatch()
            }
            touch.executeBatch()
            writing.commit()
        } catch (failure: Exception) {
            writing.rollback()
            throw failure
        }
    }

    fun purge() {
        try {
            expire.setLong(1, now() - ttlMillis)
            expire.executeUpdate()
            cap.setInt(1, rowLimit)
            cap.executeUpdate()
            writing.commit()
        } catch (failure: Exception) {
            writing.rollback()
            throw failure
        }
    }

    override fun close() {
        closed = true
        generateSequence(readers::poll).forEach { closeQuietly(it.connection) }
        closeQuietly(writing)
    }

    private inline fun <T> reading(block: (Reader) -> T): T {
        val reader = readers.poll() ?: Reader(connect(file))
        var healthy = false
        try {
            return block(reader).also { healthy = true }
        } finally {
            if (healthy && !closed && readers.size < READER_LIMIT) {
                readers.offer(reader)
            } else {
                closeQuietly(reader.connection)
            }
        }
    }

    private fun encode(analysis: Analysis): StoredAnalysis =
        StoredAnalysis {
            outcome =
                when (analysis.outcome) {
                    Outcome.OK -> StoredOutcome.OK
                    Outcome.SKIPPED -> StoredOutcome.SKIPPED
                    Outcome.DEGRADED, Outcome.FAILED -> StoredOutcome.DEGRADED
                }
            note = analysis.note
            micros = analysis.micros
            findings =
                analysis.findings.map {
                    StoredFinding {
                        analyzer = it.analyzer
                        rule = it.rule
                        message = it.message
                        line = it.line
                        column = it.column
                    }
                }
        }

    private fun decode(stored: StoredAnalysis): Analysis? {
        val outcome =
            when (stored.outcome) {
                StoredOutcome.OK -> Outcome.OK
                StoredOutcome.SKIPPED -> Outcome.SKIPPED
                StoredOutcome.DEGRADED -> Outcome.DEGRADED
                else -> return null
            }
        return Analysis(
            outcome,
            stored.findings.map {
                Finding(it.analyzer, it.rule, it.message, it.line, it.column)
            },
            stored.note,
            stored.micros,
            true
        )
    }

    companion object {
        fun open(directory: Path, ttlMillis: Long, rowLimit: Int, now: () -> Long): ResultStore {
            directory.createDirectories()
            val file = directory.resolve("results.sqlite")
            return try {
                create(file, ttlMillis, rowLimit, now)
            } catch (_: Exception) {
                listOf("", "-wal", "-shm").forEach { Files.deleteIfExists(file.resolveSibling("${file.fileName}$it")) }
                create(file, ttlMillis, rowLimit, now)
            }
        }

        private fun create(file: Path, ttlMillis: Long, rowLimit: Int, now: () -> Long): ResultStore {
            val writing = connect(file)
            try {
                writing.createStatement().use { statement ->
                    statement.execute("PRAGMA journal_mode = WAL")
                    statement.execute("PRAGMA synchronous = NORMAL")
                    val version = statement.executeQuery("PRAGMA user_version").use { rows -> if (rows.next()) rows.getInt(1) else 0 }
                    if (version != VERSION) {
                        statement.execute("DROP TABLE IF EXISTS results")
                        statement.execute("PRAGMA user_version = $VERSION")
                    }
                    statement.execute(
                        "CREATE TABLE IF NOT EXISTS results (key BLOB PRIMARY KEY, value BLOB NOT NULL, used INTEGER NOT NULL) WITHOUT ROWID"
                    )
                    statement.execute("CREATE INDEX IF NOT EXISTS results_used ON results (used)")
                }
                writing.autoCommit = false
                return ResultStore(file, writing, ttlMillis, rowLimit, now).also { it.rows() }
            } catch (failure: Exception) {
                closeQuietly(writing)
                throw failure
            }
        }
    }
}

private fun connect(file: Path): Connection =
    DriverManager.getConnection("jdbc:sqlite:$file").also { connection ->
        connection.createStatement().use { it.execute("PRAGMA busy_timeout = 2000") }
    }

private fun closeQuietly(connection: Connection) {
    try {
        connection.close()
    } catch (_: SQLException) {
    }
}

private val HEX = HexFormat.of()
private const val VERSION = 1
private const val READER_LIMIT = 4
