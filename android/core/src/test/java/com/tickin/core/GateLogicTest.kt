package com.tickin.core

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

class GateLogicTest {
    private fun ticket() = Ticket("a", 1001, 1, "active", "C", "Class", "R1", "Ada")

    @Test
    fun onlyFirstEntryIsAccepted() {
        val ticket = ticket()
        assertTrue(GateLogic.decide(ticket, 1, "IN", 1, false).accepted)
        ticket.entryCount = 1
        assertEquals("ALREADY_USED", GateLogic.decide(ticket, 1, "IN", 1, false).reason)
    }

    @Test
    fun mergeKeepsAcceptedAndVoidedFlags() {
        val scan = Scan("x", "a", 1, "IN", false, "NO", Instant.EPOCH)
        val merged = GateLogic.merge(
            listOf(scan),
            listOf(scan.copy(accepted = true, reason = "OK", voided = true))
        ).single()
        assertTrue(merged.accepted)
        assertTrue(merged.voided)
    }

    @Test
    fun higherCodeVersionRequestsSync() {
        assertEquals("NOT_SYNCED", GateLogic.decide(ticket(), 2, "IN", 1, false).reason)
        assertEquals("OLD_CODE", GateLogic.decide(ticket(), 0, "IN", 1, false).reason)
    }

    @Test
    fun recomputeUsesLiveScansAndFlagsLaterEntries() {
        val ticket = ticket()
        val live = Instant.parse("2026-01-01T00:00:00Z")
        val scans = listOf(
            Scan("before", "a", 1, "IN", true, "OK", live.minusSeconds(1)),
            Scan("first", "a", 1, "IN", true, "OK", live),
            Scan("second", "a", 1, "IN", true, "OK", live.plusSeconds(1))
        )

        val counters = GateLogic.recompute(ticket, scans, live, false, 1)

        assertEquals(2, counters.entryCount)
        assertEquals(setOf("second"), counters.conflictScanIds)
        assertEquals(live, counters.firstEntryAt)
        assertTrue(ticket.inside)
    }

    @Test
    fun rosterHashMatchesSupabaseWireFormat() {
        assertEquals(
            "3291764a265a3ac505ae7f5d71e3f4f5bcbe5aa3523927546b28bd012019700d",
            GateLogic.rosterHash(listOf(ticket()))
        )
    }

    @Test
    fun qrVerificationRequiresSignatureAndMatchingEvent() {
        val pair = keyPair()
        val payload = JSONObject()
            .put("e", "AD2026")
            .put("t", "00000000-0000-0000-0000-000000000001")
            .put("v", 1)
            .put("n", 1001)
            .put("c", "BSCS-5A")
            .put("r", "R-001")
            .put("s", "Ayesha Khan")
            .toString()
        val qr = sign(payload, pair.private as Ed25519PrivateKeyParameters)
        val publicKey = Base64.getUrlEncoder().withoutPadding()
            .encodeToString((pair.public as Ed25519PublicKeyParameters).encoded)

        val verified = TicketQr.verify(qr, "AD2026", publicKey)
        val wrongEvent = TicketQr.verify(qr, "AD2025", publicKey)
        val changedPayload = qr.replace("AD1.", "AD2.")

        assertTrue(verified is QrVerification.Valid)
        assertEquals("Ayesha Khan", (verified as QrVerification.Valid).ticket.name)
        assertEquals(QrVerification.Invalid("WRONG_EVENT"), wrongEvent)
        assertTrue(TicketQr.verify(changedPayload, "AD2026", publicKey) is QrVerification.Invalid)
    }

    private fun keyPair(): AsymmetricCipherKeyPair =
        Ed25519KeyPairGenerator().run {
            init(Ed25519KeyGenerationParameters(SecureRandom()))
            generateKeyPair()
        }

    private fun sign(payload: String, key: Ed25519PrivateKeyParameters): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val encoded = encoder.encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
        val message = "AD1.$encoded".toByteArray(StandardCharsets.US_ASCII)
        val signer = Ed25519Signer().apply {
            init(true, key)
            update(message, 0, message.size)
        }
        return "AD1.$encoded.${encoder.encodeToString(signer.generateSignature())}"
    }
}
