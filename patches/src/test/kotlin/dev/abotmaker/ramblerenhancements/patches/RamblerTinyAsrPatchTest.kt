package dev.abotmaker.ramblerenhancements.patches

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class RamblerTinyAsrPatchTest {
    @Test
    fun bundledArm64NativeLibraryIsValidElf64Aarch64With16KbAlignment() {
        val stream = openBundledTinyAsrResource("tinyasr/lib/arm64-v8a/$TINYASR_LIBRARY_NAME")
        assertNotNull("Expected bundled $TINYASR_LIBRARY_NAME in patch resources", stream)
        val bytes = stream!!.use { it.readBytes() }
        assertTrue("Library should be non-trivial ELF binary", bytes.size > 100_000)

        // ELF64 little-endian AArch64 header check
        assertEquals(0x7F.toByte(), bytes[0])
        assertEquals('E'.code.toByte(), bytes[1])
        assertEquals('L'.code.toByte(), bytes[2])
        assertEquals('F'.code.toByte(), bytes[3])
        assertEquals(2.toByte(), bytes[4]) // ELFCLASS64
        assertEquals(1.toByte(), bytes[5]) // ELFDATA2LSB

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val eMachine = buf.getShort(18).toInt() and 0xFFFF
        assertEquals(183, eMachine) // EM_AARCH64

        val ePhoff = buf.getLong(32).toInt()
        val ePhentsize = buf.getShort(54).toInt() and 0xFFFF
        val ePhnum = buf.getShort(56).toInt() and 0xFFFF
        var loadCount = 0
        for (i in 0 until ePhnum) {
            val off = ePhoff + i * ePhentsize
            val pType = buf.getInt(off)
            if (pType == 1) { // PT_LOAD
                val pAlign = buf.getLong(off + 48)
                assertEquals("PT_LOAD segment $loadCount must be 16 KiB aligned", 16384L, pAlign)
                loadCount++
            }
        }
        assertTrue("Expected at least 2 PT_LOAD segments", loadCount >= 2)
    }

    @Test
    fun detectsOnlySupportedTargetAbisFromApkEntries() {
        val abis = detectTinyAsrTargetAbis(
            listOf(
                "lib/arm64-v8a/libgboard.so",
                "lib/armeabi-v7a/libgboard.so",
                "lib/x86_64/libgboard.so",
                "res/layout/main.xml",
            ),
        )
        assertEquals(setOf("arm64-v8a"), abis)
        assertTrue(detectTinyAsrTargetAbis(listOf("lib/armeabi-v7a/libgboard.so")).isEmpty())
    }

    @Test
    fun ensuresInjectedSoPathInUncompressedFilesJsonIdempotently() {
        val tmpDir = Files.createTempDirectory("tinyasr-uncompressed-test").toFile()
        try {
            val json = File(tmpDir, "uncompressed-files.json")
            json.writeText(
                """
                {
                  "extensions": [".png"],
                  "paths": ["lib/arm64-v8a/libexisting.so"]
                }
                """.trimIndent(),
                Charsets.UTF_8,
            )
            val target = listOf("lib/arm64-v8a/$TINYASR_LIBRARY_NAME")
            assertTrue(ensurePathsInUncompressedJson(json, target))
            assertFalse(ensurePathsInUncompressedJson(json, target))
            val text = json.readText(Charsets.UTF_8)
            assertTrue(text.contains("lib/arm64-v8a/libexisting.so"))
            assertTrue(text.contains("lib/arm64-v8a/$TINYASR_LIBRARY_NAME"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun nativeReleaseProfileEnablesUnwindingForJniPanicGuard() {
        val cargoToml = listOf(
            File("native/Cargo.toml"),
            File("../native/Cargo.toml"),
        ).firstOrNull { it.isFile }
        assertNotNull("Expected native/Cargo.toml to exist", cargoToml)
        val content = cargoToml!!.readText(Charsets.UTF_8)
        val releaseSection = content.substringAfter("[profile.release]", "")
        assertTrue("Expected [profile.release] in native/Cargo.toml", releaseSection.isNotEmpty())
        assertTrue(
            "[profile.release] must set panic = \"unwind\" so JNI catch_unwind intercepts panics",
            Regex("""(?m)^\s*panic\s*=\s*"unwind"\s*$""").containsMatchIn(releaseSection),
        )
        assertFalse(
            "[profile.release] must not set panic = \"abort\"",
            Regex("""(?m)^\s*panic\s*=\s*"abort"\s*$""").containsMatchIn(releaseSection),
        )
    }
}
