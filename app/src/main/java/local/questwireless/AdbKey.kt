package local.questwireless

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/** This app's own adb key: the same kind of key a PC has, approved once by the person wearing the headset. */
class AdbKey(val private: RSAPrivateCrtKey) {
  val public: RSAPublicKey =
      KeyFactory.getInstance("RSA")
          .generatePublic(RSAPublicKeySpec(private.modulus, private.publicExponent)) as RSAPublicKey

  /** Answers adb's challenge: the 20 bytes are signed as if they were a SHA-1 digest. */
  fun sign(token: ByteArray): ByteArray =
      Signature.getInstance("NONEwithRSA").run {
        initSign(private)
        update(SHA1_PREFIX + token)
        sign()
      }

  /** The public key as adb stores it: sizes and numbers with the smallest byte first, in Base64, then a name. */
  fun adbPublicKey(): ByteArray = (Base64.getEncoder().encodeToString(blob()) + " $NAME\u0000").toByteArray()

  /** What Android shows in its question about allowing this key. */
  fun fingerprint(): String =
      MessageDigest.getInstance("MD5").digest(blob()).joinToString(":") { "%02X".format(it) }

  internal fun blob(): ByteArray {
    val n = public.modulus
    val word = BigInteger.ONE.shiftLeft(32)
    val n0inv = word - n.modInverse(word)
    val rr = BigInteger.ONE.shiftLeft(BITS * 2).mod(n)
    return ByteBuffer.allocate(4 + 4 + BITS / 8 * 2 + 4)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(BITS / 32)
        .putInt(n0inv.toInt())
        .put(littleEndian(n))
        .put(littleEndian(rr))
        .putInt(public.publicExponent.toInt())
        .array()
  }

  /** A certificate signed by the key itself. adb looks only at the key inside it. */
  val certificate: X509Certificate by lazy {
    val sha256Rsa = Der.seq(Der.oid(0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x0b), Der.NULL)
    val name = Der.seq(Der.set(Der.seq(Der.oid(0x55, 0x04, 0x03), Der.utf8(NAME))))
    val body =
        Der.seq(
            Der.tag(0xa0, Der.int(BigInteger.TWO)),
            Der.int(BigInteger.ONE),
            sha256Rsa,
            name,
            Der.seq(Der.utc("200101000000Z"), Der.utc("491231235959Z")),
            name,
            public.encoded,
        )
    val signature =
        Signature.getInstance("SHA256withRSA").run {
          initSign(private)
          update(body)
          sign()
        }
    val whole = Der.seq(body, sha256Rsa, Der.tag(0x03, byteArrayOf(0) + signature))
    CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(whole)) as X509Certificate
  }

  companion object {
    private const val BITS = 2048
    private const val NAME = "QuestWireless@headset"
    private val SHA1_PREFIX =
        byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)

    fun create(): AdbKey =
        AdbKey(
            KeyPairGenerator.getInstance("RSA").run {
              initialize(BITS)
              generateKeyPair().private as RSAPrivateCrtKey
            })

    /** Reads the key from the app's private storage, or makes one the first time. */
    fun load(file: File): AdbKey {
      if (file.exists()) {
        val spec = PKCS8EncodedKeySpec(file.readBytes())
        return AdbKey(KeyFactory.getInstance("RSA").generatePrivate(spec) as RSAPrivateCrtKey)
      }
      val key = create()
      val part = File(file.path + ".part")
      part.writeBytes(key.private.encoded)
      check(part.renameTo(file)) { "The key could not be saved" }
      return key
    }

    private fun littleEndian(n: BigInteger): ByteArray {
      val big = n.toByteArray() // Largest byte first, sometimes with a zero in front.
      return ByteArray(BITS / 8) { i -> if (i < big.size) big[big.size - 1 - i] else 0 }
    }
  }
}

/** Just enough of the DER format to write one certificate. */
private object Der {
  val NULL = byteArrayOf(5, 0)

  fun tag(tag: Int, content: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(tag)
    when {
      content.size < 0x80 -> out.write(content.size)
      content.size < 0x100 -> out.write(byteArrayOf(0x81.toByte(), content.size.toByte()))
      else -> out.write(byteArrayOf(0x82.toByte(), (content.size shr 8).toByte(), content.size.toByte()))
    }
    out.write(content)
    return out.toByteArray()
  }

  private fun join(parts: Array<out ByteArray>) = parts.fold(ByteArray(0)) { all, part -> all + part }

  fun seq(vararg parts: ByteArray) = tag(0x30, join(parts))

  fun set(vararg parts: ByteArray) = tag(0x31, join(parts))

  fun int(n: BigInteger) = tag(0x02, n.toByteArray())

  fun oid(vararg bytes: Int) = tag(0x06, ByteArray(bytes.size) { bytes[it].toByte() })

  fun utf8(text: String) = tag(0x0c, text.toByteArray())

  fun utc(time: String) = tag(0x17, time.toByteArray())
}
