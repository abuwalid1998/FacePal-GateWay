package example.facepal.sdk.core

import example.facepal.facereader.CaptureHost
import example.facepal.facereader.FaceCheckResult
import example.facepal.facereader.FaceReader
import java.math.BigDecimal
import java.time.Instant
import java.time.format.DateTimeFormatter

/** An account the bank offers for FacePal (payment-v1 AccountLink): a token reference, never a card number. */
data class AccountLink(val type: String, val reference: String, val label: String?, val default: Boolean) {
    init {
        require(type in setOf("iburaq_alias", "account_token", "network_token", "wallet")) { "unknown account type" }
        require(reference.length in 1..64) { "reference is 1 to 64 characters" }
        require(!looksLikeCardNumber(reference)) { "card numbers are never accepted; use a token reference" }
        require((label?.length ?: 0) <= 40) { "label is at most 40 characters" }
    }

    companion object {
        /** 13 to 19 digits (spaces or dashes allowed) passing Luhn: refused before it leaves the phone. */
        fun looksLikeCardNumber(s: String): Boolean {
            val digits = s.filter { it != ' ' && it != '-' }
            if (digits.length !in 13..19 || !digits.all { it.isDigit() }) return false
            var sum = 0
            digits.reversed().forEachIndexed { i, c ->
                var d = c - '0'
                if (i % 2 == 1) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
            }
            return sum % 10 == 0
        }
    }
}

/** Spending limits the customer chooses within the bank's caps (customer journey A.8). */
data class Limits(val perPayment: Money, val perDay: Money) {
    init {
        require(perPayment.currency == perDay.currency) { "limits are in one currency" }
        require(perPayment.value > BigDecimal.ZERO) { "the per-payment limit is above zero" }
        require(perPayment.value <= perDay.value) { "a single payment cannot exceed the daily limit" }
    }

    fun within(caps: Limits): Boolean =
        perPayment.currency == caps.perPayment.currency && perPayment.value <= caps.perPayment.value && perDay.value <= caps.perDay.value
}

/** What the bank's app gives the setup flow: it knows the customer, FacePal does not. */
data class SetupInput(
    val customerRef: String,
    /** The bank confirms the customer's iDplus identity and logged-in session (A.3). */
    val idplusVerified: Boolean,
    val accounts: List<AccountLink>,
    val bankCaps: Limits,
    val appVersion: String,
    /** Present when the customer adds a device to an existing FacePal. */
    val existingFpid: String? = null,
) {
    init {
        require(customerRef.length in 1..64) { "customer reference is 1 to 64 characters" }
        require(accounts.size in 1..10) { "one to ten accounts" }
        require(accounts.count { it.default } <= 1) { "at most one default account" }
    }
}

/** The consent the customer accepted on the consent screen (A.2), in the wording they read. */
data class Consent(val acceptedAt: Instant, val wordingVersion: String) {
    init {
        require(wordingVersion.isNotBlank()) { "the wording version is recorded with the consent" }
    }
}

/** A hardware key made for enrolment, with its attestation (A.6). */
data class EnrolmentKey(val key: DeviceKey, val keyStorage: String, val attestation: Attestation)

/** Makes the device key; on Android in StrongBox or the TEE, on iOS in the Secure Enclave. Fails closed. */
fun interface KeyMaker {
    fun create(): EnrolmentKey
}

/** The bank's own path to FacePal: its back end forwards the enrolment through its connector (payment-v1 createEnrolment). */
fun interface EnrolmentForwarder {
    fun forward(body: String, idempotencyKey: String): EnrolmentReceipt
}

data class EnrolmentReceipt(val fpid: String, val deviceId: String) {
    companion object {
        /** The createEnrolment answer (payment-v1 Enrolment), as the bank's back end passes it on. */
        fun parse(json: String): EnrolmentReceipt {
            val o =
                JSON.parseToJsonElement(json) as? kotlinx.serialization.json.JsonObject
                    ?: throw IllegalArgumentException("not an enrolment")
            val device = o["device"] as? kotlinx.serialization.json.JsonObject ?: throw IllegalArgumentException("no device")
            val deviceId = device.str("id")?.takeIf { Challenge.DEVICE_ID.matches(it) } ?: throw IllegalArgumentException("bad device ID")
            val fpid = o.str("fpid")?.takeIf { FPID.matches(it) } ?: throw IllegalArgumentException("bad FPID")
            return EnrolmentReceipt(fpid, deviceId)
        }

        private val FPID = Regex("^fp_[0-9A-HJKMNP-TV-Z]{26}$")
    }
}

/** Device signals the platform layer reads (A.4). */
data class DeviceCheck(val facts: DeviceFacts, val emulator: Boolean, val attestationAvailable: Boolean)

sealed interface SetupOutcome {
    data class Ready(val receipt: EnrolmentReceipt, val key: DeviceKey, val defaultAccount: AccountLink) : SetupOutcome

    /** A step failed; [code] maps to a message (Messages) and tells the bank's app what to offer next. */
    data class Stopped(val code: String) : SetupOutcome

    data object Cancelled : SetupOutcome
}

/**
 * The setup flow (customer journey Part A), steps 2 to 9. Each step checks before the next one
 * runs; nothing is sent to FacePal until every check on the phone has passed, and FacePal stays
 * optional: a stop always leaves the bank's usual way of paying in place.
 */
