package com.shijing.capture

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.UUID
import java.util.zip.ZipFile

private const val MAX_SOG_BYTES = 256L * 1024 * 1024
private val webp = Regex("""[a-zA-Z0-9_-]{1,100}\.webp""")

/** Dedicated per-project internal copies never enter the exported images directory. */
data class LocalModel(val source: File, val cameras: File?, val points: Int, val work: String) {
    companion object {
        fun inspect(source: File, cameras: File? = null): LocalModel {
            require(source.length() in 1..MAX_SOG_BYTES) { "本机预览支持不超过 256 MiB 的 SOG，可将大模型保存到电脑查看。" }
            val count = ZipFile(source).use { zip ->
                require(zip.size() in 2..32) { "请使用打包的 SOG 模型文件" }
                val names = mutableSetOf<String>()
                var total = 0L
                for (entry in zip.entries()) {
                    require(!entry.isDirectory && (entry.name == "meta.json" || webp.matches(entry.name))
                        && names.add(entry.name) && entry.size in 1..MAX_SOG_BYTES) { "模型包含不支持的文件" }
                    total += entry.size
                    require(total <= MAX_SOG_BYTES) { "模型超过本机预览上限" }
                }
                val meta = zip.getEntry("meta.json") ?: error("缺少 SOG 描述文件")
                require(meta.size <= 1024L * 1024) { "模型描述文件过大" }
                val raw = zip.getInputStream(meta).use {
                    val bytes = it.readNBytes(meta.size.toInt() + 1)
                    require(bytes.size.toLong() == meta.size)
                    bytes.toString(Charsets.UTF_8)
                }
                val json = JSONObject(raw)
                require(json.optInt("version") == 2) { "当前支持 SOG v2" }
                for (channel in listOf("means","scales","quats","sh0","shN")) {
                    if (channel == "shN" && json.isNull(channel)) continue
                    val images = json.getJSONObject(channel).getJSONArray("files")
                    require(images.length() in 1..8)
                    for (i in 0 until images.length()) {
                        val file = images.getString(i)
                        require(file in names && webp.matches(file)) { "缺少模型纹理" }
                    }
                }
                json.getInt("count").also { require(it > 0) { "模型没有高斯点" } }
            }
            return LocalModel(source, cameras?.takeIf { it.isFile && it.length() in 1..16L * 1024 * 1024 }, count,
                fileDigest(source))
        }

        /** Never use a display name or an untrusted path from a document provider. */
        fun readDocument(folder: File, data: InputStream): LocalModel {
            val copy = File.createTempFile("sog-", ".sog", folder)
            try {
                data.use { input ->
                    copy.outputStream().buffered().use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var total = 0L
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            check(total <= MAX_SOG_BYTES) { "文件过大，请在电脑上打开" }
                            output.write(buffer, 0, n)
                        }
                    }
                }
                return inspect(copy)
            } catch (e: Exception) {
                copy.delete()
                throw e
            }
        }

        private fun folder(album: Album) = File(album.directory, "viewer")
        fun available(album: Album) = File(folder(album), "selected").isFile

        fun open(album: Album): LocalModel {
            val home = folder(album)
            val id = File(home, "selected").readText().trim()
            require(Regex("[a-f0-9-]{36}").matches(id))
            return inspect(File(home, "$id.sog"), File(home, "$id.json"))
        }

        /** Publish the pointer only after this revision and its optional camera file are complete. */
        internal fun receive(session: Delivery, status: RemoteState, progress: (Long, Long) -> Unit): LocalModel {
            val album = session.album
            check(session.lastState?.id == status.id && status.model)
            check(status.mode.isBlank() || status.mode == album.mode.code) { "项目模式与电脑不一致" }
            val home = folder(album)
            check(home.isDirectory || home.mkdirs()) { "无法建立作品目录" }
            val id = UUID.randomUUID().toString()
            val file = File(home, "$id.sog")
            val poses = File(home, "$id.json")
            val temp = File(home, "$id.tmp")
            val pointer = File(home, "selected")
            val old = if (pointer.isFile) pointer.readText().trim() else null
            try {
                session.download(OutputType.SOG, file.outputStream()) { done, total ->
                    check(done <= MAX_SOG_BYTES && total <= MAX_SOG_BYTES) { "文件超过预览上限，请在电脑上查看" }
                    progress(done, total)
                }
                if (status.cameras) {
                    try {
                        session.download(OutputType.CAMERAS, poses.outputStream()) { _, _ -> }
                    } catch (e: ApiFailure) {
                        if (e.http != 404) throw e
                        poses.delete()
                    }
                }
                val model = inspect(file, poses)
                temp.writeText(id)
                java.nio.file.Files.move(temp.toPath(), pointer.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                if (old != null && Regex("[a-f0-9-]{36}").matches(old) && old != id) {
                    File(home, "$old.sog").delete()
                    File(home, "$old.json").delete()
                }
                return model
            } catch (e: Exception) {
                temp.delete()
                file.delete()
                poses.delete()
                throw e
            }
        }
    }
}

enum class Resource { PLAYER, MODEL, CAMERAS, DENY }
const val LOCAL_ORIGIN = "https://appassets.androidplatform.net"
fun playerUrl(mode: Mode, work: String): String {
    require(Regex("[0-9a-f]{64}").matches(work))
    return "$LOCAL_ORIGIN/player/index.html?mode=${mode.code}&work=$work"
}
fun localResource(method: String, url: String, entry: String): Resource {
    if (method != "GET") return Resource.DENY
    return when (url) {
        entry -> Resource.PLAYER
        "$LOCAL_ORIGIN/api/model.sog" -> Resource.MODEL
        "$LOCAL_ORIGIN/api/cameras.json" -> Resource.CAMERAS
        else -> Resource.DENY
    }
}
