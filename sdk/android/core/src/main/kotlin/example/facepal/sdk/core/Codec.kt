package example.facepal.sdk.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest
import java.util.Base64

internal object B64 {
    private val enc = Base64.getUrlEncoder().withoutPadding()
    private val dec = Base64.getUrlDecoder()

    fun url(bytes: ByteArray): String = enc.encodeToString(bytes)

    fun url(text: String): String = url(text.toByteArray(Charsets.UTF_8))

    /** Strict base64url: no padding, no other alphabet. */
    fun decodeUrl(s: String): ByteArray {
        require(s.isNotEmpty() && s.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "not base64url" }
        return dec.decode(s)
    }

    fun std(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}

internal fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun sha256(text: String): ByteArray = sha256(text.toByteArray(Charsets.UTF_8))

internal val JSON = Json { ignoreUnknownKeys = false }

internal fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

internal fun JsonObject.bool(name: String): Boolean? = (this[name] as? JsonPrimitive)?.takeIf {
    !it.isString
}?.contentOrNull?.toBooleanStrictOrNull()

internal fun JsonElement.textOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.jsonPrimitive?.contentOrNull