class Setup(
    private val reader: FaceReader,
    private val keys: KeyMaker,
    private val forwarder: EnrolmentForwarder,
    private val policy: DevicePolicy,
    private val sdkVersion: String,
    private val newIdempotencyKey: () -> String,
) {
    fun run(input: SetupInput, consent: Consent?, limits: Limits, device: DeviceCheck, host: CaptureHost): SetupOutcome {
        // A.2 consent and A.3 identity.
        consent ?: return SetupOutcome.Stopped("CONSENT_REQUIRED")
        if (!input.idplusVerified) return SetupOutcome.Stopped("IDENTITY_NOT_VERIFIED")
        if (!limits.within(input.bankCaps)) return SetupOutcome.Stopped("LIMITS_ABOVE_BANK_CAPS")
        // A.4 device check.
        if (policy.blockRooted && device.facts.rooted) return SetupOutcome.Stopped("DEVICE_ROOTED")
        if (policy.blockEmulators && device.emulator) return SetupOutcome.Stopped("DEVICE_EMULATOR")
        if (policy.requireAttestation && !device.attestationAvailable) return SetupOutcome.Stopped("ATTESTATION_UNAVAILABLE")
        // A.5 face scan: the template stays in the reader.
        val evidence = when (val r = reader.enrol(host)) {
            is FaceCheckResult.Passed -> r.evidence
            is FaceCheckResult.Failed -> return SetupOutcome.Stopped("FACE_SCAN_FAILED")
            is FaceCheckResult.Unavailable -> return SetupOutcome.Stopped("FACE_CHECK_UNAVAILABLE")
            FaceCheckResult.Cancelled -> return SetupOutcome.Cancelled
        }
        // A.6 key creation, attested in hardware; a failure here is never retried in software.
        val key = try {
            keys.create()
        } catch (e: KeyCreationFailed) {
            reader.deleteTemplate()
            return SetupOutcome.Stopped(e.code)
        }
        // A.7 registration through the bank.
        val record = EvidenceRecord.of(
            evidence,
            if (key.attestation.type ==
                "sandbox"
            ) {
                "not_available"
            } else {
                "passed"
            },
            device.facts,
            sdkVersion,
        )
        val body = enrolmentBody(input, consent, limits, device.facts, key, record)
        val receipt = try {
            forwarder.forward(body, newIdempotencyKey())
        } catch (e: FacePalProblem) {
            reader.deleteTemplate()
            return SetupOutcome.Stopped(e.code)
        }
        // A.8 accounts and limits are in the enrolment; A.9 ready.
        val default = input.accounts.firstOrNull { it.default } ?: input.accounts.first()
        return SetupOutcome.Ready(receipt, key.key, default)
    }

    /** The createEnrolment body (payment-v1 CreateEnrolment). No face image or template: there is no field for one. */
    fun enrolmentBody(
        input: SetupInput,
        consent: Consent,
        limits: Limits,
        facts: DeviceFacts,
        key: EnrolmentKey,
        evidence: EvidenceRecord,
    ): String {
        val pub = key.key.publicKey
        val accounts = input.accounts.joinToString(",") { a ->
            buildString {
                append("{\"type\":").append(quote(a.type)).append(",\"reference\":").append(quote(a.reference))
                a.label?.let { append(",\"label\":").append(quote(it)) }
                if (a.default) append(",\"default\":true")
                append('}')
            }
        }
        return buildString {
            append('{')
            input.existingFpid?.let { append("\"fpid\":").append(quote(it)).append(',') }
            append("\"customer_ref\":").append(quote(input.customerRef))
            append(",\"idplus_verified\":").append(input.idplusVerified)
            append(",\"device\":{\"platform\":").append(quote(facts.platform))
            append(",\"model\":").append(quote(facts.model.take(64)))
            append(",\"os_version\":").append(quote(facts.osVersion.take(20)))
            append(",\"sdk_version\":").append(quote(sdkVersion))
            append(
                ",\"public_key\":{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":",
            ).append(quote(Es256.x(pub))).append(",\"y\":").append(quote(Es256.y(pub)))
            append(",\"kid\":").append(quote(key.key.keyId)).append('}')
            append(",\"key_storage\":").append(quote(key.keyStorage))
            append(
                ",\"attestation\":{\"type\":",
            ).append(quote(key.attestation.type)).append(",\"token\":").append(quote(key.attestation.token)).append("}}")
            append(",\"liveness_evidence\":").append(quote(evidence.base64url))
            append(",\"consent\":{\"accepted_at\":").append(quote(DateTimeFormatter.ISO_INSTANT.format(consent.acceptedAt)))
            append(",\"wording_version\":").append(quote(consent.wordingVersion))
            append(",\"app_version\":").append(quote(input.appVersion)).append('}')
            append(",\"accounts\":[").append(accounts).append(']')
            append(",\"limits\":{\"per_payment\":").append(quote(limits.perPayment.amount))
            append(",\"per_day\":").append(quote(limits.perDay.amount))
            append(",\"currency\":").append(quote(limits.perPayment.currency)).append("}}")
        }
    }
}

/** The key could not be made in secure hardware, or its attestation failed: setup stops (fail closed). */
class KeyCreationFailed(val code: String, message: String) : RuntimeException(message)
