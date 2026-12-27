package local.questwireless

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/** One adb message: a 24 byte header, then its data. */
class AdbMessage(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray = ByteArray(0)) {
  fun bytes(): ByteArray =
      ByteBuffer.allocate(HEADER + data.size)
          .order(ByteOrder.LITTLE_ENDIAN)
          .putInt(command)
          .putInt(arg0)
          .putInt(arg1)
          .putInt(data.size)
          .putInt(data.sumOf { it.toInt() and 0xff })
          .putInt(command.inv())
          .put(data)
          .array()

  companion object {
    const val HEADER = 24
    const val CNXN = 0x4e584e43
    const val AUTH = 0x48545541
    const val STLS = 0x534c5453
    const val OPEN = 0x4e45504f
    const val OKAY = 0x59414b4f
    const val CLSE = 0x45534c43
    const val WRTE = 0x45545257
    const val MAX_DATA = 256 * 1024

    fun read(from: DataInputStream): AdbMessage {
      val head = ByteArray(HEADER)
      from.readFully(head)
      val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
      val command = b.int
      val arg0 = b.int
      val arg1 = b.int
      val size = b.int
      b.int // The checksum, which newer versions of adb leave at zero.
      if (b.int != command.inv() || size !in 0..MAX_DATA) throw IOException("Not an adb reply")
      return AdbMessage(command, arg0, arg1, ByteArray(size).also(from::readFully))
    }
  }
}

/** adb answered, but doesn't accept this app's key. */
class KeyNotApproved : IOException("This app's key is not approved")

/**
 * A small adb client that can reach only the device it runs on: every connection goes to 127.0.0.1. It speaks both of
 * adb's ways of connecting, the plain one (port 5555) and the encrypted one (Android's wireless debugging).
 */
class AdbClient private constructor(private var socket: Socket) : Closeable {
  private var input = DataInputStream(socket.getInputStream())
  private var nextId = 1

  private fun send(message: AdbMessage) {
    socket.getOutputStream().run {
      write(message.bytes())
      flush()
    }
  }

  private fun handshake(key: AdbKey, askMillis: Int, onAsking: () -> Unit) {
    send(AdbMessage(AdbMessage.CNXN, VERSION, AdbMessage.MAX_DATA, "host::\u0000".toByteArray()))
    var signed = false
    var asked = false
    while (true) {
      val reply = AdbMessage.read(input)
      when (reply.command) {
        AdbMessage.CNXN -> {
          socket.soTimeout = TIMEOUT
          return
        }
        AdbMessage.STLS -> {
          send(AdbMessage(AdbMessage.STLS, STLS_VERSION, 0))
          // With TLS 1.3 a refused key shows up on the first read after the handshake.
          try {
            val tls = tls(key).socketFactory.createSocket(socket, LOCALHOST, socket.port, true)
            (tls as javax.net.ssl.SSLSocket).startHandshake()
            socket = tls
            input = DataInputStream(tls.getInputStream())
            val first = AdbMessage.read(input)
            if (first.command != AdbMessage.CNXN) throw IOException("Unexpected adb reply")
            return
          } catch (e: java.net.SocketTimeoutException) {
            throw e
          } catch (e: IOException) {
            throw KeyNotApproved().apply { initCause(e) }
          }
        }
        AdbMessage.AUTH -> {
          if (reply.arg0 != AUTH_TOKEN || reply.data.size != 20) throw IOException("Unexpected adb challenge")
          if (!signed) {
            signed = true
            send(AdbMessage(AdbMessage.AUTH, AUTH_SIGNATURE, 0, key.sign(reply.data)))
          } else if (askMillis > 0 && !asked) {
            asked = true
            socket.soTimeout = askMillis // The person in the headset has to answer Android's question.
            send(AdbMessage(AdbMessage.AUTH, AUTH_PUBLIC_KEY, 0, key.adbPublicKey()))
            onAsking()
          } else if (!asked) {
            throw KeyNotApproved()
          }
        }
        else -> throw IOException("Unexpected adb reply")
      }
    }
  }

  /** Asks adb for one service, such as "shell:id", and returns everything it wrote. */
  fun run(service: String): String {
    val id = nextId++
    send(AdbMessage(AdbMessage.OPEN, id, 0, "$service\u0000".toByteArray()))
    val out = ByteArrayOutputStream()
    var remote = 0
    while (true) {
      val reply = AdbMessage.read(input)
      if (reply.arg1 != id) continue // Left over from an earlier request.
      when (reply.command) {
        AdbMessage.OKAY -> remote = reply.arg0
        AdbMessage.WRTE -> {
          out.write(reply.data)
          if (out.size() > MAX_OUTPUT) throw IOException("Too long a reply from adb")
          send(AdbMessage(AdbMessage.OKAY, id, reply.arg0))
        }
        AdbMessage.CLSE -> {
          if (remote == 0) throw IOException("adb refused the request")
          return out.toString("UTF-8")
        }
      }
    }
  }

  override fun close() {
    try {
      socket.close()
    } catch (_: IOException) {}
  }

  companion object {
    const val LOCALHOST = "127.0.0.1"
    private const val VERSION = 0x01000001
    private const val STLS_VERSION = 0x01000000
    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_PUBLIC_KEY = 3
    private const val TIMEOUT = 10_000
    private const val MAX_OUTPUT = 1024 * 1024

    private fun open(port: Int, timeout: Int): Socket =
        Socket().apply {
          try {
            connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), timeout)
            soTimeout = TIMEOUT
            tcpNoDelay = true
          } catch (e: IOException) {
            close()
            throw e
          }
        }

    fun isOpen(port: Int): Boolean =
        try {
          open(port, 1000).close()
          true
        } catch (_: IOException) {
          false
        }

    /**
     * Connects to adb on this device. With [askMillis] above zero, an unknown key makes Android ask the person in the
     * headset, and this waits that long for the answer; otherwise it fails with [KeyNotApproved].
     */
    fun connect(port: Int, key: AdbKey, askMillis: Int = 0, onAsking: () -> Unit = {}): AdbClient {
      val client = AdbClient(open(port, 3000))
      try {
        client.handshake(key, askMillis, onAsking)
        return client
      } catch (e: Exception) {
        client.close()
        throw e
      }
    }

    private fun tls(key: AdbKey): SSLContext =
        SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(OwnKey(key)), arrayOf(ThisDevice), null) }
  }
}

/** Always offers this app's key, whatever names adb lists. */
private class OwnKey(private val key: AdbKey) : X509ExtendedKeyManager() {
  override fun getPrivateKey(alias: String?): PrivateKey = key.private

  override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(key.certificate)

  override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)

  override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
      if (types == null || "RSA" in types) ALIAS else null

  override fun chooseEngineClientAlias(t: Array<out String>?, i: Array<out Principal>?, e: SSLEngine?) =
      chooseClientAlias(t, i, null)

  override fun getServerAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null

  override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null

  private companion object {
    const val ALIAS = "adb"
  }
}

/**
 * adb makes a new certificate for itself each time it starts, so there is nothing to compare it with. The connection
 * never leaves the device, and all that is ever asked over it is the Wi-Fi's name and to open or close port 5555.
 */
private object ThisDevice : X509TrustManager {
  override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) =
      throw java.security.cert.CertificateException("Not a server")

  override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) {}

  override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
