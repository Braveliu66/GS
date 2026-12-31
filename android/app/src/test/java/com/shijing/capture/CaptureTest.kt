package com.shijing.capture

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.zip.ZipInputStream

class CaptureTest {
    private fun projects(run: (Projects) -> Unit) {
        val dir = Files.createTempDirectory("shijing-test").toFile()
        try { run(Projects(dir)) } finally { dir.deleteRecursively() }
    }

    // Format fixture only. No image recognition or reconstruction claims are made from these bytes.
    private val jpeg = byteArrayOf(-1, -40, 5, 6, -1, -39)

    @Test fun archiveRestoresRoleAndBytes() = projects { store ->
        val id = store.create("玩具", Mode.OBJECT).id
        store.save(id, jpeg, false, JSONObject(), 123)
        store.save(id, jpeg + 1, true, JSONObject().put("iso", 100), 124)
        val album = store.rename(id, "熊猫")
        assertEquals(1, store.albums().single().details)
        assertEquals("熊猫", album.name)
        val bytes = ByteArrayOutputStream()
        val progress = mutableListOf<Int>()
        store.export(id, bytes) { i, total -> assertEquals(2, total); progress += i }
        assertEquals(listOf(1, 2), progress)
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
            }
        }
        assertEquals(listOf("manifest.json", "images/00001.jpg", "images/00002.jpg"), entries.keys.toList())
        val json = JSONObject(String(entries.getValue("manifest.json")))
        assertEquals(1, json.getInt("schema_version"))
        assertEquals("object", json.getString("mode"))
        val details = json.getJSONArray("images").getJSONObject(1)
        assertEquals("detail", details.getString("role"))
        assertEquals(100, details.getJSONObject("capture").getInt("iso"))
        assertArrayEquals(jpeg + 1, entries[details.getString("path")])
        assertEquals(64, details.getString("sha256").length)
    }

    @Test fun missingCorruptOrEmptyFailsClosed() = projects { store ->
        val id = store.create("卧室", Mode.SPACE).id
        assertThrows(IllegalStateException::class.java) { store.export(id, ByteArrayOutputStream()) }
        val album = store.save(id, jpeg, false, JSONObject(), 33)
        val file = album.file(album.shots.first())
        file.writeBytes(jpeg.clone().apply { this[2] = 99 })
        assertThrows(IllegalStateException::class.java) { store.export(id, ByteArrayOutputStream()) }
        assertTrue(file.delete())
        assertThrows(IllegalStateException::class.java) { store.export(id, ByteArrayOutputStream()) }
        assertThrows(IllegalArgumentException::class.java) { store.open("../bad") }
        assertThrows(IllegalArgumentException::class.java) { store.rename(id, " ") }
    }

    @Test fun deleteThenReshootDoesNotReuseImageNames() = projects { store ->
        val id = store.create("室内", Mode.SPACE).id
        val a = store.save(id, jpeg, false, JSONObject(), 5)
        assertTrue(store.remove(id, a.shots.first().path).shots.isEmpty())
        val next = store.save(id, jpeg, true, JSONObject(), 6)
        assertEquals("images/00002.jpg", next.shots.single().path)
        assertEquals("space", next.manifest().getString("mode"))
    }

    @Test fun missingLeftRearNeedsConsistentViewsAndAClearGap() {
        fun orbit(degrees: Int): Sight {
            val angle = Math.toRadians(degrees.toDouble())
            val camera = Vec3(kotlin.math.sin(angle), 0.0, -kotlin.math.cos(angle))
            return Sight(degrees / 15 + 1, camera, camera * -1.0)
        }
        val ring = (0 until 360 step 15).map(::orbit)
        val complete = Survey(emptyList(), ring, ring.size, 1)
        assertNull(missingArc(complete))
        val gap = complete.copy(path = ring.filterNot { it.number in 14..18 }, attempted = 19)
        assertEquals("左后方", missingArc(gap)?.sector)
        assertNull(missingArc(gap.copy(parts = 2)))
        assertNull(missingArc(gap.copy(attempted = 120)))
        val straight = (1..10).map { Sight(it, Vec3(it.toDouble(),0.0,0.0), Vec3(0.0,0.0,1.0)) }
        assertNull(missingArc(Survey(emptyList(), straight, 10, 1)))
    }

    @Test fun judgeHandlesPaddedYPlane() {
        val bytes = ByteArray(102 * 64 + 7)
        val buf = ByteBuffer.wrap(bytes).apply { position(7) }
        fun fill(value: (Int, Int) -> Int): Quality {
            for (y in 0 until 64) for (x in 0 until 96) bytes[7 + 102 * y + x] = value(x, y).toByte()
            return Quality.measure(buf, 96, 64, 102, 1)
        }
        val judge = Judge()
        assertEquals(Advice.DARK, judge.inspect(fill { _, _ -> 8 }, 0f, false, 0))
        assertEquals(Advice.BRIGHT, judge.inspect(fill { _, _ -> 250 }, 0f, false, 0))
        assertEquals(Advice.PLAIN, judge.inspect(fill { _, _ -> 128 }, 0f, false, 0))
        val a = fill { x, y -> if ((x + y) % 3 == 0) 60 else 168 }
        val b = fill { x, y -> if ((x + y) % 3 == 1) 60 else 168 }
        assertEquals(Advice.FAST, judge.inspect(a, 2f, false, 10))
        assertEquals(Advice.BLUR, judge.inspect(a, 0f, true, 20))
        assertEquals(Advice.READY, judge.inspect(a, 0f, false, 30))
        judge.saved(a, 30)
        assertEquals(Advice.SAME, judge.inspect(a, 0f, false, 2000))
        assertEquals(Advice.WAIT, judge.inspect(b, 0f, false, 2100))
        assertEquals(Advice.READY, judge.inspect(b, 0f, false, 2200))
    }
}
