package example.facepal.fpidvault.enrolment

import example.facepal.common.Money
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import java.time.Instant
import java.time.format.DateTimeParseException

// payment-v1 CreateEnrolment. Field names are snake_case on the wire (global naming strategy);
// unknown fields are refused by the controller's strict mapper (additionalProperties: false).

data class PublicJwkIn(
    val kty: String,
    val crv: String,
    val x: String,
    val y: String,
    val kid: String? = null,
    val use: String? = null,
    val alg: String? = null,
)

data class AttestationIn(val type: String, val token: String)

data class DeviceIn(
    val platform: String,
    val model: String,
    val osVersion: String,
    val sdkVersion: String,
    val publicKey: PublicJwkIn,
    val keyStorage: String? = null,
    val attestation: AttestationIn,
)

data class ConsentIn(val acceptedAt: String, val wordingVersion: String, val appVersion: String)

data class AccountIn(val type: String, val reference: String, val label: String? = null, val default: Boolean? = null)

data class LimitsIn(val perPayment: String, val perDay: String, val currency: String)

data class CreateEnrolment(
    val fpid: String? = null,
    val customerRef: String,
    val idplusVerified: Boolean,
    val device: DeviceIn,
    val livenessEvidence: String,
    val consent: ConsentIn,
    val accounts: List<AccountIn>,
    val limits: LimitsIn,
)

data class Revocation(val reason: String)

/** The checks JSON Schema would make, plus FacePal's own: no card numbers, sane limits. */
object Validation {
    val FPID = Regex("^fp_[0-9A-HJKMNP-TV-Z]{26}$")
    val DEVICE_ID = Regex("^dev_[0-9A-HJKMNP-TV-Z]{26}$")
    val CARD_REF = Regex("^ctr_[0-9A-HJKMNP-TV-Z]{26}$")
    private val CARD_SCHEMES = setOf("visa", "mastercard")
    private val COORD = Regex("^[A-Za-z0-9_-]{43}$")
    private val PLATFORMS = setOf("android", "ios")
    private val KEY_STORAGE = setOf("strongbox", "tee", "secure_enclave", "software_sandbox")
    private val ATTESTATIONS = setOf("play_integrity", "app_attest", "sandbox")
    private val ACCOUNT_TYPES = setOf("iburaq_alias", "account_token", "network_token", "wallet")
    val REVOKE_REASONS = setOf("lost_or_stolen", "customer_request", "bank_request", "fraud", "attestation_failed")

    fun enrolment(b: CreateEnrolment) {
        check(b.fpid == null || FPID.matches(b.fpid), "fpid is not an FPID")
        check(b.customerRef.isNotBlank() && b.customerRef.length <= 64, "customer_ref is 1 to 64 characters")
        val d = b.device
        check(d.platform in PLATFORMS, "device.platform must be one of $PLATFORMS")
        check(d.model.length in 1..64 && d.osVersion.length in 1..20 && d.sdkVersion.length in 1..20, "device model or versions too long")
        check(d.keyStorage == null || d.keyStorage in KEY_STORAGE, "device.key_storage must be one of $KEY_STORAGE")
        val k = d.publicKey
        check(k.kty == "EC" && k.crv == "P-256", "device.public_key must be an EC P-256 key")
        check(COORD.matches(k.x) && COORD.matches(k.y), "device.public_key coordinates must be 43 base64url characters")
        check(k.use == null || k.use == "sig", "device.public_key.use must be sig")
        check(k.alg == null || k.alg == "ES256", "device.public_key.alg must be ES256")
        check(d.attestation.type in ATTESTATIONS, "device.attestation.type must be one of $ATTESTATIONS")
        check(d.attestation.token.length in 1..16384, "device.attestation.token is 1 to 16384 characters")
        check(b.livenessEvidence.length in 1..16384, "liveness_evidence is 1 to 16384 characters")
        check(timestamp(b.consent.acceptedAt), "consent.accepted_at must be an ISO 8601 UTC time")
        check(b.consent.wordingVersion.length in 1..40 && b.consent.appVersion.length in 1..20, "consent versions too long")
        check(b.accounts.size in 1..10, "accounts holds 1 to 10 entries")
        check(b.accounts.count { it.default == true } <= 1, "at most one account is the default")
        b.accounts.forEach { a ->
            check(a.type in ACCOUNT_TYPES, "accounts[].type must be one of $ACCOUNT_TYPES")
            // ADR-0025: cards are linked only through linkCard, and only the token service mints
            // card references; no other account may look like one.
            if (a.type == "network_token") {
                throw ApiProblem(HttpStatus.BAD_REQUEST, "CARDS_ARE_LINKED_SEPARATELY", "link cards with POST /v1/fpids/{fpid}/cards")
            }
            check(!a.reference.startsWith("ctr_"), "accounts[].reference may not use the card reference form")
            check(a.reference.isNotBlank() && a.reference.length <= 64, "accounts[].reference is 1 to 64 characters")
            check((a.label?.length ?: 0) <= 40, "accounts[].label is at most 40 characters")
            if (looksLikeCardNumber(a.reference)) {
                throw ApiProblem(HttpStatus.BAD_REQUEST, "CARD_NUMBER_REFUSED", "account references are tokens, never card numbers")
            }
        }
        val l = b.limits
        check(Money.isValidAmount(l.perPayment) && Money.isValidAmount(l.perDay), "limits are decimal strings with two fraction digits")
        check(Regex("^[A-Z]{3}$").matches(l.currency), "limits.currency is an ISO 4217 code")
        val perPayment = Money.of(l.perPayment, l.currency)
        val perDay = Money.of(l.perDay, l.currency)
        check(perPayment > Money.zero(l.currency) && perPayment <= perDay, "limits: 0 < per_payment <= per_day")
    }

    fun linkCard(b: example.facepal.fpidvault.cards.LinkCard) {
        check(b.scheme in CARD_SCHEMES, "scheme must be one of $CARD_SCHEMES")
        check(b.provisioningPayload.length in 1..8192, "provisioning_payload is 1 to 8192 characters")
        check((b.label?.length ?: 0) <= 40, "label is at most 40 characters")
        if (looksLikeCardNumber(b.provisioningPayload)) {
            throw ApiProblem(
                HttpStatus.BAD_REQUEST,
                "CARD_NUMBER_REFUSED",
                "send the issuer's push-provisioning payload, never a card number",
            )
        }
    }

    fun revocation(r: Revocation) = check(r.reason in REVOKE_REASONS, "reason must be one of $REVOKE_REASONS")

    /** 13 to 19 digits (spaces and dashes ignored) that pass the Luhn check: a PAN, refused. */
    fun looksLikeCardNumber(value: String): Boolean {
        val digits = value.filterNot { it == ' ' || it == '-' }
        if (digits.length !in 13..19 || !digits.all { it in '0'..'9' }) return false
        val sum =
            digits.reversed().mapIndexed { i, c ->
                val n = c - '0'
                if (i % 2 == 1) (n * 2).let { if (it > 9) it - 9 else it } else n
            }.sum()
        return sum % 10 == 0
    }

    private fun timestamp(s: String): Boolean = try {
        Instant.parse(s)
        s.endsWith("Z")
    } catch (e: DateTimeParseException) {
        false
    }

    private fun check(ok: Boolean, detail: String) {
        if (!ok) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)
    }
}
