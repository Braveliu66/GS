package com.shijing.capture

import org.json.JSONObject
import java.io.*
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.*

private val hex64 = Regex("[0-9a-f]{64}")
private const val MIB = 1024L * 1024
const val MAX_UPLOAD = 2048L * MIB
private const val CHUNK = 2 * 1024 * 1024

/** No hostnames, userinfo, alternate IPv4 spellings, paths, query strings or redirects. */
class PairCode private constructor(val url: String, val fingerprint: String, val secret: String) {
    companion object {
        private val origin = Regex("""https://([0-9]{1,3}(?:\.[0-9]{1,3}){3}):([1-9][0-9]{0,4})""")

        fun parse(text: String): PairCode {
            require(text.length in 1..1024)
            val data = JSONObject(text)
            require(data.getInt("v") == 1)
            val url = data.getString("url")
            val match = origin.matchEntire(url) ?: error("需使用局域网 HTTPS 配对码")
            require(match.groupValues[2].toInt() in 1..65535)
            val ip = match.groupValues[1].split('.').map {
                it.toInt().also { n -> require(n in 0..255 && n.toString() == it) }
            }
            require(ip[0] == 10 || ip[0] == 172 && ip[1] in 16..31 || ip[0] == 192 && ip[1] == 168)
            val fingerprint = data.getString("sha256")
            val code = data.getString("code")
            require(hex64.matches(fingerprint) && hex64.matches(code))
            return PairCode(url, fingerprint, code)
        }
    }
}

private fun hashHex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
private fun sha() = MessageDigest.getInstance("SHA-256")
private fun checkActive() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("传输已暂停")
}

fun fileDigest(source: File): String {
    val digest = sha()
    val buf = ByteArray(128 * 1024)
    source.inputStream().use { stream ->
        while (true) {
            checkActive()
            val n = stream.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    return hashHex(digest.digest())
}

class RemoteState(json: JSONObject) {
    val id = json.getString("id")
    val stage = json.optString("stage", "").take(128)
    val status = json.getString("status")
    val name = json.optString("name", "").take(96)
    val error = if (json.isNull("error")) "" else json.optString("error").take(180)
    val model = json.optBoolean("model")
    val ply = json.optBoolean("ply")
    val cameras = json.optBoolean("cameras")
    val mode = json.optString("mode", "")
}

class ApiFailure(val http: Int, message: String) : IOException(message)

/** The QR fingerprint is the sole trust anchor for this short-lived self-signed endpoint.
 *  The platform HTTPS hostname verifier is retained. No process-wide defaults are changed.
 */
private class PeerTrust(fingerprint: String) : X509TrustManager {
    private val expected = fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) {
        throw CertificateException("本端仅用于连接工作台")
    }
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("工作台未提供证书")
        leaf.checkValidity()
        val actual = sha().digest(leaf.encoded)
        if (!MessageDigest.isEqual(expected, actual)) throw CertificateException("工作台证书指纹不符")
    }
}

enum class OutputType(val extension: String) { SOG("sog"), PLY("ply"), CAMERAS("json") }

internal class DesktopClient(private val origin: String, pin: String) {
    constructor(code: PairCode) : this(code.url, code.fingerprint)
    init { require(hex64.matches(pin) && origin.startsWith("https://")) }
    private val sockets = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(PeerTrust(pin)), null)
    }.socketFactory
    private var token: String? = null
    val paired get() = token != null

    fun pair(code: String) {
        require(hex64.matches(code))
        val data = json("POST", "/pair", JSONObject().put("code", code).toString().toByteArray())
        token = data.getString("token").also { require(hex64.matches(it)) }
    }

    fun send(archive: File, digest: String, progress: (Long, Long) -> Unit): RemoteState {
        require(hex64.matches(digest))
        val size = archive.length()
        require(size in 1..MAX_UPLOAD) { "请将单个项目控制在 2 GiB 以内" }
        val body = JSONObject().put("size", size).put("sha256", digest).toString().toByteArray()
        var offset = json("POST", "/upload", body).getLong("offset")
        check(offset in 0..size) { "接收位置无效，需重新配对" }
        progress(offset, size)
        RandomAccessFile(archive, "r").use { input ->
            input.seek(offset)
            val part = ByteArray(CHUNK)
            while (offset < size) {
                checkActive()
                val length = minOf(size - offset, CHUNK.toLong()).toInt()
                input.readFully(part, 0, length)
                val hash = sha().apply { update(part, 0, length) }
                val answer = json("PUT", "/upload?offset=$offset", part, length, hashHex(hash.digest()))
                check(answer.getLong("offset") == offset + length) { "接收位置不一致，请重试" }
                offset += length
                progress(offset, size)
            }
        }
        checkActive()
        return RemoteState(json("POST", "/finish", byteArrayOf()))
    }

    fun status() = RemoteState(json("GET", "/status"))

    fun download(type: OutputType, destination: OutputStream, progress: (Long, Long) -> Unit) {
        destination.buffered().use { output ->
            val path = if (type == OutputType.CAMERAS) "/cameras.json" else "/model.${type.extension}"
            val limit = if (type == OutputType.CAMERAS) 16 * MIB else MAX_UPLOAD
            request("GET", path) { conn ->
                val expected = conn.contentLengthLong
                require(expected == -1L || expected in 1..limit) { "模型大小无效" }
                val expectedHash = conn.getHeaderField("X-SHA256")
                val digest = sha()
                var received = 0L
                val buf = ByteArray(128 * 1024)
                conn.inputStream.use { input ->
                    while (true) {
                        checkActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        received += n
                        check(received <= limit) { "模型过大，已停止下载" }
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        progress(received, expected)
                    }
                }
                check(received > 0 && (expected < 0 || received == expected)) { "接收不完整" }
                if (expectedHash != null) check(hashHex(digest.digest()) == expectedHash) { "模型校验不符" }
            }
        }
    }

    private fun json(method: String, path: String, data: ByteArray? = null,
                     length: Int = data?.size ?: 0, hash: String? = null): JSONObject =
        request(method, path, data, length, hash) { conn -> readJson(conn.inputStream) }

    private fun readJson(input: InputStream): JSONObject {
        input.use {
            val buf = ByteArray(4096)
            val result = ByteArrayOutputStream()
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                check(result.size() + n <= 65536) { "工作台返回内容过长" }
                result.write(buf, 0, n)
            }
            return JSONObject(result.toString("UTF-8"))
        }
    }

    private fun <T> request(method: String, path: String, data: ByteArray? = null,
                            length: Int = data?.size ?: 0, hash: String? = null,
                            read: (HttpsURLConnection) -> T): T {
        checkActive()
        val conn = URL(origin + path).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            conn.sslSocketFactory = sockets
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = if (path == "/finish") 120_000 else 30000
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (path != "/pair") conn.setRequestProperty("Authorization", "Bearer ${checkNotNull(token)}")
            if (data != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(length)
                if (hash != null) {
                    conn.setRequestProperty("X-SHA256", hash)
                    conn.setRequestProperty("Content-Type", "application/octet-stream")
                } else conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(data, 0, length) }
            }
            val status = conn.responseCode
            if (status !in 200..299) {
                val error = runCatching { conn.errorStream?.let { readJson(it).getString("error") } }.getOrNull()
                throw ApiFailure(status, error?.take(140) ?: "工作台返回 $status")
            }
            return read(conn)
        } finally {
            conn.disconnect()
        }
    }
}
