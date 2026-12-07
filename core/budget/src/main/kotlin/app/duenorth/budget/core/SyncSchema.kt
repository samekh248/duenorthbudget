package app.duenorth.budget.core

import java.time.LocalDate
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap

enum class ApplyOutcome { Applied, Duplicate, Conflict }

/** One cell an [EditJournal] step wrote: values are [SyncValues.canonical] text. */
data class JournalCell(
    val dataset: String,
    val row: String,
    val column: String,
    val old: String?,
    val new: String?,
    val rowExisted: Boolean,
)

/** One row of the `messages` table; [value] is in Actual's wire form. */
data class StoredMessage(
    val timestamp: String,
    val dataset: String,
    val row: String,
    val column: String,
    val value: String?,
)

object SyncSchema {
    const val BACKFILL_STATE = "parity-backfill"

    private val statements =
        listOf(
            """
            CREATE TABLE IF NOT EXISTS messages (
                timestamp TEXT PRIMARY KEY,
                dataset TEXT NOT NULL,
                row TEXT NOT NULL,
                column TEXT NOT NULL,
                value TEXT,
                pending INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS conflicts (
                id TEXT PRIMARY KEY,
                dataset TEXT NOT NULL,
                row TEXT NOT NULL,
                column TEXT NOT NULL,
                local_value TEXT,
                remote_value TEXT,
                local_timestamp TEXT,
                remote_timestamp TEXT,
                seen INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS sync_state (
                id TEXT PRIMARY KEY,
                value TEXT
            )
            """.trimIndent(),
            // Every message applied looks up the newest message for its cell. Without this index each lookup read the
            // whole table, so a first sync that brought a budget's history slowed down with every message it applied.
            "CREATE INDEX IF NOT EXISTS duenorth_messages_cell ON messages (dataset, row, column, timestamp)",
            // The same lookup for the phone's own unsent change to a cell only ever reads the few pending messages.
            "CREATE INDEX IF NOT EXISTS duenorth_messages_unsent ON messages (dataset, row, column, timestamp) WHERE pending = 1",
        )

