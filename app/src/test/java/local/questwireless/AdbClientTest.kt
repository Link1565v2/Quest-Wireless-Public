package local.questwireless

import java.io.DataInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import javax.crypto.Cipher
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs the client against a stand-in for the headset's adb that checks what a real one checks. */
class AdbClientTest {
  private val key = AdbKey.create()

  @Test
  fun `the public key is written the way adb stores it`() {
    val text = String(key.adbPublicKey())
    assertTrue(text.endsWith(" QuestWireless@headset\u0000"))
    val blob = Base64.getDecoder().decode(text.substringBefore(' '))
    assertEquals(524, blob.size)
    val b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
    assertEquals(64, b.int)
    val word = BigInteger.ONE.shiftLeft(32)
    val n0inv = BigInteger.valueOf(b.int.toLong() and 0xffffffffL)
    val n = BigInteger(1, ByteArray(256).also(b::get).reversedArray())
    val rr = BigInteger(1, ByteArray(256).also(b::get).reversedArray())
    assertEquals(key.public.modulus, n)
    assertEquals(word - BigInteger.ONE, n0inv * n.mod(word) % word)
    assertEquals(BigInteger.ONE.shiftLeft(4096).mod(n), rr)
    assertEquals(65537, b.int)
  }

  @Test
  fun `the key is kept and read back`() {
    val file = Files.createTempDirectory("key").resolve("adbkey").toFile()
    val made = AdbKey.load(file)
    assertEquals(made.private.modulus, AdbKey.load(file).private.modulus)
  }

  @Test
  fun `the certificate holds the key and is signed by it`() {
    key.certificate.verify(key.public)
    key.certificate.checkValidity()
    assertEquals(key.public, key.certificate.publicKey)
  }

  @Test
  fun `an approved key gets in on the plain port`() {
    val token = ByteArray(20) { it.toByte() }
    server { socket ->
      val input = DataInputStream(socket.getInputStream())
      assertEquals(AdbMessage.CNXN, AdbMessage.read(input).command)
      socket.send(AdbMessage(AdbMessage.AUTH, 1, 0, token))
      val answer = AdbMessage.read(input)
      assertEquals(2, answer.arg0)
      val plain = Cipher.getInstance("RSA/ECB/PKCS1Padding").run { init(Cipher.DECRYPT_MODE, key.public); doFinal(answer.data) }
      assertArrayEquals(token, plain.takeLast(20).toByteArray())
      assertEquals(35, plain.size)
      socket.greet()
      socket.serve(input)
    }.use { AdbClient.connect(it.localPort, key).use { adb -> assertEquals("reply to shell:hello", adb.run("shell:hello")) } }
  }

  @Test
  fun `an unknown key is only offered for approval when the user asked for it`() {
    val refuse: (Socket) -> Unit = { socket ->
      val input = DataInputStream(socket.getInputStream())
      AdbMessage.read(input)
      socket.send(AdbMessage(AdbMessage.AUTH, 1, 0, ByteArray(20)))
      AdbMessage.read(input)
      socket.send(AdbMessage(AdbMessage.AUTH, 1, 0, ByteArray(20)))
      val offered = AdbMessage.read(input)
      assertEquals(3, offered.arg0)
      assertArrayEquals(key.adbPublicKey(), offered.data)
      socket.greet()
    }
    server(expectFailure = true, refuse).use {
      assertTrue(runCatching { AdbClient.connect(it.localPort, key) }.exceptionOrNull() is KeyNotApproved)
    }
    var asked = false
    server(run = refuse).use { AdbClient.connect(it.localPort, key, 5000) { asked = true }.close() }
    assertTrue(asked)
  }

  @Test
  fun `the encrypted port is told which key this is`() {
    server { socket ->
      val tls = socket.startTls(accept = true)
      assertEquals(key.public, tls.session.peerCertificates[0].publicKey)
      assertEquals("TLSv1.3", tls.session.protocol)
      tls.greet()
      tls.serve(DataInputStream(tls.getInputStream()))
    }.use { AdbClient.connect(it.localPort, key).use { adb -> assertEquals("reply to tcpip:5555", adb.run("tcpip:5555")) } }
  }

  @Test
  fun `a key refused by the encrypted port is reported as that`() {
    server(expectFailure = true) { it.startTls(accept = false) }.use {
      assertTrue(runCatching { AdbClient.connect(it.localPort, key) }.exceptionOrNull() is KeyNotApproved)
    }
  }

  @Test
  fun `a closed port is seen as closed`() {
    val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    assertFalse(AdbClient.isOpen(port))
  }

  private class Server(val socket: ServerSocket, val done: Thread, val problem: () -> Throwable?) : AutoCloseable {
    val localPort
      get() = socket.localPort

    override fun close() {
      done.join(10_000)
      socket.close()
      problem()?.let { throw it }
    }
  }

  private fun server(expectFailure: Boolean = false, run: (Socket) -> Unit): Server {
    val listening = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    var problem: Throwable? = null
    val thread = thread {
      try {
        listening.accept().use(run)
      } catch (e: Throwable) {
        if (!expectFailure) problem = e
      }
    }
    return Server(listening, thread) { problem }
  }

  private fun Socket.send(message: AdbMessage) = getOutputStream().run { write(message.bytes()); flush() }

  private fun Socket.greet() = send(AdbMessage(AdbMessage.CNXN, 0x01000001, 4096, "device::".toByteArray()))

  private fun Socket.serve(input: DataInputStream) {
    val open = AdbMessage.read(input)
    assertEquals(AdbMessage.OPEN, open.command)
    send(AdbMessage(AdbMessage.OKAY, 7, open.arg0))
    val name = String(open.data).trimEnd('\u0000')
    for (part in listOf("reply ", "to $name")) {
      send(AdbMessage(AdbMessage.WRTE, 7, open.arg0, part.toByteArray()))
      assertEquals(AdbMessage.OKAY, AdbMessage.read(input).command)
    }
    send(AdbMessage(AdbMessage.CLSE, 7, open.arg0))
  }

  private fun Socket.startTls(accept: Boolean): SSLSocket {
    val input = DataInputStream(getInputStream())
    AdbMessage.read(input)
    send(AdbMessage(AdbMessage.STLS, 0x01000000, 0))
    assertEquals(AdbMessage.STLS, AdbMessage.read(input).command)
    val own = AdbKey.create()
    val store = KeyStore.getInstance("PKCS12").apply { load(null); setKeyEntry("a", own.private, CharArray(0), arrayOf(own.certificate)) }
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
    val check =
        object : X509TrustManager {
          override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) {
            if (!accept) throw java.security.cert.CertificateException("Unknown key")
          }

          override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) {}

          override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    val context = SSLContext.getInstance("TLSv1.3").apply { init(keys.keyManagers, arrayOf(check), null) }
    return (context.socketFactory.createSocket(this, "127.0.0.1", port, true) as SSLSocket).apply {
      useClientMode = false
      needClientAuth = true
      startHandshake()
    }
  }
}
