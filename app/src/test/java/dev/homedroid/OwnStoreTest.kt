package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Homedroid's own store, as shipped in the APK: every recipe is readable, runs on arm64 and records its test. */
class OwnStoreTest {
    private val apps = listOf(File("src/main/assets/app-store/Apps"), File("app/src/main/assets/app-store/Apps"))
        .firstOrNull(File::isDirectory)

    private fun recipes(): List<Pair<String, String>> {
        assertNotNull("app-store/Apps is missing", apps)
        val dirs = apps!!.listFiles().orEmpty().filter(File::isDirectory).sortedBy { it.name }
        assertFalse("the own store has no recipes", dirs.isEmpty())
        return dirs.map { d ->
            val file = File(d, "docker-compose.yml")
            assertTrue("${d.name}: no docker-compose.yml", file.isFile)
            d.name to file.readText()
        }
    }

    @Test fun everyRecipeIsReadableTestedAndKeptOnArm64() {
        for ((id, compose) in recipes()) {
            val r = AppStoreCore.read(id, compose)
            assertNotNull("$id: not a store recipe", r)
            val tested = r!!.tested
            assertNotNull("$id: no x-homedroid record", tested)
            assertTrue("$id: x-homedroid.abis is empty", tested!!.abis.isNotEmpty())
            assertTrue("$id: x-homedroid.device is empty", tested.device.isNotBlank())
            assertNull("$id: skipped on arm64", AppStoreCore.skip(r, compose, "arm64", "UTC"))
            assertEquals("$id: own tile is not Tested on arm64-v8a", "tested", AppStoreCore.label(r, true, "arm64"))
        }
    }

    /** A Tested record covers the image that ran: a full version tag (`2.5.13`, not `2` or `latest`) or a digest. */
    @Test fun everyImageIsPinnedToAFullVersion() {
        val image = Regex("""^\s*image:\s*["']?([^"'\s#]+)""", RegexOption.MULTILINE)
        for ((id, compose) in recipes()) {
            val refs = image.findAll(compose).map { it.groupValues[1] }.toList()
            assertFalse("$id: no image", refs.isEmpty())
            for (ref in refs) {
                if ('@' in ref) continue
                val tag = ref.substringAfterLast('/').substringAfter(':', "")
                assertTrue("$id: $ref has no full version tag", '.' in tag)
            }
        }
    }
}
