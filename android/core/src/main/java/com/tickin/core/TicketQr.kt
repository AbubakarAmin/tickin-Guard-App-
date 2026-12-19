package com.tickin.core

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONException
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

data class QrTicket(
    val eventCode: String,
    val ticketId: String,
    val codeVersion: Int,
    val ticketNo: Int,
    val classCode: String,
    val rollNo: String,
    val name: String
)

sealed interface QrVerification {
    data class Valid(val ticket: QrTicket) : QrVerification
    data class Invalid(val reason: String) : QrVerification
}

object TicketQr {
    private const val PREFIX = "AD1"

    fun verify(qr: String, expectedEventCode: String, encodedPublicKey: String): QrVerification {
        val parts = qr.split('.')
        if (parts.size != 3 || parts[0] != PREFIX || parts[1].isBlank() || parts[2].isBlank()) {
            return QrVerification.Invalid("BAD_FORMAT")
        }

        val payloadBytes: ByteArray
        val signatureBytes: ByteArray
        val publicKeyBytes: ByteArray
        try {
            val decoder = Base64.getUrlDecoder()
            payloadBytes = decoder.decode(parts[1])
            signatureBytes = decoder.decode(parts[2])
            publicKeyBytes = decoder.decode(encodedPublicKey)
        } catch (_: IllegalArgumentException) {
            return QrVerification.Invalid("BAD_ENCODING")
        }
        if (publicKeyBytes.size != Ed25519PublicKeyParameters.KEY_SIZE ||
            signatureBytes.size != 64
        ) {
            return QrVerification.Invalid("BAD_KEY_OR_SIGNATURE")
        }

        val message = "$PREFIX.${parts[1]}".toByteArray(StandardCharsets.US_ASCII)
        val validSignature = try {
            Ed25519Signer().apply {
                init(false, Ed25519PublicKeyParameters(publicKeyBytes, 0))
                update(message, 0, message.size)
            }.verifySignature(signatureBytes)
        } catch (_: IllegalArgumentException) {
            false
        }
        if (!validSignature) return QrVerification.Invalid("BAD_SIGNATURE")

        val payload = try {
            JSONObject(String(payloadBytes, StandardCharsets.UTF_8))
        } catch (_: JSONException) {
            return QrVerification.Invalid("BAD_PAYLOAD")
        }
        return try {
            val ticket = QrTicket(
                eventCode = payload.getString("e"),
                ticketId = payload.getString("t"),
                codeVersion = payload.getInt("v"),
                ticketNo = payload.getInt("n"),
                classCode = payload.getString("c"),
                rollNo = payload.getString("r"),
                name = payload.getString("s")
            )
            if (ticket.eventCode != expectedEventCode) {
                QrVerification.Invalid("WRONG_EVENT")
            } else if (ticket.ticketId.isBlank() || ticket.codeVersion < 1 || ticket.ticketNo < 1 ||
                ticket.classCode.isBlank() || ticket.rollNo.isBlank() || ticket.name.isBlank()
            ) {
                QrVerification.Invalid("BAD_PAYLOAD")
            } else {
                QrVerification.Valid(ticket)
            }
        } catch (_: JSONException) {
            QrVerification.Invalid("BAD_PAYLOAD")
        }
    }
}
