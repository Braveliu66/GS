package com.shijing.capture

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class Mode(val code: String, val title: String) {
    OBJECT("object", "物件"), SPACE("space", "空间")
}

data class Shot(val path: String, val detail: Boolean, val digest: String, val size: Long,
                val takenMs: Long, val capture: JSONObject) {
    fun json() = JSONObject().apply {
        put("path", path)
        put("role", if (detail) "detail" else "normal")
        put("sha256", digest)
        put("bytes", size)
        put("timestamp_ms", takenMs)
        put("capture", capture)
    }
}

data class Album(val directory: File, val name: String, val mode: Mode, val shots: List<Shot>,
                 val next: Int, val modifiedMs: Long) {
    val id get() = directory.name
    val details get() = shots.count { it.detail }
    fun file(shot: Shot) = File(directory, shot.path)
    fun manifest() = JSONObject().apply {
        put("schema_version", 1)
        put("project_id", id)
        put("name", name)
        put("mode", mode.code)
        put("modified_ms", modifiedMs)
        put("next_image", next)
        put("images", JSONArray().also { array -> shots.forEach { array.put(it.json()) } })
    }
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(Locale.ROOT, it) }

/** All operations run on a single disk executor. The manifest is the commit point. */
class Projects(private val root: File) {
    private val validImage = Regex("""images/[0-9]{5,10}\.jpg""")
    private val validId = Regex("""[a-f0-9-]{36}""")

    fun albums(onError: (String) -> Unit = {}): List<Album> =
        root.listFiles().orEmpty().filter { it.isDirectory && validId.matches(it.name) }
            .mapNotNull { dir ->
                try {
                    open(dir.name)
                } catch (e: Exception) {
                    onError(dir.name)
                    null
                }
            }.sortedByDescending { it.modifiedMs }

    fun create(name: String, mode: Mode): Album {
        val dir = File(root, UUID.randomUUID().toString())
        check(File(dir, "images").mkdirs()) { "无法建立目录，请检查可用空间" }
        return commit(Album(dir, checked(name), mode, emptyList(), 1, System.currentTimeMillis()))
    }

    fun open(id: String): Album {
        require(validId.matches(id))
        val dir = File(root, id)
        val raw = JSONObject(File(dir, "manifest.json").readText())
        require(raw.getInt("schema_version") == 1 && raw.getString("project_id") == id)
        val photos = raw.getJSONArray("images")
        val shots = (0 until photos.length()).map { i ->
            val row = photos.getJSONObject(i)
            val path = row.getString("path")
            require(validImage.matches(path))
            Shot(path, row.getString("role") == "detail", row.getString("sha256"),
                row.getLong("bytes"), row.getLong("timestamp_ms"), row.getJSONObject("capture"))
        }
        val mode = Mode.values().first { it.code == raw.getString("mode") }
        return Album(dir, raw.getString("name"), mode, shots, raw.getInt("next_image"), raw.getLong("modified_ms"))
    }

    private fun checked(name: String): String {
        val clean = name.trim()
        require(clean.isNotBlank() && clean.length <= 48 && clean.none { it.isISOControl() }) { "请填写 1–48 个字的项目名" }
        return clean
    }

    private fun commit(album: Album): Album {
        val target = File(album.directory, "manifest.json")
        val temp = File(album.directory, "manifest.tmp")
        val data = album.manifest().toString(2).toByteArray()
        FileOutputStream(temp).use { out -> out.write(data); out.fd.sync() }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return album
    }

    fun rename(id: String, name: String) =
        commit(open(id).copy(name = checked(name), modifiedMs = System.currentTimeMillis()))

    fun save(id: String, jpeg: ByteArray, detail: Boolean, info: JSONObject, time: Long): Album {
        require(jpeg.size >= 4 && jpeg[0] == (-1).toByte() && jpeg[1] == 0xd8.toByte()) { "相机未输出 JPEG" }
        val old = open(id)
        check(old.directory.usableSpace > jpeg.size + 16L * 1024 * 1024) { "手机剩余空间不足" }
        var number = old.next
        var path: String
        do {
            path = "images/%05d.jpg".format(Locale.ROOT, number++)
        } while (File(old.directory, path).exists())
        val digest = MessageDigest.getInstance("SHA-256").digest(jpeg).hex()
        val shot = Shot(path, detail, digest, jpeg.size.toLong(), time, info)
        val temp = File(old.directory, "capture.tmp")
        FileOutputStream(temp).use { out -> out.write(jpeg); out.fd.sync() }
        Files.move(temp.toPath(), old.file(shot).toPath(), StandardCopyOption.ATOMIC_MOVE)
        return commit(old.copy(shots = old.shots + shot, next = number, modifiedMs = time))
    }

    fun remove(id: String, path: String): Album {
        val old = open(id)
        val item = old.shots.single { it.path == path }
        val updated = commit(old.copy(shots = old.shots - item, modifiedMs = System.currentTimeMillis()))
        val file = old.file(item)
        if (file.exists() && !file.delete()) error("已从项目移除，原片仍占用存储空间")
        return updated
    }

    /** Hash each source as it is copied. A failed export never changes the source album. */
    fun export(id: String, output: OutputStream, progress: (Int, Int) -> Unit = { _, _ -> }) {
        ZipOutputStream(output.buffered()).use { zip ->
            val album = open(id)
            check(album.shots.isNotEmpty()) { "请先拍摄照片" }
            zip.setLevel(1)
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(album.manifest().toString(2).toByteArray())
            zip.closeEntry()
            val buffer = ByteArray(128 * 1024)
            album.shots.forEachIndexed { i, shot ->
                val file = album.file(shot)
                check(file.isFile && file.length() == shot.size) { "文件缺失或长度不符 · ${shot.path}" }
                val sha = MessageDigest.getInstance("SHA-256")
                zip.putNextEntry(ZipEntry(shot.path))
                file.inputStream().use { src ->
                    while (true) {
                        val n = src.read(buffer)
                        if (n < 0) break
                        sha.update(buffer, 0, n)
                        zip.write(buffer, 0, n)
                    }
                }
                check(sha.digest().hex() == shot.digest) { "原片校验失败 · ${shot.path}" }
                zip.closeEntry()
                progress(i + 1, album.shots.size)
            }
        }
    }
}
