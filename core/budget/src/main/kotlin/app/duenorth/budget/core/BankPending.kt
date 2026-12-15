package app.duenorth.budget.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pending bank rows, the way Actual keeps them: a synced row carries the bank's copy in `raw_synced_data`, and
 * one the bank had not posted (`booked: false`) comes in not cleared. It stays pending until it is cleared, which
 * the sync does when the bank posts it, or the person does by hand. A locked row is never pending.
 */
object BankPending {
    /** A pending row and its posted copy sit this close, as Actual's own matching allows. */
    const val POSTED_WITHIN_DAYS = 7

    private val json = Json { ignoreUnknownKeys = true }

    fun isPending(
        rawSyncedData: String?,
        cleared: Boolean,
        reconciled: Boolean,
    ): Boolean = !cleared && !reconciled && unbooked(rawSyncedData)

    /** The bank's copy says it had not posted the row. */
    fun unbooked(rawSyncedData: String?): Boolean {
        if (rawSyncedData.isNullOrBlank() || !rawSyncedData.contains("booked")) return false
        val row = runCatching { json.parseToJsonElement(rawSyncedData) as? JsonObject }.getOrNull() ?: return false
        return row["booked"]?.jsonPrimitive?.booleanOrNull == false
    }

    /**
     * The bank's copy of a pending row the sync deleted because the bank stopped sending it, marked so: a row the bank
     * dropped is not one the person deleted, and a charge the bank posts later still comes in.
     */
    fun markDropped(rawSyncedData: String?): String? {
        if (rawSyncedData.isNullOrBlank()) return rawSyncedData
        val row = runCatching { json.parseToJsonElement(rawSyncedData) as? JsonObject }.getOrNull() ?: return rawSyncedData
        return JsonObject(row + (DROPPED_KEY to JsonPrimitive(true))).toString()
    }

    /** The sync deleted this pending row because the bank dropped it; see [markDropped]. */
    fun dropped(rawSyncedData: String?): Boolean {
        if (rawSyncedData.isNullOrBlank() || !rawSyncedData.contains(DROPPED_KEY)) return false
        val row = runCatching { json.parseToJsonElement(rawSyncedData) as? JsonObject }.getOrNull() ?: return false
        return (row[DROPPED_KEY] as? JsonPrimitive)?.booleanOrNull == true
    }

    private const val DROPPED_KEY = "dueNorthDropped"

    /**
     * The bank's copy of a row merged into another, marked so: a merge is not a delete, and Actual's "reimport
     * deleted" switch must not bring the merged-away copy back. A row with no copy gets one holding just the mark.
     */
    fun markMerged(rawSyncedData: String?): String {
        val row =
            rawSyncedData
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
                ?: JsonObject(emptyMap())
        return JsonObject(row + (MERGED_KEY to JsonPrimitive(true))).toString()
    }

    /** This row was merged into another; see [markMerged]. */
    fun merged(rawSyncedData: String?): Boolean {
        if (rawSyncedData.isNullOrBlank() || !rawSyncedData.contains(MERGED_KEY)) return false
        val row = runCatching { json.parseToJsonElement(rawSyncedData) as? JsonObject }.getOrNull() ?: return false
        return (row[MERGED_KEY] as? JsonPrimitive)?.booleanOrNull == true
    }

    private const val MERGED_KEY = "dueNorthMerged"

    /**
     * A bank row still known by its pending id though it is no longer pending: cleared or locked by hand, or by a
     * merge with a cleared row, before the bank posted it. Its posted copy, under a new id, still stands for it.
     */
    fun unsettled(
        rawSyncedData: String?,
        financialId: String?,
    ): Boolean = unbooked(rawSyncedData) && !financialId.isNullOrBlank() && bankId(rawSyncedData) == financialId

    /** The bank's own id for the row in its copy: what it sent while the row was pending, for a row cleared since. */
    fun bankId(rawSyncedData: String?): String? {
        if (rawSyncedData.isNullOrBlank()) return null
        val row = runCatching { json.parseToJsonElement(rawSyncedData) as? JsonObject }.getOrNull() ?: return null
        return (row["transactionId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    /**
     * SQL that is true when the transaction aliased [t] came from the bank and the bank has not posted it yet: the
     * same rule as [isPending]. A split's parts go by their parent, which holds the bank's copy and the cleared flag.
     */
    fun pendingSql(t: String): String =
        """
        EXISTS (
            SELECT 1 FROM transactions src
            WHERE src.id = CASE WHEN IFNULL($t.isChild, 0) = 1 THEN $t.parent_id ELSE $t.id END
                AND IFNULL(src.cleared, 0) = 0
                AND IFNULL(src.reconciled, 0) = 0
                AND REPLACE(REPLACE(src.raw_synced_data, ' ', ''), char(10), '') LIKE '%"booked":false%'
        )
        """.trimIndent()
}
