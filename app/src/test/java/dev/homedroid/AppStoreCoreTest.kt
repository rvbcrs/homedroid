package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AppStoreCoreTest {
    private fun res(name: String): String =
        javaClass.classLoader!!.getResource("app-store/$name")!!.readText()

    @Test fun readsLocalizedFields() {
        val r = AppStoreCore.read("Jellyfin", res("jellyfin.yml"))!!
        assertEquals("Jellyfin", r.title)
        assertEquals("Free software media system.", r.tagline)
        assertEquals("Media", r.category)
        assertEquals(8097, r.portMap)
        assertEquals(listOf("amd64", "arm64"), r.architectures)
    }

    @Test fun titleFallsBackToIdAndNonEnglishOnly() {
        val r = AppStoreCore.read("foo", "services:\n  a:\n    image: x:1\nx-casaos:\n  title:\n    zh_cn: 名字\n")!!
        assertEquals("名字", r.title)
        assertEquals("foo", AppStoreCore.read("foo", "services:\n  a:\n    image: x:1\nx-casaos: {}\n")!!.title)
    }

    @Test fun localeOrderAndTextForms() {
        fun title(t: String) =
            AppStoreCore.read("id", "services:\n  a:\n    image: x:1\nx-casaos:\n  title:\n$t")!!.title
        assertEquals("us", title("    en: E\n    en_US: US\n    en_us: us\n"))
        assertEquals("US", title("    en: E\n    en_US: US\n"))
        assertEquals("E", title("    de: D\n    en: E\n"))
        assertEquals("D", title("    de: D\n    fr: F\n"))
    }

    @Test fun lengthsAreCutAndPortMapChecked() {
        fun read(extra: String) = AppStoreCore.read("id", "services:\n  a:\n    image: x:1\nx-casaos:\n$extra")!!
        val r = read("  title: ${"t".repeat(150)}\n  tagline: ${"g".repeat(600)}\n  category: ${"c".repeat(60)}\n")
        assertEquals(100, r.title.length)
        assertEquals(500, r.tagline.length)
        assertEquals(40, r.category.length)
        assertEquals("", read("  title: A\n").category)
        assertNull(read("  port_map: \"0\"\n").portMap)
        assertNull(read("  port_map: \"70000\"\n").portMap)
        assertNull(read("  port_map: web\n").portMap)
        assertEquals(65535, read("  port_map: 65535\n").portMap)
        assertNull(read("  port_map: \"\"\n").portMap)
    }

    @Test fun architecturesAreNormalised() {
        val r = AppStoreCore.read("id", "services:\n  a:\n    image: x:1\nx-casaos:\n  architectures: [aarch64, X86_64, armv7]\n")!!
        assertEquals(listOf("arm64", "amd64", "arm"), r.architectures)
        assertEquals("arm64", AppStoreCore.casaArch("arm64"))
        assertEquals("arm", AppStoreCore.casaArch("arm-7"))
        assertEquals("arm", AppStoreCore.casaArch("armhf"))
        assertEquals("riscv64", AppStoreCore.casaArch("RISCV64"))
    }

    @Test fun notARecipe() {
        assertNull(AppStoreCore.read("a", "services:\n  a:\n    image: x:1\n"))
        assertNull(AppStoreCore.read("a", "x-casaos:\n  title: A\n"))
        assertNull(AppStoreCore.read("a", "\t: :"))
        assertNull(AppStoreCore.read("a", "services:\n  a:\n    image: x:1\nx-casaos: text\n"))
    }

    @Test fun envIsGenerated() {
        assertEquals(
            "AppID=big-bear-plus\nPUID=1000\nPGID=1000\nTZ=Europe/Amsterdam\n",
            AppStoreCore.env("Big_Bear+", "Europe/Amsterdam"),
        )
        assertEquals("app", AppStoreCore.envId("___"))
        assertEquals("plus-plus-plus", AppStoreCore.envId("+++"))
        assertEquals("big-bear-plus", AppStoreCore.envId("Big_Bear+"))
        assertEquals(50, AppStoreCore.envId("a".repeat(80)).length)
        assertEquals("a-b", AppStoreCore.envId("--a  b--"))
    }

    @Test fun abiNames() {
        assertEquals("arm64", AppStoreCore.archOfAbi("arm64-v8a"))
        assertEquals("arm", AppStoreCore.archOfAbi("armeabi-v7a"))
        assertEquals("amd64", AppStoreCore.archOfAbi("x86_64"))
        assertEquals("x86", AppStoreCore.archOfAbi("x86"))
    }

    @Test fun skipReasons() {
        val tz = "UTC"
        fun s(id: String) = res("$id.yml").let { AppStoreCore.skip(AppStoreCore.read(id, it)!!, it, "arm64", tz) }
        assertNull(s("uptime"))
        assertEquals(AppStoreCore.Skip.ARCH, s("amd64only"))
        assertEquals(AppStoreCore.Skip.PRIVILEGED, s("privileged"))
        assertEquals(AppStoreCore.Skip.REFUSED, s("socket"))
        val big = "services:\n  a:\n    image: x:1\nx-casaos:\n  title: A\n# " + "x".repeat(70000)
        assertEquals(AppStoreCore.Skip.TOO_BIG, AppStoreCore.skip(AppStoreCore.read("a", big.take(60000))!!, big, "arm64", tz))
    }

    @Test fun emptyArchitecturesKeepsAndTimeZoneTooBigIsReported() {
        val c = "services:\n  a:\n    image: x:1\nx-casaos:\n  title: A\n"
        val r = AppStoreCore.read("a", c)!!
        assertNull(AppStoreCore.skip(r, c, "arm64", "UTC"))
        assertEquals(AppStoreCore.Skip.TOO_BIG, AppStoreCore.skip(r, c, "arm64", "Z".repeat(ComposeAppsCore.MAX_FILE)))
    }

    @Test fun jsonRoundTrip() {
        val r = AppStoreCore.read("k", res("tested.yml"))!!
        assertNotNull(r.tested)
        assertEquals(r, AppStoreCore.fromJson(AppStoreCore.toJson(r)))
        val plain = AppStoreCore.read("u", res("uptime.yml"))!!
        assertEquals(plain, AppStoreCore.fromJson(AppStoreCore.toJson(plain)))
        assertNull(AppStoreCore.fromJson(JSONObject("{\"title\":3}")))
        assertNull(AppStoreCore.fromJson(JSONObject("{}")))
    }

    @Test fun testedIsPerArch() {
        val r = AppStoreCore.read("k", res("tested.yml"))!!
        assertEquals("tested", AppStoreCore.label(r, own = true, arch = "arm64"))
        assertEquals("homedroid", AppStoreCore.label(r, own = true, arch = "amd64"))
        assertEquals("external", AppStoreCore.label(r, own = false, arch = "arm64"))
        assertEquals("Pixel 7", r.tested!!.device)
        assertEquals("2026-12-12", r.tested!!.date)
    }

    @Test fun testedNeedsBothFields() {
        fun tested(x: String) = AppStoreCore.read("k", "services:\n  a:\n    image: x:1\nx-casaos:\n  title: A\nx-homedroid:\n$x")!!.tested
        assertNull(tested("  tested: 2026-01-01\n"))
        assertNull(tested("  abis: [arm64-v8a]\n"))
        assertNotNull(tested("  tested: 2026-01-01\n  abis: [arm64-v8a]\n"))
    }
}
