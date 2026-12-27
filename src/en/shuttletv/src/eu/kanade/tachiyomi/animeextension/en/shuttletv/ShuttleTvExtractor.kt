package eu.kanade.tachiyomi.animeextension.en.shuttletv

import android.util.Base64
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resolves the provider list for CineSrc (the player behind ShuttleTV).
 *
 * The server list is fetched from `/api/x7nqp3vd0hra` using a fresh ECDH
 * P-256 key pair. The response is a self-describing `s1.<pub>.<salt>.<iv>.<ct>`
 * envelope; the shared secret is HKDF-SHA256 derived and the payload is
 * decrypted with AES-256-GCM. Streams themselves are resolved through the
 * player in a WebView (see [ShuttleWebViewExtractor]).
 */
class ShuttleTvExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {

    private fun baseHeaders(): Headers = headers.newBuilder()
        .set("Origin", CINESRC_ORIGIN)
        .set("Referer", "$CINESRC_ORIGIN/")
        .build()

    suspend fun getProviders(): List<ProviderDto> = runCatching {
        val keyPair = generateEcdhKeyPair()
        val publicRaw = rawPublicKey(keyPair.public as ECPublicKey)
        val url = "$CINESRC_ORIGIN/api/x7nqp3vd0hra?k=${base64UrlEncode(publicRaw)}"

        val body = client.newCall(GET(url, baseHeaders())).awaitSuccess().use { it.bodyString() }
        val parts = body.split(".")
        require(parts.size == 5 && parts.first() == "s1") { "bad server list" }

        val serverPublicRaw = base64UrlDecode(parts[1])
        val salt = base64UrlDecode(parts[2])
        val iv = base64UrlDecode(parts[3])
        val ciphertext = base64UrlDecode(parts[4])

        val sharedSecret = ecdhSecret(keyPair.private, serverPublicRaw)
        val key = hkdfSha256(sharedSecret, salt, "cinesrc-servers|v1".toByteArray())
        val plaintext = aesGcmDecrypt(key, iv, "s1|${parts[1]}".toByteArray(), ciphertext)

        plaintext.decodeToString().parseAs<List<ProviderDto>>()
    }.getOrElse {
        FALLBACK_PROVIDERS
    }

    private fun generateEcdhKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun rawPublicKey(publicKey: ECPublicKey): ByteArray {
        val x = publicKey.w.affineX.toFixed(32)
        val y = publicKey.w.affineY.toFixed(32)
        return ByteArray(65).apply {
            this[0] = 0x04
            System.arraycopy(x, 0, this, 1, 32)
            System.arraycopy(y, 0, this, 33, 32)
        }
    }

    private fun BigInteger.toFixed(size: Int): ByteArray {
        val raw = toByteArray()
        val trimmed = if (raw.size > size) raw.copyOfRange(raw.size - size, raw.size) else raw
        val out = ByteArray(size)
        System.arraycopy(trimmed, 0, out, size - trimmed.size, trimmed.size)
        return out
    }

    private fun parsePublicKey(raw: ByteArray): ECPublicKey {
        require(raw.size == 65 && raw[0].toInt() == 0x04) { "bad EC public key" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val params = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        val spec = ECPublicKeySpec(ECPoint(x, y), params)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    private fun ecdhSecret(privateKey: PrivateKey, serverPublicRaw: ByteArray): ByteArray =
        KeyAgreement.getInstance("ECDH").apply {
            init(privateKey)
            doPhase(parsePublicKey(serverPublicRaw), true)
        }.generateSecret()

    private fun hkdfSha256(inputKeyMaterial: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val actualSalt = salt.ifEmpty { ByteArray(32) }
        val prk = hmacSha256(actualSalt, inputKeyMaterial)
        val output = ArrayList<Byte>()
        var previous = ByteArray(0)
        var counter = 1
        while (output.size < length) {
            val input = previous + info + byteArrayOf(counter.toByte())
            previous = hmacSha256(prk, input)
            output.addAll(previous.toList())
            counter++
        }
        return output.take(length).toByteArray()
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(key, "HmacSHA256"))
        }.doFinal(data)

    private fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(aad)
        }.doFinal(ciphertext)

    private fun base64UrlDecode(value: String): ByteArray {
        val padded = value + "=".repeat((4 - value.length % 4) % 4)
        return Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP)
    }

    private fun base64UrlEncode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    companion object {
        private const val CINESRC_ORIGIN = "https://cinesrc.st"

        /**
         * Last-known server catalog, used when the server list can't be
         * resolved and as the preference-screen entries.
         */
        val SERVER_CATALOG = listOf(
            ProviderDto(id = "nebula", name = "Nebula"),
            ProviderDto(id = "light", name = "Light"),
            ProviderDto(id = "thunder", name = "Thunder"),
            ProviderDto(id = "erebus", name = "Erebus"),
            ProviderDto(id = "ember", name = "Ember"),
            ProviderDto(id = "comet", name = "Comet"),
            ProviderDto(id = "frost", name = "Frost"),
            ProviderDto(id = "wave", name = "Wave"),
            ProviderDto(id = "aurora", name = "Aurora"),
            ProviderDto(id = "storm", name = "Storm"),
            ProviderDto(id = "river", name = "River"),
            ProviderDto(id = "surge", name = "Surge"),
            ProviderDto(id = "mist", name = "Mist"),
            ProviderDto(id = "tempest", name = "Tempest"),
            ProviderDto(id = "blizzard", name = "Blizzard"),
            ProviderDto(id = "paris", name = "Paris (FR&ENG)"),
            ProviderDto(id = "brisa", name = "Brisa (ES/LAT)"),
        )

        private val FALLBACK_PROVIDERS = SERVER_CATALOG

        /**
         * Strips player decorations ("⭐️ Nebula" -> "Nebula").
         */
        fun cleanName(provider: ProviderDto): String = (provider.name ?: provider.id)
            .replace(Regex("""^[^\p{L}\p{N}]+"""), "")
            .trim()
            .ifBlank { provider.id }
    }
}
