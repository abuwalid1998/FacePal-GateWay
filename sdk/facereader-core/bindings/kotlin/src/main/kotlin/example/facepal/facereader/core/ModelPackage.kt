package example.facepal.facereader.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature

/**
 * A signed model package (stage R.6, ADR-0022, decision 5): a folder with manifest.json, its
 * ECDSA P-256 / SHA-256 signature manifest.sig (DER), and the model files the manifest lists with
 * their SHA-256. The SDK pins the public keys; the signing key stays in Vault or the HSM
 * (ml/packaging/fr_package.py). A package that fails any check is not used: the reader runs
 * without models and every check is Unavailable(MODEL_INVALID). Security review: crypto code.
 */
class ModelPackage private constructor(
    val version: String,
    val embeddingSize: Int,
    val matchScale: Float,
    val matchOffset: Float,
    /** Verified model file for each step: detection, embedding, pad, deepfake (and landmarks if present). */
    val files: Map<String, File>,
) {
    class Invalid(reason: String) : Exception(reason)

    companion object {
        const val FORMAT = "facereader-package/1"
        val REQUIRED_STEPS = setOf("detection", "embedding", "pad", "deepfake")
        private val OPTIONAL_STEPS = setOf("landmarks")
        private val VERSION = Regex("^[A-Za-z0-9._-]{1,40}$")
        private val FILE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        private val SHA256 = Regex("^[0-9a-f]{64}$")

        fun open(dir: File, trustedKeys: List<PublicKey>): ModelPackage {
            val manifestFile = File(dir, "manifest.json")
            val sigFile = File(dir, "manifest.sig")
            if (!manifestFile.isFile || !sigFile.isFile) throw Invalid("manifest or signature missing")
            val manifest = manifestFile.readBytes()
            val sig = sigFile.readBytes()
            val signedBy =
                trustedKeys.any { key ->
                    runCatching {
                        Signature.getInstance("SHA256withECDSA").run {
                            initVerify(key)
                            update(manifest)
                            verify(sig)
                        }
                    }.getOrDefault(false)
                }
            if (!signedBy) throw Invalid("signature not from a trusted key")

            val json =
                runCatching { Json.parseToJsonElement(manifest.decodeToString()) as JsonObject }.getOrNull()
                    ?: throw Invalid("manifest is not a JSON object")
            fun text(name: String) = ((json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content) ?: throw Invalid("$name missing")
            fun number(name: String) = (json[name] as? JsonPrimitive)?.doubleOrNull ?: throw Invalid("$name missing")
            if (text("format") != FORMAT) throw Invalid("unknown format")
            val version = text("version").also { if (!VERSION.matches(it)) throw Invalid("bad version") }
            val dim = (json["embedding_size"] as? JsonPrimitive)?.intOrNull ?: throw Invalid("embedding_size missing")
            if (dim !in 64..1024) throw Invalid("embedding_size out of range")
            val scale = number("match_scale")
            val offset = number("match_offset")
            if (!(scale > 0 && scale.isFinite()) || !(offset > -1 && offset < 1)) throw Invalid("bad match calibration")

            val entries = json["files"] as? JsonArray ?: throw Invalid("files missing")
            val files = mutableMapOf<String, File>()
            val listed = mutableSetOf("manifest.json", "manifest.sig")
            for (entry in entries) {
                val e = entry as? JsonObject ?: throw Invalid("bad file entry")
                fun field(name: String) =
                    ((e[name] as? JsonPrimitive)?.takeIf { it.isString }?.content) ?: throw Invalid("file $name missing")
                val name = field("name")
                val step = field("step")
                val sha = field("sha256")
                field("card")
                val bytes = (e["bytes"] as? JsonPrimitive)?.content?.toLongOrNull() ?: throw Invalid("file bytes missing")
                if (!FILE_NAME.matches(name) || !SHA256.matches(sha)) throw Invalid("bad file entry")
                if (step !in REQUIRED_STEPS + OPTIONAL_STEPS || step in files) throw Invalid("unknown or repeated step $step")
                val file = File(dir, name)
                if (!file.isFile || file.length() != bytes) throw Invalid("$name missing or wrong size")
                if (sha256(file) != sha) throw Invalid("$name does not match its hash")
                files[step] = file
                listed += name
            }
            if (!files.keys.containsAll(REQUIRED_STEPS)) throw Invalid("missing steps ${REQUIRED_STEPS - files.keys}")
            val extra = dir.listFiles().orEmpty().map { it.name }.filter { it !in listed }
            if (extra.isNotEmpty()) throw Invalid("unlisted files $extra")
            return ModelPackage(version, dim, scale.toFloat(), offset.toFloat(), files)
        }

        private fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
