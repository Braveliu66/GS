package com.shijing.capture

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalModelTest {
    @get:Rule val temp = TemporaryFolder()

    // ZIP structure fixture. Decoding the actual WebP textures is a viewer integration test.
    private fun bundle(name: String = "local.webp", reference: String = name, version: Int = 2): ByteArray {
        val fields = listOf("means", "scales", "quats", "sh0").joinToString(",") {
            """"$it":{"files":["$reference"]}"""
        }
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use {
            it.putNextEntry(ZipEntry("meta.json"))
            it.write("""{"version":$version,"count":1500,$fields}""".toByteArray())
            it.closeEntry()
            it.putNextEntry(ZipEntry(name))
            it.write(byteArrayOf(1, 2, 3))
            it.closeEntry()
        }
        return buffer.toByteArray()
    }

    @Test fun copiesOnlySelectedDocumentAndSeparatesWorkStorage() {
        val zip = bundle()
        val model = LocalModel.readDocument(temp.root, zip.inputStream())
        val second = LocalModel.readDocument(temp.root, bundle("other.webp").inputStream())
        assertNull(model.cameras)
        assertArrayEquals(zip, model.source.readBytes())
        assertEquals(1500, model.points)
        assertNotEquals(model.work, second.work)
        assertEquals(fileDigest(model.source), model.work)
    }

    @Test fun invalidDocumentsLeaveNoTemporaryFile() {
        for (bytes in listOf(bundle("../bad.webp"), bundle("code.js"), bundle(reference = "missing.webp"),
                bundle(reference = "https://example.invalid/a.webp"), bundle(version = 1), byteArrayOf(1, 2))) {
            assertThrows(Exception::class.java) { LocalModel.readDocument(temp.root, bytes.inputStream()) }
            assertTrue(temp.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun onlyCurrentPageAndTwoLocalResourcesAreAllowed() {
        val hash = "a".repeat(64)
        val page = playerUrl(Mode.OBJECT, hash)
        val model = "$LOCAL_ORIGIN/api/model.sog"
        assertEquals(Resource.PLAYER, localResource("GET", page, page))
        assertEquals(Resource.MODEL, localResource("GET", model, page))
        assertEquals(Resource.CAMERAS, localResource("GET", "$LOCAL_ORIGIN/api/cameras.json", page))
        assertEquals(Resource.DENY, localResource("POST", model, page))
        for (url in listOf(playerUrl(Mode.SPACE, hash), playerUrl(Mode.OBJECT, "b".repeat(64)),
                "file:///android_asset/mobile.html", "content://app/api/model.sog",
                "$LOCAL_ORIGIN.invalid/api/model.sog", "$LOCAL_ORIGIN/api/../model.sog",
                "$model?x", "$LOCAL_ORIGIN/api/extra", "http://127.0.0.1/api/model.sog")) {
            assertEquals(Resource.DENY, localResource("GET", url, page))
        }
        assertThrows(Exception::class.java) { playerUrl(Mode.SPACE, "untrusted&param=1") }
    }
}
