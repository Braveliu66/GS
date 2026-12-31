package com.shijing.capture

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import javax.net.ssl.SSLException
import java.util.Locale

/** A desktop session is bound to one immutable local snapshot. Tokens stay in memory. */
internal class Delivery(val album: Album, private val code: PairCode, private val folder: File) {
    val host = code.url.removePrefix("https://")
    val pin = code.fingerprint.take(12).chunked(4).joinToString(" ")
    private val archive = File(folder, "transfer-${album.id}-${System.nanoTime()}.zip")
    private var sha: String? = null
    private var client: DesktopClient? = null
    @Volatile var lastState: RemoteState? = null
        private set
    @Volatile var attempted = false
        private set
    @Volatile private var cancelled = false

    fun stale(current: Album) = current.id != album.id || current.modifiedMs != album.modifiedMs ||
        current.shots.size != album.shots.size

    fun send(store: Projects, report: (String) -> Unit): RemoteState {
        attempted = true
        val peer = client ?: DesktopClient(code).also { client = it }
        if (!peer.paired) {
            report("核对证书与一次性配对码…")
            peer.pair(code.secret)
        }
        if (sha == null) {
            check(!stale(store.open(album.id))) { "项目已变更，请重新扫码" }
            val size = album.shots.sumOf { it.size }
            require(size < MAX_UPLOAD - 6 * 1024 * 1024 && album.shots.size <= 1500) {
                "项目超过单次传输上限，请拆分素材后在电脑导入"
            }
            check(folder.usableSpace > size + 32 * 1024 * 1024) { "需要腾出至少一份原片的临时空间" }
            store.export(album.id, archive.outputStream()) { n, total ->
                if (Thread.currentThread().isInterrupted || cancelled) throw InterruptedIOException()
                report("打包并核对原片  $n / $total")
            }
            sha = fileDigest(archive)
        }
        check(archive.isFile && !cancelled) { "缓存已失效，请重新扫码" }
        // Re-declare the same ZIP even if the last /finish response was lost. The server
        // returns its durable offset and commits a completed project at most once.
        val result = peer.send(archive, checkNotNull(sha)) { sent, total ->
            if (sent == total) {
                report("电脑正在核对素材…")
            } else {
                report("发送原片  %.1f / %.1f MB".format(Locale.ROOT, sent / 1048576.0, total / 1048576.0))
            }
        }
        return accept(result)
    }

    private fun accept(state: RemoteState): RemoteState {
        check(state.id.isNotBlank()) { "电脑尚未接收完整项目" }
        check(lastState == null || lastState?.id == state.id) { "电脑上的项目已变更，请重新配对" }
        lastState = state
        archive.delete()
        return state
    }

    fun refresh() = accept(checkNotNull(client).status())

    fun download(type: OutputType, output: OutputStream, progress: (Long, Long) -> Unit) {
        checkNotNull(client).download(type, output, progress)
    }

    fun forget() {
        cancelled = true
        archive.delete()
    }

    companion object {
        fun explain(e: Exception): String = when (e) {
            is SSLException -> "证书或地址不符，连接已停止。请在自己的电脑上重新开启配对。"
            is ApiFailure -> if (e.http == 401 || e.http == 403)
                "会话已失效，请在电脑上重新开启配对。" else e.message.orEmpty()
            is java.net.SocketTimeoutException -> "电脑响应超时。请确认两台设备在同一局域网，再试一次。"
            is InterruptedIOException -> "传输已暂停，可回到本项目继续。"
            is IOException -> "连接或文件读写中断。请检查同一局域网、电脑配对状态及存储空间。"
            else -> e.localizedMessage?.take(130) ?: "操作未完成，请重试。"
        }
    }
}
