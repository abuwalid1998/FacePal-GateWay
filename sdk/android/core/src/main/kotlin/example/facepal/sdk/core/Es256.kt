package example.facepal.sdk.core

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec

/** ES256 (P-256, SHA-256) with the JOSE signature format: raw r || s, 64 bytes. */
object Es256 {
    private val params: ECParameterSpec =
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)

    /** A public key from a JWK's base64url x and y; refuses anything not on P-256. */
    fun publicKey(x: String, y: String): ECPublicKey {
        val xb = B64.decodeUrl(x)
        val yb = B64.decodeUrl(y)
        require(xb.size == 32 && yb.size == 32) { "P-256 coordinates are 32 bytes" }
        val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1, xb), BigInteger(1, yb)), params))
        return key as ECPublicKey
    }

    fun x(key: ECPublicKey): String = B64.url(fixed(key.w.affineX))

    fun y(key: ECPublicKey): String = B64.url(fixed(key.w.affineY))

    /** RFC 7638 thumbprint: the device key ID the FPID vault uses. */
    fun thumbprint(key: ECPublicKey): String = B64.url(sha256("""{"crv":"P-256","kty":"EC","x":"${x(key)}","y":"${y(key)}"}"""))

    fun verify(key: ECPublicKey, input: ByteArray, raw: ByteArray): Boolean {
        if (raw.size != 64) return false
        return try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(input)
                verify(derFromRaw(raw))
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Keystores sign in DER; JWS wants raw. */
    fun rawFromDer(der: ByteArray): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte()) { "not a DER ECDSA signature" }
        var i = 2
        if (der[1].toInt() and 0x80 != 0) i = 2 + (der[1].toInt() and 0x7f)
        fun int(): ByteArray {
            require(der[i] == 0x02.toByte()) { "not a DER integer" }
            val len = der[i + 1].toInt()
            val v = der.copyOfRange(i + 2, i + 2 + len)
            i += 2 + len
            return fixed(BigInteger(1, v))
        }
        val r = int()
        val s = int()
        return r + s
    }

    fun derFromRaw(raw: ByteArray): ByteArray {
        fun enc(b: ByteArray): ByteArray {
            var v = b.dropWhile { it == 0.toByte() }.toByteArray()
            if (v.isEmpty()) v = byteArrayOf(0)
            if (v[0].toInt() and 0x80 != 0) v = byteArrayOf(0) + v
            return byteArrayOf(0x02, v.size.toByte()) + v
        }
        val body = enc(raw.copyOfRange(0, 32)) + enc(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun fixed(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }
}