    private val stampPattern = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{16}$""")

    /** Whether [text] is a sync timestamp in Actual's form, such as `2026-10-07T14:00:00.000Z-0000-0FF11E0000000001`. */
    fun looksLikeStamp(text: String): Boolean = stampPattern.matches(text)

    /**
     * A file downloaded from Actual already holds every change its uploader had applied, and keeps the messages for
     * them in Actual's own `messages_crdt` table. Copying those into [messages] as already stored on the server, and
     * starting the next sync from [lastSynced] (or the newest copied message), means the first sync only fetches
     * what changed since the file was uploaded, instead of the budget's whole history replayed one message at a
     * time. When the copy and the server still differ, the merkle check in the sync finds where and fetches the rest.
     * Returns how many messages were copied. A file this app uploaded keeps its own sync start, unless desktop has
     * since synced past it and uploaded the file again.
     */
    fun seedFromActual(
        session: SqlSession,
        lastSynced: String?,
    ): Int {
        ensure(session)
        val current = state(session, "lastRemote").orEmpty()
        val hasCrdt =
            session
                .query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'messages_crdt'")
                .isNotEmpty()
        var copied = 0
        session.transaction {
            if (hasCrdt) {
                val before = session.query("SELECT COUNT(*) AS n FROM messages").firstOrNull()?.long("n") ?: 0L
                session.exec(
                    """
                    INSERT OR IGNORE INTO messages (timestamp, dataset, row, column, value, pending)
                    SELECT timestamp, dataset, row, column, CAST(value AS TEXT), 0 FROM messages_crdt
                    """.trimIndent(),
                )
                val after = session.query("SELECT COUNT(*) AS n FROM messages").firstOrNull()?.long("n") ?: 0L
                copied = (after - before).toInt()
            }
            val newest =
                session
                    .query("SELECT MAX(timestamp) AS t FROM messages WHERE pending = 0")
                    .firstOrNull()
                    ?.str("t")
            val since = lastSynced?.takeIf(::looksLikeStamp) ?: newest
            if (!since.isNullOrBlank() && since > current) writeState(session, "lastRemote", since)
        }
        return copied
    }

    /** Columns that are numbers in Actual's schema and go on the wire as `N:`. */
    val numericColumns: Set<String> =
        setOf(
            "offbudget",
            "closed",
            "tombstone",
            "is_income",
            "hidden",
            "isParent",
            "isChild",
            "amount",
            "date",
            "starting_balance_flag",
            "sort_order",
            "cleared",
            "reconciled",
            "carryover",
            "month",
            "buffered",
            "active",
            "completed",
            "posts_transaction",
            "local_next_date",
            "local_next_date_ts",
            "base_next_date",
            "base_next_date_ts",
            "balance_current",
            "balance_available",
            "balance_limit",
            "goal",
            "long_goal",
            "learn_categories",
        )

    /** Numeric columns the phone schema declares NOT NULL; a null from the wire stores 0. */
    private val notNullNumeric =
        setOf(
            "offbudget",
            "closed",
            "tombstone",
            "is_income",
            "hidden",
            "isParent",
            "isChild",
            "amount",
            "starting_balance_flag",
            "sort_order",
            "cleared",
            "reconciled",
            "carryover",
            "buffered",
            "completed",
            "posts_transaction",
        )

    val columns: Map<String, Set<String>> =
        mapOf(
            "preferences" to setOf("value"),
            "accounts" to
                setOf(
                    "name",
                    "offbudget",
                    "closed",
                    "sort_order",
                    "tombstone",
                    "account_id",
                    "bank",
                    "account_sync_source",
                    "balance_current",
                    "balance_available",
                    "balance_limit",
                    "last_sync",
                    "last_reconciled",
                ),
            "payees" to setOf("name", "transfer_acct", "tombstone", "learn_categories"),
            "category_groups" to setOf("name", "is_income", "hidden", "sort_order", "tombstone"),
            "categories" to
                setOf(
                    "name",
                    "is_income",
                    "hidden",
                    "cat_group",
                    "sort_order",
                    "tombstone",
                    "goal_def",
                    "template_settings",
                    "cleanup_def",
                ),
            "cleanup_groups" to setOf("name", "tombstone"),
            "category_mapping" to setOf("transferId"),
            "payee_mapping" to setOf("targetId"),
            "transactions" to
                setOf(
                    "isParent",
                    "isChild",
                    "parent_id",
                    "acct",
                    "category",
                    "amount",
                    "description",
                    "notes",
                    "date",
                    "starting_balance_flag",
                    "transferred_id",
                    "sort_order",
                    "cleared",
                    "reconciled",
                    "tombstone",
                    "schedule",
                    "financial_id",
                    "imported_description",
                    "raw_synced_data",
                ),
            "zero_budgets" to setOf("month", "category", "amount", "carryover", "goal", "long_goal"),
            "reflect_budgets" to setOf("month", "category", "amount", "carryover", "goal", "long_goal"),
            "zero_budget_months" to setOf("buffered"),
            "notes" to setOf("note"),
            "banks" to setOf("bank_id", "name", "tombstone"),
            "rules" to setOf("stage", "conditions_op", "conditions", "actions", "tombstone"),
            "schedules" to setOf("name", "rule", "active", "completed", "posts_transaction", "tombstone", "sort_order"),
            "schedules_next_date" to
                setOf(
                    "schedule_id",
                    "local_next_date",
                    "local_next_date_ts",
                    "base_next_date",
                    "base_next_date_ts",
                    "tombstone",
                ),
        )

    /** Columns that name a budget cell rather than hold a value; undo of a created row leaves them. */
    private val identityColumns = setOf("month", "category", "schedule_id", "transferId", "targetId")

    /**
     * Actual reads a transaction's category and payee through these link tables
     * (`v_transactions_internal`): every category and payee has a row pointing at itself,
     * and a payee merge or a category deleted into another only repoints that row.
     */
    private val links =
        mapOf(
            "categories" to ("category_mapping" to "transferId"),
            "payees" to ("payee_mapping" to "targetId"),
        )

    private val clocks: MutableMap<SqlSession, SyncClock> = Collections.synchronizedMap(WeakHashMap())
    private val captures: MutableMap<SqlSession, MutableList<JournalCell>> = Collections.synchronizedMap(WeakHashMap())
    private val tableColumns: MutableMap<SqlSession, MutableMap<String, Map<String, String>>> =
        Collections.synchronizedMap(WeakHashMap())

    /** Local changes recorded on this thread, so a library call can tell whether it left any to send. */
    private val localWrites = ThreadLocal.withInitial { 0L }

    fun localWritesOnThread(): Long = localWrites.get()

    fun ensure(session: SqlSession) =
        SchemaGate.run(session, SchemaGate.Check.SYNC) {
            session.transaction {
                statements.forEach(session::exec)
            }
        }

    fun state(
        session: SqlSession,
        id: String,
    ): String? {
        ensure(session)
        return session.query("SELECT value FROM sync_state WHERE id = ?", listOf(id)).firstOrNull()?.str("value")
    }

    fun putState(
        session: SqlSession,
        id: String,
        value: String,
    ) {
        ensure(session)
        writeState(session, id, value)
    }

    private fun writeState(
        session: SqlSession,
        id: String,
        value: String,
    ) {
        session.exec("INSERT OR REPLACE INTO sync_state (id, value) VALUES (?, ?)", listOf(id, value))
    }

    /** Runs [block] with [clock] as the clock [write] uses for [session]. */
    fun <T> withClock(
        session: SqlSession,
        clock: SyncClock,
        block: () -> T,
    ): T {
        val previous = clocks.put(session, clock)
        try {
            return block()
        } finally {
            if (previous == null) clocks.remove(session) else clocks[session] = previous
        }
    }

    /**
     * The clock bound to [session], or one for this file alone, moved past every
     * stamp the file has written or received.
     */
    fun clockFor(session: SqlSession): SyncClock =
        clocks[session] ?: run {
            val node =
                state(session, "node")?.takeIf { it.length == 16 }
                    ?: UUID
                        .randomUUID()
                        .toString()
                        .replace("-", "")
                        .takeLast(16)
                        .uppercase()
                        .also { putState(session, "node", it) }
            SyncClock(node).also { clock ->
                restore(session, clock)
                clocks[session] = clock
            }
        }

    fun restore(
        session: SqlSession,
        clock: SyncClock,
    ) {
        clock.restoreIfBehind(state(session, "clock"))
        clock.restoreIfBehind(state(session, "lastRemote"))
    }

    /** [recordLocal] with the session's clock and any value type; a write that changes nothing is skipped. */
    fun write(
        session: SqlSession,
        dataset: String,
        row: String,
        column: String,
        value: Any?,
    ) {
        val raw = SyncValues.raw(value)
        val current = readCell(session, dataset, row, column)
        if (current != null && column in columns[dataset].orEmpty() && current.second == SyncValues.canonical(column, raw)) {
            return
        }
        recordLocal(session, clockFor(session), dataset, row, column, raw)
    }

    /**
     * Writes several cells of one row. A new row sends every cell, so desktop
     * never depends on its own column defaults; an existing row skips cells that
     * already hold the value.
     */
    fun writeRow(
        session: SqlSession,
        dataset: String,
        row: String,
        vararg values: Pair<String, Any?>,
    ) {
        val exists = readCell(session, dataset, row, "id") != null
        values.forEach { (column, value) ->
            if (exists) {
                write(session, dataset, row, column, value)
            } else {
                recordLocal(session, clockFor(session), dataset, row, column, SyncValues.raw(value))
            }
        }
    }

    fun recordLocal(
        session: SqlSession,
        clock: SyncClock,
        dataset: String,
        row: String,
        column: String,
        value: String?,
    ) {
        ensure(session)
        if (dataset == "rules") RuleCache.invalidate()
        val created = dataset in links && readCell(session, dataset, row, "id") == null
        val stamp = clock.send()
        session.transaction {
            captures[session]?.takeIf { column in columns[dataset].orEmpty() }?.let { cells ->
                val before = readCell(session, dataset, row, column)
                cells.add(
                    JournalCell(
                        dataset = dataset,
                        row = row,
                        column = column,
                        old = before?.second,
                        new = SyncValues.canonical(column, value),
                        rowExisted = before != null,
                    ),
                )
            }
            writeCell(session, dataset, row, column, value)
            session.exec(
                "INSERT INTO messages (timestamp, dataset, row, column, value, pending) VALUES (?, ?, ?, ?, ?, 1)",
                listOf(stamp, dataset, row, column, SyncValues.serialize(column, value)),
            )
            writeState(session, "clock", stamp)
            if (created) linkToItself(session, clock, dataset, row)
        }
        localWrites.set(localWrites.get() + 1)
    }

    /** `insertCategory` / `insertPayee`: the new row's link points at itself, so desktop can see it. */
    private fun linkToItself(
        session: SqlSession,
        clock: SyncClock,
        dataset: String,
        row: String,
    ) {
        val (table, column) = links[dataset] ?: return
        if (columnsOf(session, table).isEmpty()) return
        if (session.query("SELECT 1 AS x FROM $table WHERE id = ?", listOf(row)).isNotEmpty()) return
        recordLocal(session, clock, table, row, column, row)
    }

    /**
     * Gives every category and payee that lacks one its link row (phone files made before the
     * link tables were kept), then points transactions at what their links say, so a payee
     * merged or a category deleted into another on desktop reads the same here. The link rows go
     * to the server when the file is synced; the transaction repointing stays on this phone,
     * because desktop reads the same result through the links.
     */
    fun repairLinks(
        session: SqlSession,
        clock: SyncClock? = null,
    ) {
        if (links.values.any { (table, _) -> columnsOf(session, table).isEmpty() }) return
        val synced = !state(session, "cloudFileId").isNullOrBlank()
        session.transaction {
            for ((dataset, link) in links) {
                val (table, column) = link
                val missing =
                    session
                        .query("SELECT d.id AS id FROM $dataset d WHERE NOT EXISTS (SELECT 1 FROM $table m WHERE m.id = d.id)")
                        .mapNotNull { it.str("id") }
                for (id in missing) {
                    if (synced) {
                        recordLocal(session, clock ?: clockFor(session), table, id, column, id)
                    } else {
                        session.exec("INSERT OR IGNORE INTO $table (id, ${quote(column)}) VALUES (?, ?)", listOf(id, id))
                    }
                }
            }
            session.exec(
                """
                UPDATE transactions
                SET category = (SELECT m.transferId FROM category_mapping m WHERE m.id = transactions.category)
                WHERE category IN (
                    SELECT id FROM category_mapping WHERE transferId IS NOT NULL AND transferId != id
                )
                """.trimIndent(),
            )
            session.exec(
                """
                UPDATE transactions
                SET description = (SELECT m.targetId FROM payee_mapping m WHERE m.id = transactions.description)
                WHERE description IN (
                    SELECT id FROM payee_mapping WHERE targetId IS NOT NULL AND targetId != id
                )
                """.trimIndent(),
            )
        }
    }

    internal fun beginCapture(session: SqlSession): MutableList<JournalCell>? {
        if (captures.containsKey(session)) return null
        return mutableListOf<JournalCell>().also { captures[session] = it }
    }

    internal fun endCapture(session: SqlSession) {
        captures.remove(session)
    }

    /**
     * The cell's current value, canonical, paired with true; null when the row
     * does not exist. A column the file lacks reads as null.
     */
    internal fun readCell(
        session: SqlSession,
        dataset: String,
        row: String,
        column: String,
    ): Pair<Boolean, String?>? {
        val known = columnsOf(session, dataset)
        if (known.isEmpty()) return null
        val key = rowKey(session, dataset, row) ?: return null
        if (column !in known) {
            return if (session.query("SELECT 1 AS x FROM $dataset WHERE id = ?", listOf(key)).isEmpty()) null else true to null
        }
        val found = session.query("SELECT ${quote(column)} AS v FROM $dataset WHERE id = ?", listOf(key)).firstOrNull()
        return found?.let { true to SyncValues.canonical(column, it.values["v"]) }
    }

    /** Cells a created row gets on undo: a tombstone where the dataset has one. */
    internal fun hasTombstone(dataset: String): Boolean = "tombstone" in columns[dataset].orEmpty()

    internal fun isIdentity(column: String): Boolean = column in identityColumns

    /**
     * Stores a server message and, as Actual does, writes its value only when it is the newest
     * message for that cell: a message that arrives late (from a device that was offline) never
     * overwrites a newer value. A pending phone value it differs from is kept as a conflict.
     */
    fun applyRemote(
        session: SqlSession,
        timestamp: String,
        message: CellMessage,
    ): ApplyOutcome {
        ensure(session)
        if (message.dataset == "rules") RuleCache.invalidate()
        if (session.query("SELECT timestamp FROM messages WHERE timestamp = ?", listOf(timestamp)).isNotEmpty()) {
            return ApplyOutcome.Duplicate
        }
        val newest =
            session
                .query(
                    "SELECT MAX(timestamp) AS t FROM messages WHERE dataset = ? AND row = ? AND column = ?",
                    listOf(message.dataset, message.row, message.column),
                ).firstOrNull()
                ?.str("t")
        val pending =
            session
                .query(
                    """
                    SELECT value, timestamp FROM messages
                    WHERE dataset = ? AND row = ? AND column = ? AND pending = 1
                    ORDER BY timestamp DESC
                    """.trimIndent(),
                    listOf(message.dataset, message.row, message.column),
                ).firstOrNull()
        val remote = SyncValues.deserialize(message.value)
        var outcome = ApplyOutcome.Applied
        session.transaction {
            session.exec(
                "INSERT INTO messages (timestamp, dataset, row, column, value, pending) VALUES (?, ?, ?, ?, ?, 0)",
                listOf(timestamp, message.dataset, message.row, message.column, message.value),
            )
            val local = pending?.let { SyncValues.deserialize(it.str("value")) }
            if (pending != null &&
                SyncValues.canonical(message.column, local) != SyncValues.canonical(message.column, remote)
            ) {
                val id = "${message.dataset}|${message.row}|${message.column}"
                session.exec(
                    """
                    INSERT OR REPLACE INTO conflicts (
                        id, dataset, row, column, local_value, remote_value, local_timestamp, remote_timestamp, seen
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0)
                    """.trimIndent(),
                    listOf(
                        id,
                        message.dataset,
                        message.row,
                        message.column,
                        local,
                        remote,
                        pending.str("timestamp"),
                        timestamp,
                    ),
                )
                outcome = ApplyOutcome.Conflict
            }
            if (newest == null || timestamp > newest) writeCell(session, message.dataset, message.row, message.column, remote)
        }
        return outcome
    }

    /** Records a conflict that no pending message caused, such as an undo of a cell changed remotely. */
    fun recordConflict(
        session: SqlSession,
        cell: JournalCell,
        current: String?,
    ) {
        ensure(session)
        val remoteStamp =
            session
                .query(
                    """
                    SELECT timestamp FROM messages
                    WHERE dataset = ? AND row = ? AND column = ?
                    ORDER BY timestamp DESC LIMIT 1
                    """.trimIndent(),
                    listOf(cell.dataset, cell.row, cell.column),
                ).firstOrNull()
                ?.str("timestamp")
        session.exec(
            """
            INSERT OR REPLACE INTO conflicts (
                id, dataset, row, column, local_value, remote_value, local_timestamp, remote_timestamp, seen
            ) VALUES (?, ?, ?, ?, ?, ?, NULL, ?, 0)
            """.trimIndent(),
            listOf(
                "${cell.dataset}|${cell.row}|${cell.column}",
                cell.dataset,
                cell.row,
                cell.column,
                cell.old,
                current,
                remoteStamp,
            ),
        )
    }

    fun hasPending(session: SqlSession): Boolean {
        ensure(session)
        return session.query("SELECT 1 AS n FROM messages WHERE pending = 1 LIMIT 1").isNotEmpty()
    }

    /** Messages the server has not stored yet, oldest first. */
    fun pendingMessages(session: SqlSession): List<StoredMessage> {
        ensure(session)
        return session
            .query("SELECT timestamp, dataset, row, column, value FROM messages WHERE pending = 1 ORDER BY timestamp")
            .map { row ->
                StoredMessage(
                    timestamp = row.str("timestamp").orEmpty(),
                    dataset = row.str("dataset").orEmpty(),
                    row = row.str("row").orEmpty(),
                    column = row.str("column").orEmpty(),
                    value = row.str("value"),
                )
            }
    }

    /**
     * Puts [messages] back as pending into a freshly downloaded file, writing each value unless the
     * file already holds a newer message for that cell, so the next sync sends them.
     */
    fun restorePending(
        session: SqlSession,
        messages: List<StoredMessage>,
    ) {
        if (messages.isEmpty()) return
        ensure(session)
        session.transaction {
            messages.sortedBy { it.timestamp }.forEach { message ->
                if (session.query("SELECT 1 AS x FROM messages WHERE timestamp = ?", listOf(message.timestamp)).isNotEmpty()) {
                    return@forEach
                }
                val newest =
                    session
                        .query(
                            "SELECT MAX(timestamp) AS t FROM messages WHERE dataset = ? AND row = ? AND column = ?",
                            listOf(message.dataset, message.row, message.column),
                        ).firstOrNull()
                        ?.str("t")
                session.exec(
                    "INSERT INTO messages (timestamp, dataset, row, column, value, pending) VALUES (?, ?, ?, ?, ?, 1)",
                    listOf(message.timestamp, message.dataset, message.row, message.column, message.value),
                )
                if (newest == null || message.timestamp > newest) {
                    writeCell(session, message.dataset, message.row, message.column, SyncValues.deserialize(message.value))
                }
            }
            val latest = messages.maxOf { it.timestamp }
            if ((state(session, "clock") ?: "") < latest) writeState(session, "clock", latest)
        }
    }

    /** The merkle trie of every message the server should hold, pruned as the server prunes it. */
    fun merkle(session: SqlSession): SyncMerkle {
        ensure(session)
        return SyncMerkle.build(
            session.query("SELECT timestamp FROM messages WHERE pending = 0").mapNotNull { it.str("timestamp") },
        )
    }

    /** The server stored these messages; they are no longer pending, conflict or not. */
    fun acceptPending(
        session: SqlSession,
        timestamps: List<String>,
    ) {
        timestamps.forEach { stamp ->
            session.exec("UPDATE messages SET pending = 0 WHERE timestamp = ?", listOf(stamp))
        }
    }

    /**
     * Once per budget: rules, schedules and next dates written with plain SQL
     * before spec 010 get pending messages, so desktop finally sees them.
     */
    fun backfill(
        session: SqlSession,
        clock: SyncClock,
    ): Int {
        ensure(session)
        if (state(session, BACKFILL_STATE) != null) return 0
        if (state(session, "cloudFileId").isNullOrBlank()) return 0
        var emitted = 0
        session.transaction {
            for (dataset in listOf("rules", "schedules", "schedules_next_date")) {
                val known = columnsOf(session, dataset)
                if (known.isEmpty()) continue
                val live = if ("tombstone" in known) "WHERE IFNULL(t.tombstone, 0) = 0" else ""
                val rows =
                    session.query(
                        """
                        SELECT t.* FROM $dataset t $live
                        ${if (live.isEmpty()) "WHERE" else "AND"} NOT EXISTS (
                            SELECT 1 FROM messages m WHERE m.dataset = ? AND m.row = t.id
                        )
                        """.trimIndent(),
                        listOf(dataset),
                    )
                for (row in rows) {
                    val id = row.str("id") ?: continue
                    for (column in columns.getValue(dataset)) {
                        if (column !in known) continue
                        var value = SyncValues.raw(row.values[column])
                        if (column == "local_next_date" || column == "base_next_date") value = ScheduleDates.toStored(value)
                        recordLocal(session, clock, dataset, id, column, value)
                        emitted++
                    }
                }
            }
            writeState(session, BACKFILL_STATE, "1")
        }
        return emitted
    }

    /** A downloaded or freshly uploaded file matches the server; nothing to backfill. */
    fun markBackfilled(session: SqlSession) {
        putState(session, BACKFILL_STATE, "1")
    }

    private fun writeCell(
        session: SqlSession,
        dataset: String,
        row: String,
        column: String,
        value: String?,
    ) {
        val allowed = columns[dataset] ?: return
        if (column !in allowed) return
        if (column !in columnsOf(session, dataset)) return
        val key = rowKey(session, dataset, row) ?: return
        ensureRow(session, dataset, key)
        session.exec("UPDATE $dataset SET ${quote(column)} = ? WHERE id = ?", listOf(store(column, value), key))
    }

    private fun store(
        column: String,
        value: String?,
    ): Any? {
        if (column !in numericColumns) return value
        val fallback: Long? = if (column in notNullNumeric) 0L else null
        if (value == null) return fallback
        value.toLongOrNull()?.let { return it }
        val parsed = value.toDoubleOrNull() ?: return fallback
        return if (parsed % 1.0 == 0.0 && kotlin.math.abs(parsed) < 9.0e15) parsed.toLong() else parsed
    }

    /**
     * `zero_budget_months.id` is `2026-10` in desktop files and an integer
     * `202610` in files the phone created before spec 010.
     */
    private fun rowKey(
        session: SqlSession,
        dataset: String,
        row: String,
    ): Any? {
        if (dataset != "zero_budget_months") return row
        val compact = row.replace("-", "")
        val integer = columnsOf(session, dataset)["id"].orEmpty().uppercase().contains("INT")
        if (integer) return compact.toLongOrNull()
        return if (compact.length == 6 && compact.all { it.isDigit() }) compact.take(4) + "-" + compact.drop(4) else row
    }

    private fun columnsOf(
        session: SqlSession,
        dataset: String,
    ): Map<String, String> {
        val cache = tableColumns.getOrPut(session) { HashMap() }
        cache[dataset]?.let { if (it.isNotEmpty()) return it }
        val found =
            session
                .query("PRAGMA table_info($dataset)")
                .mapNotNull { info -> info.str("name")?.let { it to info.str("type").orEmpty() } }
                .toMap()
        cache[dataset] = found
        return found
    }

    /** Forget cached table shapes after a schema change in this session. */
    internal fun forgetShapes(session: SqlSession) {
        tableColumns.remove(session)
    }

    private fun quote(column: String): String = "\"" + column.replace("\"", "") + "\""

    private fun ensureRow(
        session: SqlSession,
        dataset: String,
        key: Any?,
    ) {
        when (dataset) {
            "preferences" -> session.exec("INSERT OR IGNORE INTO preferences (id, value) VALUES (?, '')", listOf(key))
            "accounts" -> session.exec("INSERT OR IGNORE INTO accounts (id, name) VALUES (?, '')", listOf(key))
            "payees" -> session.exec("INSERT OR IGNORE INTO payees (id, name) VALUES (?, '')", listOf(key))
            "category_groups" ->
                session.exec("INSERT OR IGNORE INTO category_groups (id, name) VALUES (?, '')", listOf(key))
            "categories" -> session.exec("INSERT OR IGNORE INTO categories (id, name) VALUES (?, '')", listOf(key))
            "transactions" -> session.exec("INSERT OR IGNORE INTO transactions (id, amount) VALUES (?, 0)", listOf(key))
            "zero_budgets" ->
                session.exec(
                    "INSERT OR IGNORE INTO zero_budgets (id, month, category, amount, carryover) VALUES (?, 0, '', 0, 0)",
                    listOf(key),
                )
            "reflect_budgets" ->
                session.exec(
                    "INSERT OR IGNORE INTO reflect_budgets (id, month, category, amount, carryover) VALUES (?, 0, '', 0, 0)",
                    listOf(key),
                )
            "zero_budget_months" ->
                session.exec("INSERT OR IGNORE INTO zero_budget_months (id, buffered) VALUES (?, 0)", listOf(key))
            "notes" -> session.exec("INSERT OR IGNORE INTO notes (id) VALUES (?)", listOf(key))
            "banks" -> session.exec("INSERT OR IGNORE INTO banks (id) VALUES (?)", listOf(key))
            "cleanup_groups" -> session.exec("INSERT OR IGNORE INTO cleanup_groups (id, name) VALUES (?, '')", listOf(key))
            "category_mapping" -> session.exec("INSERT OR IGNORE INTO category_mapping (id) VALUES (?)", listOf(key))
            "payee_mapping" -> session.exec("INSERT OR IGNORE INTO payee_mapping (id) VALUES (?)", listOf(key))
            "rules" -> session.exec("INSERT OR IGNORE INTO rules (id) VALUES (?)", listOf(key))
            "schedules" -> session.exec("INSERT OR IGNORE INTO schedules (id, rule) VALUES (?, '')", listOf(key))
            "schedules_next_date" ->
                session.exec("INSERT OR IGNORE INTO schedules_next_date (id, schedule_id) VALUES (?, '')", listOf(key))
        }
    }
}

object BudgetEdits {
    fun assignmentId(
        month: Int,
        categoryId: String,
    ): String = "$month-$categoryId"

    fun assign(
        session: SqlSession,
        clock: SyncClock,
        month: Int,
        categoryId: String,
        amount: Long,
    ) {
        // Actual's `setBudget`: update the row already there for (month, category), else insert one.
        // Tracking files keep budgets in reflect_budgets.
        val tracking =
            session
                .query("SELECT value FROM preferences WHERE id = 'budgetType'")
                .firstOrNull()
                ?.str("value") == "tracking"
        val table = if (tracking) "reflect_budgets" else "zero_budgets"
        val existing =
            session
                .query("SELECT id FROM $table WHERE month = ? AND category = ?", listOf(month, categoryId))
                .firstOrNull()
                ?.str("id")
        if (existing != null) {
            SyncSchema.recordLocal(session, clock, table, existing, "amount", amount.toString())
            return
        }
        val id = assignmentId(month, categoryId)
        SyncSchema.recordLocal(session, clock, table, id, "month", month.toString())
        SyncSchema.recordLocal(session, clock, table, id, "category", categoryId)
        SyncSchema.recordLocal(session, clock, table, id, "amount", amount.toString())
        SyncSchema.recordLocal(session, clock, table, id, "carryover", "0")
    }

    fun addTransaction(
        session: SqlSession,
        clock: SyncClock,
        today: LocalDate,
        payeeName: String,
        amountMinor: Long,
        ids: () -> String,
    ): String {
        val account =
            session
                .query(
                    """
                    SELECT id FROM accounts
                    WHERE IFNULL(offbudget, 0) = 0 AND IFNULL(tombstone, 0) = 0
                    LIMIT 1
                    """.trimIndent(),
                ).firstOrNull()
                ?.str("id")
        val accountId =
            account ?: ids().also { created ->
                SyncSchema.recordLocal(session, clock, "accounts", created, "name", "checking")
                SyncSchema.recordLocal(session, clock, "accounts", created, "offbudget", "0")
                SyncSchema.recordLocal(session, clock, "accounts", created, "closed", "0")
                SyncSchema.recordLocal(session, clock, "accounts", created, "tombstone", "0")
            }
        val payeeId = ids()
        SyncSchema.recordLocal(session, clock, "payees", payeeId, "name", payeeName)
        SyncSchema.recordLocal(session, clock, "payees", payeeId, "tombstone", "0")
        val transactionId = ids()
        val date = today.year * 10_000 + today.monthValue * 100 + today.dayOfMonth
        SyncSchema.recordLocal(session, clock, "transactions", transactionId, "acct", accountId)
        SyncSchema.recordLocal(session, clock, "transactions", transactionId, "amount", amountMinor.toString())
        SyncSchema.recordLocal(session, clock, "transactions", transactionId, "description", payeeId)
        SyncSchema.recordLocal(session, clock, "transactions", transactionId, "date", date.toString())
        SyncSchema.recordLocal(session, clock, "transactions", transactionId, "isParent", "0")
        SyncSchema.recordLocal(session, clock, "transactions", transactionId, "isChild", "0")
        SyncSchema.recordLocal(session, clock, "transactions", transactionId, "tombstone", "0")
        return transactionId
    }
}
