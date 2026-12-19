package com.tickin.core

import java.security.MessageDigest
import java.time.Instant

data class Ticket(
    val id: String,
    val ticketNo: Int,
    val codeVersion: Int,
    val status: String,
    val classCode: String,
    val className: String,
    val rollNo: String,
    val name: String,
    var entryCount: Int = 0,
    var inside: Boolean = false,
    var firstEntryAt: Instant? = null
)

data class Scan(
    val scanId: String,
    val ticketRef: String,
    val codeVersion: Int,
    val direction: String,
    val accepted: Boolean,
    val reason: String,
    val scannedAt: Instant,
    val voided: Boolean = false,
    val source: String = "HOST",
    val isConflict: Boolean = false
)

data class Decision(val accepted: Boolean, val reason: String)

data class TicketCounters(
    val entryCount: Int,
    val inside: Boolean,
    val firstEntryAt: Instant?,
    val conflictScanIds: Set<String>
)

object GateLogic {
    fun rosterHash(tickets: List<Ticket>): String {
        val text = tickets.sortedBy { it.ticketNo }.joinToString("\n") {
            listOf(
                it.id,
                it.ticketNo,
                it.codeVersion,
                it.status,
                it.classCode,
                it.className,
                it.rollNo,
                it.name
            ).joinToString("|")
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun decide(
        ticket: Ticket?,
        codeVersion: Int,
        direction: String,
        maxEntries: Int,
        exitScanning: Boolean
    ): Decision = when {
        direction !in setOf("IN", "OUT") -> Decision(false, "BAD_REQUEST")
        maxEntries < 1 -> Decision(false, "BAD_REQUEST")
        ticket == null -> Decision(false, "UNKNOWN_TICKET")
        codeVersion < ticket.codeVersion -> Decision(false, "OLD_CODE")
        codeVersion > ticket.codeVersion -> Decision(false, "NOT_SYNCED")
        ticket.status != "active" -> Decision(false, "REVOKED")
        direction == "OUT" && !exitScanning -> Decision(false, "EXIT_DISABLED")
        direction == "OUT" && !ticket.inside -> Decision(false, "NOT_INSIDE")
        direction == "IN" && exitScanning && ticket.inside -> Decision(false, "ALREADY_INSIDE")
        direction == "IN" && !exitScanning && ticket.entryCount >= maxEntries ->
            Decision(false, "ALREADY_USED")
        else -> Decision(true, "OK")
    }

    fun merge(existing: List<Scan>, incoming: List<Scan>): List<Scan> =
        (existing + incoming)
            .groupBy { it.scanId }
            .toSortedMap()
            .values
            .map { sameId ->
                val ordered = sameId.sortedWith(compareBy<Scan>({ it.scannedAt }, { it.source }, { it.reason }))
                val acceptedScan = ordered.firstOrNull { it.accepted }
                val winner = acceptedScan ?: ordered.first()
                winner.copy(
                    accepted = acceptedScan != null,
                    reason = acceptedScan?.reason ?: winner.reason,
                    source = acceptedScan?.source ?: winner.source,
                    voided = sameId.any { it.voided },
                    isConflict = sameId.any { it.isConflict }
                )
            }

    fun recompute(
        ticket: Ticket,
        scans: List<Scan>,
        liveFrom: Instant?,
        exitScanning: Boolean,
        maxEntries: Int
    ): TicketCounters {
        var count = 0
        var inside = false
        var firstEntryAt: Instant? = null
        val conflicts = mutableSetOf<String>()
        scans.asSequence()
            .filter {
                it.ticketRef == ticket.id && it.accepted && !it.voided &&
                    (liveFrom == null || !it.scannedAt.isBefore(liveFrom))
            }
            .sortedWith(compareBy<Scan>({ it.scannedAt }, { it.scanId }))
            .forEach { scan ->
                if (scan.direction == "IN") {
                    if ((exitScanning && inside) || (!exitScanning && count >= maxEntries)) {
                        conflicts += scan.scanId
                    }
                    count += 1
                    inside = true
                    if (firstEntryAt == null) firstEntryAt = scan.scannedAt
                } else if (scan.direction == "OUT") {
                    if (!inside) conflicts += scan.scanId
                    inside = false
                }
            }
        ticket.entryCount = count
        ticket.inside = inside
        ticket.firstEntryAt = firstEntryAt
        return TicketCounters(count, inside, firstEntryAt, conflicts)
    }
}
