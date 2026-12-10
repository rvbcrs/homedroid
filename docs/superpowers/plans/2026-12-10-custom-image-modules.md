# Custom Image Modules Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let a dashboard user add a container image as a module (inspect, pre-filled form, install, edit, delete) without an APK change, and reach its data folders from Files.

**Architecture:** The form's input is stored as a list of definitions in `files/custom-apps.json`. A pure `CustomAppsCore` validates definitions and turns each into an `apps.json`-shaped entry that `Apps.parse` already understands; `Apps.catalog` returns built-in + custom, so the supervisor, installer, `oci` update driver, logs and domains work unchanged. A bounded `Oci.inspect` reads manifest and config to pre-fill the form.

**Tech Stack:** Kotlin + Android SDK only (no new dependencies), `org.json`, JUnit 4 with `TemporaryFolder`; single-file `dashboard.html`; Node built-ins (`node:test`, `node:assert/strict`, `node:vm`) for dashboard and mock tests.

**Spec:** `docs/superpowers/specs/2026-12-10-custom-image-modules-design.md`. Read it first. This plan covers the spec's order-of-work steps 1 (single image) and 2 (Files access). Step 3 (database and cache recipes, placeholders) gets its own plan after the emulator checks in the spec's "To verify first".

## Global Constraints

- No third-party Android/Kotlin library. Tests use only `junit:4.13.2` and `org.json`; Node tests use only Node built-ins.
- Pure logic lives in `*Core.kt` with zero Android imports and a matching `*CoreTest.kt`.
- No `if (app.id == ...)` branches in `AppUpdates.kt`, `Dashboard.kt` or `ServerService.kt`. Custom modules differ by data (`AppDef.custom`, `AppDef.filesDir`, `ServiceDef.lowPorts`).
- Built-in entries in `app/src/main/assets/apps.json` are not changed.
- `GET /api/modules` and `GET /api/overview` do no network I/O and run no `proot`.
- `Spec` stays deterministic: nothing random or time-based enters a command, env or workdir.
- A broken `custom-apps.json` never stops built-in modules from loading.
- A custom module never reports `current` unverified: references without a tag, or with tag `latest`, are refused.
- User input can only produce binds of the form `@data/files/<name>`.
- Every new dashboard string goes in the `customModuleCopy` catalogue with `en`, `pt-BR` and `ar` entries and identical keys. No Android strings are added (the phone gets no form).
- Job and log output stays English (`docs/i18n.md`).
- `dashboard.html` keeps every `// ---- ...` section marker and the method boundaries listed in `AGENTS.md`.
- Commit messages are plain: no `Co-Authored-By` or "Generated with" trailers. Work on a feature branch, not `main`.
- Verification commands: `node --test tests/*.test.cjs` and `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug`.

## Review Focus

Inputs the spec implies but does not spell out. Each has a test in the task named.

1. `custom-apps.json` truncated, not JSON, an object instead of a list, or holding one valid and one invalid definition: built-ins load, the valid custom one loads, nothing throws. (Task 2)
2. Volume paths `/`, `relative`, `/a/../b`, `/a//b`, `/a/`, and two paths that derive the same folder name (`/app/data`, `/app-data`): all refused with `volume_bad`. (Task 1)
3. Image configs with `ExposedPorts` or `Volumes` missing or `null`, UDP-only ports, and `Env` entries without `=`: inspect returns empty lists, no exception. (Task 3)
4. Editing a module and keeping its own port: not reported as taken by itself, in both the static list and the live probe. (Tasks 1 and 4)
5. Create, edit or delete while an install job runs: refused with `busy` and nothing is written. (Task 4, mock in Task 5)

## File Structure

| File | Responsibility |
| --- | --- |
| Create `app/src/main/java/dev/homedroid/CustomAppsCore.kt` | Definition model, validation, JSON, load/save, derive `apps.json`-shaped entry, port rules, command splitting |
| Create `app/src/test/java/dev/homedroid/CustomAppsCoreTest.kt` | Tests for the above |
| Modify `app/src/main/java/dev/homedroid/Apps.kt` | `AppDef.custom`, `AppDef.filesDir`, `ServiceDef.lowPorts`; `catalog` = built-in + custom, reloaded when the file changes |
| Modify `app/src/main/java/dev/homedroid/Oci.kt` | `inspect`, pure manifest/config parsing, `hasEnv` |
| Create `app/src/main/java/dev/homedroid/CustomModules.kt` | The `/api/modules/custom...` handlers (thin, Android-coupled) |
| Modify `Dashboard.kt`, `ServerService.kt`, `Services.kt`, `Alpine.kt`, `Deploys.kt`, `Domains.kt`, `AppsActivity.kt`, `MainActivity.kt`, `FileBrowser.kt`, `Databases.kt` | Small hooks, listed per task |
| Modify `app/src/main/assets/dashboard.html` | Add-image dialog, card badge and actions, catalogue, cluster table |
| Modify `tests/dashboard-mock/server.cjs`, `tests/dashboard-mock/fixtures.cjs`, `tests/dashboard-mock.test.cjs` | Mock parity |
| Create `tests/custom-modules.test.cjs` | Dashboard render/action tests, catalogue parity |
| Create `docs/guides/custom-images.md`; modify `README.md`, `site/` copy, `docs/i18n.md` | Docs |

---

### Task 1: Definition model, validation and storage

**Files:**
- Create: `app/src/main/java/dev/homedroid/CustomAppsCore.kt`
- Test: `app/src/test/java/dev/homedroid/CustomAppsCoreTest.kt`

**Interfaces:**
- Consumes: nothing.
- Produces:

```kotlin
class CustomApp(
    val id: String, val name: String, val image: String,
    val port: Int?, val web: Boolean,
    val volumes: List<String>, val env: Map<String, String>,
    val command: List<String>, val size: String,
)

object CustomAppsCore {
    const val FILE = "custom-apps.json"
    const val ID_PREFIX = "custom-"
    const val FILES_DIR = "files"
    const val MAX_APPS = 32
    /** Internal ports hardcoded in built-in run scripts (immich, romm). */
    val BUILTIN_INTERNAL_PORTS = setOf(3306, 5095, 5432, 6379, 6380)

    class Invalid(val code: String, val detail: String = "") : Exception(code)

    fun checkRef(ref: String)                                   // throws Invalid
    fun idFor(name: String, taken: Set<String>): String
    fun fromJson(o: JSONObject): CustomApp                      // validates, throws Invalid
    fun toJson(a: CustomApp): JSONObject
    fun load(file: File, log: (String) -> Unit = {}): List<CustomApp>   // never throws
    fun save(file: File, apps: List<CustomApp>)                 // temp file + rename
    fun volumeName(guest: String): String
    fun splitCommand(line: String): List<String>                // throws Invalid("command_bad")
    fun effectivePort(declared: Int): Int
    fun portConflict(port: Int, taken: Map<Int, String>): String?
}
```

Rules the tests pin:

| Field | Rule | Code |
| --- | --- | --- |
| `image` | ≤ 255 chars, no whitespace, `[registry/]repo:tag` or `...@sha256:<64 hex>` | `ref_bad` |
| `image` | no tag, or tag `latest` (digest refs are fine) | `ref_floating` |
| `id` | `custom-` + `[a-z0-9]{1,32}` | `id_bad` |
| `name` | 1..40 chars after trim, no control characters | `name_bad` |
| `port` | absent, or 1024..65535 (Task 8 lowers the floor to 1) | `port_bad`, below 1024: `port_low` |
| `web` | forced to `false` when `port` is absent | – |
| `volumes` | ≤ 16; each absolute, ≤ 255 chars, not `/`, no `.`/`..`/empty segment, no trailing `/`, no control characters; no two with the same `volumeName` | `volume_bad` |
| `env` | ≤ 64; key `[A-Za-z_][A-Za-z0-9_]{0,63}`; value ≤ 4096 chars, no NUL | `env_bad` |
| `command` | ≤ 32 args, each 1..1024 chars, no NUL | `command_bad` |

- `volumeName("/app/data")` is `"app-data"`: strip leading `/`, lower-case, every run of characters outside `[a-z0-9]` becomes one `-`, trim `-`; an empty result is `volume_bad`.
- `idFor("Uptime Kuma", emptySet())` is `"custom-uptimekuma"`: lower-case, keep `[a-z0-9]`, cut to 32; empty becomes `app`; if taken, append `2`, `3`, … (cutting the base so the suffix fits).
- `effectivePort(p)` returns `p` (Task 8 changes it for `p < 1024`).
- `portConflict(port, taken)` returns the owner label or null. Callers build `taken` without the module being edited.
- `splitCommand`: whitespace-separated, single and double quotes group, backslash escapes the next character outside single quotes, an unclosed quote is `command_bad`. `""` gives an empty list.
- `load`: missing file, unreadable JSON or a non-array gives an empty list; each invalid entry is skipped with one `log` line naming its index and code; duplicates of an id keep the first; at most `MAX_APPS` kept.
- `fromJson` ignores unknown keys (room for `db` and `cache` in the next plan). Missing `volumes`, `env`, `command` default to empty, `size` to `""`, `web` to `false`, `port` to absent.

- [ ] **Step 1: Write the failing tests**

```kotlin
class CustomAppsCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun def(vararg pairs: Pair<String, Any?>) = JSONObject(mapOf(
        "id" to "custom-kuma", "name" to "Uptime Kuma", "image" to "louislam/uptime-kuma:1.23.16",
        "port" to 3001, "web" to true, "volumes" to JSONArray(listOf("/app/data")),
        "env" to JSONObject(), "command" to JSONArray(), "size" to "≈ 180 MB") + pairs)

    private fun code(block: () -> Unit) = try { block(); "" } catch (e: CustomAppsCore.Invalid) { e.code }

    @Test fun refAcceptsPinnedTagsAndDigests() {
        listOf("louislam/uptime-kuma:1.23.16", "ghcr.io/org/app:v2", "localhost:5000/a/b:1",
            "nginx@sha256:" + "a".repeat(64)).forEach { assertEquals(it, "", code { CustomAppsCore.checkRef(it) }) }
    }
    @Test fun refRefusesFloatingAndMalformed() {
        assertEquals("ref_floating", code { CustomAppsCore.checkRef("nginx") })
        assertEquals("ref_floating", code { CustomAppsCore.checkRef("ghcr.io/org/app:latest") })
        assertEquals("ref_floating", code { CustomAppsCore.checkRef("localhost:5000/app") })
        listOf("", "a b:1", "nginx:", "nginx@sha256:abc", "x".repeat(256) + ":1").forEach {
            assertEquals(it, "ref_bad", code { CustomAppsCore.checkRef(it) })
        }
    }
    @Test fun roundTripsAValidDefinition() {
        val a = CustomAppsCore.fromJson(def())
        assertEquals(listOf("/app/data"), a.volumes); assertEquals(3001, a.port); assertTrue(a.web)
        assertEquals(a.image, CustomAppsCore.fromJson(CustomAppsCore.toJson(a)).image)
    }
    @Test fun portIsOptionalAndTurnsWebOff() {
        val a = CustomAppsCore.fromJson(def("port" to JSONObject.NULL, "web" to true))
        assertNull(a.port); assertFalse(a.web)
    }
    @Test fun refusesBadFields() {
        assertEquals("id_bad", code { CustomAppsCore.fromJson(def("id" to "custom-a-b")) })
        assertEquals("id_bad", code { CustomAppsCore.fromJson(def("id" to "immich")) })
        assertEquals("name_bad", code { CustomAppsCore.fromJson(def("name" to "  ")) })
        assertEquals("name_bad", code { CustomAppsCore.fromJson(def("name" to "x".repeat(41))) })
        assertEquals("port_low", code { CustomAppsCore.fromJson(def("port" to 80)) })
        assertEquals("port_bad", code { CustomAppsCore.fromJson(def("port" to 70000)) })
        assertEquals("env_bad", code { CustomAppsCore.fromJson(def("env" to JSONObject(mapOf("A=B" to "1")))) })
        assertEquals("env_bad", code { CustomAppsCore.fromJson(def("env" to JSONObject(mapOf("A" to "a\u0000b")))) })
        assertEquals("command_bad", code { CustomAppsCore.fromJson(def("command" to JSONArray(listOf("")))) })
    }
    @Test fun refusesVolumePathTricks() {
        listOf("/", "relative", "/a/../b", "/a//b", "/a/", "/a/./b").forEach {
            assertEquals(it, "volume_bad", code { CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf(it)))) })
        }
        assertEquals("volume_bad", code { CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf("/app/data", "/app-data")))) })
        assertEquals("volume_bad", code { CustomAppsCore.fromJson(def("volumes" to JSONArray((1..17).map { "/v$it" }))) })
    }
    @Test fun derivesNamesAndIds() {
        assertEquals("app-data", CustomAppsCore.volumeName("/app/data"))
        assertEquals("custom-uptimekuma", CustomAppsCore.idFor("Uptime Kuma", emptySet()))
        assertEquals("custom-uptimekuma2", CustomAppsCore.idFor("Uptime Kuma", setOf("custom-uptimekuma")))
        assertEquals("custom-app", CustomAppsCore.idFor("!!!", emptySet()))
        assertTrue(CustomAppsCore.idFor("x".repeat(60), emptySet()).length <= 39)
    }
    @Test fun splitsCommandLines() {
        assertEquals(listOf("node", "server.js", "--name", "a b"), CustomAppsCore.splitCommand("""node server.js --name "a b""""))
        assertEquals(listOf("sh", "-c", "echo 'x'"), CustomAppsCore.splitCommand("""sh -c "echo 'x'""""))
        assertEquals(emptyList<String>(), CustomAppsCore.splitCommand("  "))
        assertEquals("command_bad", code { CustomAppsCore.splitCommand("""sh -c "oops""") })
    }
    @Test fun portConflictNamesTheOwner() {
        val taken = mapOf(3000 to "AdGuard Home", 5432 to "a built-in module")
        assertEquals("AdGuard Home", CustomAppsCore.portConflict(3000, taken))
        assertNull(CustomAppsCore.portConflict(3001, taken))
    }
    @Test fun saveThenLoadAndSurviveBrokenFiles() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        assertEquals(0, CustomAppsCore.load(f).size)
        CustomAppsCore.save(f, listOf(CustomAppsCore.fromJson(def())))
        assertEquals("custom-kuma", CustomAppsCore.load(f).single().id)
        assertFalse(File(tmp.root, CustomAppsCore.FILE + ".tmp").exists())
        val logged = ArrayList<String>()
        f.writeText(JSONArray(listOf(def(), def("id" to "custom-bad", "port" to 70000), def())).toString())
        assertEquals(1, CustomAppsCore.load(f, logged::add).size)   // one invalid, one duplicate id
        assertEquals(2, logged.size)
        for (broken in listOf("{not json", "{}", "[1,2]", "")) { f.writeText(broken); assertEquals(broken, 0, CustomAppsCore.load(f).size) }
    }
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest --tests 'dev.homedroid.CustomAppsCoreTest'`
Expected: compilation error, `CustomAppsCore` unresolved.

- [ ] **Step 3: Implement `CustomAppsCore.kt`** with the signatures and rules above. Imports only `org.json` and `java.io.File`.

- [ ] **Step 4: Run to verify they pass**

Run: same command. Expected: all `CustomAppsCoreTest` tests pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/dev/homedroid/CustomAppsCore.kt app/src/test/java/dev/homedroid/CustomAppsCoreTest.kt
git commit -m "Modules: add the custom image definition model and validation"
```

---

### Task 2: Definitions become catalog entries

**Files:**
- Modify: `app/src/main/java/dev/homedroid/CustomAppsCore.kt`
- Modify: `app/src/main/java/dev/homedroid/Apps.kt` (`ServiceDef`, `AppDef`, `Apps`, `parse`, `service`)
- Modify: `app/src/main/java/dev/homedroid/Services.kt:19-47`, `app/src/main/java/dev/homedroid/Alpine.kt:30-61`
- Modify: `app/src/main/java/dev/homedroid/MainActivity.kt:595`, `Domains.kt:434`, `Dashboard.kt:971`, `AppsActivity.kt:171,559`
- Test: `CustomAppsCoreTest.kt`, `AppsTest.kt`

**Interfaces:**
- Consumes: Task 1.
- Produces:

```kotlin
// CustomAppsCore
fun toAppDefJson(a: CustomApp): JSONObject          // one apps.json-shaped entry

// Apps.kt
class ServiceDef(..., val lowPorts: Boolean = false)             // JSON key "lowPorts"
class AppDef(..., val custom: Boolean = false, val filesDir: String? = null)   // JSON keys "custom", "filesDir"
class Apps(ctx: Context, paths: Paths) {
    val catalog: List<AppDef>                       // getter: built-in + custom, reloaded when the file changes
    fun custom(): List<CustomApp>
    fun saveCustom(list: List<CustomApp>)
    companion object {
        fun customFile(root: File) = File(root, CustomAppsCore.FILE)
        fun merge(builtin: List<AppDef>, custom: List<CustomApp>): List<AppDef>
    }
}

// Alpine.command gains: portSwitch: Boolean = false
```

`toAppDefJson` output for the Task 1 sample definition:

```json
{"id":"custom-kuma","name":"Uptime Kuma","description":"","port":3001,"openable":true,
 "size":"≈ 180 MB","arches":[],"custom":true,"filesDir":"files",
 "images":{"server":"louislam/uptime-kuma:1.23.16"},
 "install":"true","uninstall":"true","data":[],"run":[],
 "services":[{"name":"server","image":"server","env":{},
              "binds":[["@data/files/app-data","/app/data"]],"lowPorts":false}],
 "update":{"kind":"oci"}}
```

- `port` is `effectivePort(declared)`, or `0` without a port; `openable` is `web`.
- The service has a `run` key only when `command` is non-empty.
- `lowPorts` is `declared port < 1024`.
- `merge` appends `parse("[...]")` of each definition and drops a custom entry whose id equals a built-in id.
- `catalog`: built-in list parsed once per instance; the custom part is re-read when the file's `lastModified()` or `length()` differs from the last read. `custom()`/`saveCustom()` and the reload share one companion lock. A failure while reading custom definitions yields the built-in list.
- `Alpine.command`: when `portSwitch`, add `"-p"` right after the `--sysvipc` position. `Services.serviceSpec` passes `svc.lowPorts`. With the flag off the argv is byte-for-byte what it is today.
- Port `0` means "no port": `Domains.kt:434` resolves such an app to `Upstream.Missing`; `Dashboard.kt:971` leaves it out of the Tailscale route map; `AppsActivity.kt:171,559` show only the size. `dashboard.html` already treats `0` as no port (`x.port` checks at `:3437`, `:3442`, `:3695`, `:3756`).
- `AppsActivity` card: when `description` is empty, show the first image reference instead (a rule on the data, not on the id).
- `MainActivity.kt:595`: keep one lazily built `Apps` and read `.catalog` on each use instead of caching the list.

- [ ] **Step 1: Write the failing tests**

In `CustomAppsCoreTest.kt`:

```kotlin
@Test fun derivesAnAppDefThroughTheRealParser() {
    val app = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(CustomAppsCore.fromJson(def()))).toString()).single()
    assertEquals("custom-kuma", app.id); assertTrue(app.custom); assertEquals("files", app.filesDir)
    assertEquals(3001, app.port); assertTrue(app.openable); assertEquals("oci", app.update.kind)
    assertEquals(mapOf("server" to "louislam/uptime-kuma:1.23.16"), app.images)
    val svc = app.services.single()
    assertEquals(listOf("@data/files/app-data" to "/app/data"), svc.binds)
    assertNull(svc.run); assertFalse(svc.lowPorts)
    assertEquals(listOf("custom-kuma-server"), app.serviceNames)
}
@Test fun everyBindStaysUnderTheModuleFilesFolder() {
    val a = CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf("/config", "/var/lib/app", "/data.d"))))
    val binds = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(a)).toString()).single().services.single().binds
    assertEquals(3, binds.size)
    assertTrue(binds.all { Regex("@data/files/[a-z0-9-]+").matches(it.first) })
}
@Test fun portlessModuleIsNotOpenableAndCommandReplacesRun() {
    val a = CustomAppsCore.fromJson(def("port" to JSONObject.NULL, "command" to JSONArray(listOf("node", "bot.js"))))
    val app = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(a)).toString()).single()
    assertEquals(0, app.port); assertFalse(app.openable)
    assertEquals(listOf("node", "bot.js"), app.services.single().run)
}
```

In `AppsTest.kt`:

```kotlin
private fun catalogFile() = listOf(File("src/main/assets/apps.json"), File("app/src/main/assets/apps.json")).first(File::isFile)

@Test fun builtInIdsNeverUseTheCustomPrefixAndCarryNoCustomFields() {
    val catalog = Apps.parse(catalogFile().readText())
    assertTrue(catalog.none { it.id.startsWith(CustomAppsCore.ID_PREFIX) || it.id == "custom" })
    assertTrue(catalog.none { it.custom || it.filesDir != null })
    assertTrue(catalog.flatMap { it.services }.none { it.lowPorts })
}
@Test fun mergeAppendsCustomAndDropsIdClashes() {
    val builtin = Apps.parse(catalogFile().readText())
    val kuma = CustomAppsCore.fromJson(JSONObject("""{"id":"custom-kuma","name":"Kuma","image":"a/b:1","port":3001,"web":true}"""))
    val merged = Apps.merge(builtin, listOf(kuma))
    assertEquals(builtin.size + 1, merged.size)
    assertEquals("custom-kuma", merged.last().id)
    assertEquals(builtin.map { it.id }, merged.dropLast(1).map { it.id })
    // A definition that somehow carries a built-in id (hand-edited file) never replaces the built-in.
    val clash = CustomApp("immich", "Fake", "a/b:1", 2283, true, emptyList(), emptyMap(), emptyList(), "")
    assertEquals(builtin.map { it.id }, Apps.merge(builtin, listOf(clash)).map { it.id })
}
@Test fun internalPortListCoversThePortsBuiltInScriptsUse() {
    val text = catalogFile().readText()
    for (p in CustomAppsCore.BUILTIN_INTERNAL_PORTS) assertTrue("$p", Regex("\\b$p\\b").containsMatchIn(text))
}
```

`Apps.merge` takes parsed lists, so the Review Focus 1 case is covered by Task 1's `saveThenLoadAndSurviveBrokenFiles` plus `mergeAppendsCustomAndDropsIdClashes`; add one more here:

```kotlin
@Test fun brokenCustomFileLeavesBuiltInsIntact() {
    val builtin = Apps.parse(catalogFile().readText())
    val f = File.createTempFile("custom", ".json").apply { writeText("{not json"); deleteOnExit() }
    assertEquals(builtin.map { it.id }, Apps.merge(builtin, CustomAppsCore.load(f)).map { it.id })
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest --tests 'dev.homedroid.CustomAppsCoreTest' --tests 'dev.homedroid.AppsTest'`
Expected: compilation errors (`toAppDefJson`, `custom`, `merge` unresolved).

- [ ] **Step 3: Implement** the fields, `toAppDefJson`, `merge`, the reloading `catalog`, the `-p` flag and the four port-0 call sites described above.

- [ ] **Step 4: Run to verify they pass**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin`
Expected: BUILD SUCCESSFUL, including the existing `SupervisorCoreTest` and `AppsTest.parsesRealCatalogWithValidUpdateSpecs` (still 21 built-ins).

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/dev/homedroid app/src/test/java/dev/homedroid
git commit -m "Modules: merge custom image definitions into the catalog"
```

---

### Task 3: Inspect an image without downloading it

**Files:**
- Modify: `app/src/main/java/dev/homedroid/Oci.kt`
- Modify: `app/src/main/java/dev/homedroid/ServerService.kt:636-644` (`installApp`)
- Test: `app/src/test/java/dev/homedroid/OciTest.kt`

**Interfaces:**
- Consumes: nothing from earlier tasks.
- Produces:

```kotlin
class ImageInfo(
    val ports: List<Int>, val volumes: List<String>, val env: Map<String, String>,
    val entrypoint: List<String>, val cmd: List<String>, val bytes: Long,
) { val size: String }          // "≈ 180 MB": bytes shr 20, at least 1

class Oci(...) {
    class InspectError(val code: String, message: String) : IOException(message)
    /** Manifest and config only; bounded for a request thread. */
    fun inspect(ref: String, deadlineMs: Long = 20_000): ImageInfo      // throws InspectError
    companion object {
        /** Digest of the linux/[arch] manifest in an index; null when there is none. */
        internal fun pickManifest(index: JSONObject, arch: String): String?
        internal fun imageInfo(manifest: JSONObject, config: JSONObject): ImageInfo
        /** Whether [rootfs] has /usr/bin/env, as a file or a symlink (not followed). */
        fun hasEnv(rootfs: File): Boolean
    }
}
```

- `pull` uses `pickManifest` for its existing platform match (same rule, including `arm` needing variant `v7`). Its retry and timeout behaviour does not change.
- `imageInfo`: `ports` are the TCP entries of `config.ExposedPorts` (`"3001/tcp"`, or a bare `"3001"`), sorted ascending, UDP dropped; `volumes` are the keys of `config.Volumes`, sorted; `env` splits each `Env` entry at the first `=`, an entry without `=` gets an empty value; `bytes` is the sum of `manifest.layers[].size`. Missing or `null` members give empty results. `config` here is the image config blob's inner `config` object, as `pull` stores it.
- `inspect` in bounded mode: every request (including the token request) has connect and read timeouts of 8 s; before each request the time left until the deadline is checked; a 429 or 5xx is not retried.
- Codes: no linux/arch manifest `no_arch`; HTTP 404 `not_found`; 401 after the token round, or 403, `auth_required`; 429/5xx `try_later`; a layer media type `supportsLayer` rejects `layer_unsupported`; timeouts, unknown host and other I/O `network`.
- `installApp`: after `alpine.prepareRootfs(dir)`, `if (!Oci.hasEnv(dir)) throw IOException("$ref has no /usr/bin/env (a scratch or distroless image); Homedroid can't start it yet")`. This applies to every image; all built-in images have it.

The network path of `inspect` has no JVM test (the registry URL is fixed to HTTPS); it is exercised on the emulator in Task 9. Say so in the commit body.

- [ ] **Step 1: Write the failing tests** in `OciTest.kt`

```kotlin
@Test fun pickManifestMatchesPlatform() {
    val index = JSONObject("""{"manifests":[
      {"digest":"sha256:amd","platform":{"os":"linux","architecture":"amd64"}},
      {"digest":"sha256:arm6","platform":{"os":"linux","architecture":"arm","variant":"v6"}},
      {"digest":"sha256:arm7","platform":{"os":"linux","architecture":"arm","variant":"v7"}},
      {"digest":"sha256:att","platform":{"os":"unknown","architecture":"unknown"}},
      {"digest":"sha256:arm64","platform":{"os":"linux","architecture":"arm64"}}]}""")
    assertEquals("sha256:arm64", Oci.pickManifest(index, "arm64"))
    assertEquals("sha256:arm7", Oci.pickManifest(index, "arm"))
    assertNull(Oci.pickManifest(index, "riscv64"))
    assertNull(Oci.pickManifest(JSONObject("""{"manifests":[{"digest":"sha256:x"}]}"""), "arm64"))
}
@Test fun imageInfoReadsPortsVolumesEnvAndSize() {
    val manifest = JSONObject("""{"layers":[{"size":104857600},{"size":83886080}]}""")
    val config = JSONObject("""{"ExposedPorts":{"8080/tcp":{},"53/udp":{},"3001/tcp":{},"9000":{}},
      "Volumes":{"/data":{},"/app/config":{}},"Env":["PATH=/bin","A=b=c","EMPTY"],
      "Entrypoint":["/init"],"Cmd":["run"]}""")
    val info = Oci.imageInfo(manifest, config)
    assertEquals(listOf(3001, 8080, 9000), info.ports)
    assertEquals(listOf("/app/config", "/data"), info.volumes)
    assertEquals(mapOf("PATH" to "/bin", "A" to "b=c", "EMPTY" to ""), info.env)
    assertEquals(listOf("/init"), info.entrypoint); assertEquals(listOf("run"), info.cmd)
    assertEquals(188743680L, info.bytes); assertEquals("≈ 180 MB", info.size)
}
@Test fun imageInfoToleratesMissingAndNullMembers() {
    for (cfg in listOf("{}", """{"ExposedPorts":null,"Volumes":null,"Env":null,"Entrypoint":null,"Cmd":null}""",
        """{"ExposedPorts":{"53/udp":{}}}""")) {
        val info = Oci.imageInfo(JSONObject("{}"), JSONObject(cfg))
        assertEquals(cfg, emptyList<Int>(), info.ports); assertEquals(emptyList<String>(), info.volumes)
        assertEquals(emptyMap<String, String>(), info.env); assertEquals("≈ 1 MB", info.size)
    }
}
@Test fun hasEnvSeesFilesAndSymlinksButNotAnEmptyRootfs() {
    val real = tmp.newFolder("real"); File(real, "usr/bin").mkdirs(); File(real, "usr/bin/env").writeText("")
    assertTrue(Oci.hasEnv(real))
    val linked = tmp.newFolder("linked"); File(linked, "usr/bin").mkdirs()
    java.nio.file.Files.createSymbolicLink(File(linked, "usr/bin/env").toPath(), java.nio.file.Paths.get("/bin/busybox"))
    assertTrue(Oci.hasEnv(linked))          // absolute guest link: dangling on the host, valid in the image
    assertFalse(Oci.hasEnv(tmp.newFolder("scratch")))
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest --tests 'dev.homedroid.OciTest'`
Expected: compilation errors (`pickManifest`, `imageInfo`, `hasEnv` unresolved).

- [ ] **Step 3: Implement** `ImageInfo`, `InspectError`, `pickManifest`, `imageInfo`, `hasEnv`, `inspect` and the `installApp` check.

- [ ] **Step 4: Run to verify they pass**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/dev/homedroid/Oci.kt app/src/main/java/dev/homedroid/ServerService.kt app/src/test/java/dev/homedroid/OciTest.kt
git commit -m "Oci: inspect an image's manifest and config without pulling it"
```

---

### Task 4: The custom module API

**Files:**
- Create: `app/src/main/java/dev/homedroid/CustomModules.kt`
- Modify: `app/src/main/java/dev/homedroid/Dashboard.kt` (routes near `:249-271`, catalog JSON near `:399-416`, `portFree` at `:1031`)
- Modify: `app/src/main/java/dev/homedroid/Deploys.kt:368` (`RESERVED_PORTS` becomes `internal`)
- Modify: `app/src/main/java/dev/homedroid/CustomAppsCore.kt`
- Test: `CustomAppsCoreTest.kt`

**Interfaces:**
- Consumes: Tasks 1–3 (`CustomAppsCore`, `Apps.custom()/saveCustom()`, `Oci.inspect`, `ImageInfo`).
- Produces: the HTTP contract below, used by Tasks 5 and 6, and

```kotlin
// CustomAppsCore
/** Warning codes for the form, from what the image declares. */
fun warnings(ports: List<Int>, volumes: List<String>, entrypoint: List<String>): List<String>
fun suggestName(ref: String): String                 // "ghcr.io/louislam/uptime-kuma:1.23.16" -> "Uptime Kuma"
fun takenPorts(
    builtin: Map<Int, String>, deploys: Map<Int, String>, reserved: Set<Int>,
    custom: List<CustomApp>, exceptId: String?,
): Map<Int, String>

// CustomModules.kt
class CustomModules(ctx: Context, paths: Paths, apps: Apps, deploys: Deploys, cfg: Config) {
    fun handle(r: Request, seg: List<String>): Response     // seg is what follows "modules/custom"
}
```

HTTP contract (all JSON; errors are `{"error": "<English text>", "code": "<code>"}`):

| Call | Request | Success | Errors |
| --- | --- | --- | --- |
| `POST modules/custom/inspect` | `{"image"}` | `{"image","name","ports":[…],"port":n\|null,"volumes":[…],"env":{…},"size","warnings":[…]}` | 400 `ref_bad`/`ref_floating`; 422 `no_arch`/`not_found`/`auth_required`/`layer_unsupported`; 502 `network`/`try_later` |
| `POST modules/custom` | definition without `id`; the start command as `commandLine` (one string) or `command` (list) | `{"ok":true,"id"}`; install job started | 400 validation codes; 409 `port_taken` (text names the owner), `busy`, `too_many` |
| `GET modules/custom/<id>` | – | the stored definition plus `commandLine` | 404 `not_found` |
| `POST modules/custom/<id>` | full definition | `{"ok":true,"updating":bool}` | as create, plus 404 `not_found` |
| `POST modules/custom/<id>/delete` | – | `{"ok":true}` | 404 `not_found`; 409 `installed`, `busy` |

- Routes go in `Dashboard.handle` before the generic `seg.size == 3 && seg[0] == "modules"` line.
- `warnings`: `no_port` when `ports` is empty; `many_ports` when it has more than one; `low_port` when the first is below 1024; `no_volumes` when `volumes` is empty; `init_entrypoint` when `entrypoint.firstOrNull() == "/init"`.
- `inspect` pre-selects `ports.firstOrNull()`. `size` is `ImageInfo.size`. `env` is the image's own environment, for display; it is not copied into the definition.
- Start command: when the body has `commandLine` and no `command`, the handler stores `CustomAppsCore.splitCommand(commandLine)`. `GET` returns `commandLine` built by `CustomAppsCore.joinCommand(command)`: arguments joined with spaces, an argument containing whitespace or a quote wrapped in double quotes with `"` and `\` escaped, so `splitCommand(joinCommand(x)) == x`. Add `fun joinCommand(args: List<String>): String` to the Produces list and this test:

```kotlin
@Test fun joinCommandRoundTrips() {
    for (args in listOf(listOf("node", "server.js"), listOf("sh", "-c", "echo \"a b\" 'c'"), listOf("a\\b", ""), emptyList())) {
        if (args.none { it.isEmpty() }) assertEquals(args, CustomAppsCore.splitCommand(CustomAppsCore.joinCommand(args)))
    }
}
```

- `suggestName`: last repository segment, `-`/`_`/`.` become spaces, each word capitalised, cut to 40.
- `takenPorts`: built-in UI ports with the module name, `BUILTIN_INTERNAL_PORTS` as `"a built-in module"`, deployment and balancer ports with the deployment name, `reserved` plus the SSH port as `"Homedroid"`, other custom modules' effective ports with their name; `exceptId` is left out.
- Create: check `Jobs.running` first (`busy`), then `MAX_APPS` (`too_many`), `checkRef`, `idFor`, validate, port conflict, live probe with `Dashboard.portFree` (make it an `internal` companion function), `saveCustom`, then `ServerService.install`. The definition's `size` comes from a fresh `Oci.inspect` when the body carries none.
- Edit: `busy` check, validate, port conflict excluding this id; the live probe is skipped when the port is unchanged or one of the module's daemons is running. If `image` changed: `Oci.inspect` first (its refusals apply), save, and when installed `ServerService.update` with `"updating": true`. Otherwise save, then `ServerService.reconcile(ctx)` and `domains.syncAuthGatesAsync(force = true)` (the existing domain sync hook used at `Dashboard.kt:841`).
- Delete: refuse when installed; remove the definition, then delete `apps.dataDir(app)` and every `apps.imageDir(app, key)` recursively without following links (use the existing `deleteRecursivelyNoFollow`).
- `GET /api/modules`: for an `AppDef` with `custom`, add `"custom": true` and `"image": a.images["server"]`. Nothing else in that handler changes.
- `inspect` runs on the request thread; it is not reachable from the polled endpoints.

- [ ] **Step 1: Write the failing tests** in `CustomAppsCoreTest.kt`

```kotlin
@Test fun warningsFollowWhatTheImageDeclares() {
    fun w(ports: List<Int>, volumes: List<String>, ep: List<String>) = CustomAppsCore.warnings(ports, volumes, ep)
    assertEquals(emptyList<String>(), w(listOf(3001), listOf("/data"), listOf("node")))
    assertEquals(listOf("no_port", "no_volumes"), w(emptyList(), emptyList(), emptyList()))
    assertEquals(listOf("many_ports", "low_port", "init_entrypoint"), w(listOf(80, 443), listOf("/config"), listOf("/init")))
}
@Test fun suggestsAReadableName() {
    assertEquals("Uptime Kuma", CustomAppsCore.suggestName("ghcr.io/louislam/uptime-kuma:1.23.16"))
    assertEquals("Nginx", CustomAppsCore.suggestName("nginx@sha256:" + "a".repeat(64)))
    assertEquals("My App", CustomAppsCore.suggestName("localhost:5000/team/my_app:2"))
}
@Test fun takenPortsListsEveryOwnerExceptTheModuleBeingEdited() {
    val kuma = CustomAppsCore.fromJson(def())
    val taken = CustomAppsCore.takenPorts(
        builtin = mapOf(3000 to "AdGuard Home"), deploys = mapOf(4000 to "blog"),
        reserved = setOf(8800), custom = listOf(kuma), exceptId = null)
    assertEquals("AdGuard Home", taken[3000]); assertEquals("blog", taken[4000])
    assertEquals("Homedroid", taken[8800]); assertEquals("a built-in module", taken[5432])
    assertEquals("Uptime Kuma", taken[3001])
    assertNull(CustomAppsCore.takenPorts(emptyMap(), emptyMap(), emptySet(), listOf(kuma), exceptId = "custom-kuma")[3001])
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest --tests 'dev.homedroid.CustomAppsCoreTest'`
Expected: compilation errors (`warnings`, `suggestName`, `takenPorts` unresolved).

- [ ] **Step 3: Implement** the three pure functions, `CustomModules.kt`, the routes and the two extra fields in the modules JSON.

- [ ] **Step 4: Run to verify they pass**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug`
Expected: BUILD SUCCESSFUL, no new lint findings.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/dev/homedroid app/src/test/java/dev/homedroid
git commit -m "Dashboard: add the custom image module API"
```

---

### Task 5: Mock API parity

**Files:**
- Modify: `tests/dashboard-mock/server.cjs` (routes before the generic `modules/<id>/<action>` line at `:673`), `tests/dashboard-mock/fixtures.cjs`
- Test: `tests/dashboard-mock.test.cjs`

**Interfaces:**
- Consumes: the HTTP contract of Task 4.
- Produces: the same five calls in the mock, and custom entries (`custom: true`, `image`) in the mock's `modules` response.

Mock behaviour: `inspect` answers from a small fixture table keyed by image reference: `louislam/uptime-kuma:1.23.16` (port 3001, volume `/app/data`, no warnings), `lscr.io/linuxserver/sonarr:4.0.0` (port 8989, entrypoint warning `init_entrypoint`), `nginx:1.27` (port 80: `low_port`), `example/private:1` (422 `auth_required`), `example/s390x-only:1` (422 `no_arch`); any other pinned reference gives a port-less image with `no_port` and `no_volumes`. Validation in the mock covers `ref_floating`, `port_taken` (against the mock's module and deployment ports) and `busy`; the full field rules stay in the JVM tests.

- [ ] **Step 1: Write the failing test** in `tests/dashboard-mock.test.cjs`, in the file's existing `f.request` style

```js
test('custom image modules: inspect, add, edit, delete', async () => {
  const f = await start();
  assert.equal((await f.request('modules/custom/inspect', 'POST', {image: 'nginx'})).data.code, 'ref_floating');
  assert.equal((await f.request('modules/custom/inspect', 'POST', {image: 'example/s390x-only:1'})).data.code, 'no_arch');
  const seen = (await f.request('modules/custom/inspect', 'POST', {image: 'louislam/uptime-kuma:1.23.16'})).data;
  assert.equal(seen.port, 3001); assert.deepEqual(seen.volumes, ['/app/data']); assert.deepEqual(seen.warnings, []);
  assert.equal(seen.name, 'Uptime Kuma');

  const taken = await f.request('modules/custom', 'POST', {name: 'X', image: 'a/b:1', port: 8096, web: true, volumes: [], env: {}, command: []});
  assert.equal(taken.status, 409); assert.equal(taken.data.code, 'port_taken');

  const made = await f.request('modules/custom', 'POST', {name: seen.name, image: seen.image, port: 3001, web: true, volumes: seen.volumes, env: {}, command: []});
  assert.equal(made.data.id, 'custom-uptimekuma');
  const card = (await f.request('modules')).data.apps.find(a => a.id === 'custom-uptimekuma');
  assert.equal(card.custom, true); assert.equal(card.image, 'louislam/uptime-kuma:1.23.16'); assert.equal(card.port, 3001);

  assert.equal((await f.request('modules/custom/custom-uptimekuma')).data.name, 'Uptime Kuma');
  assert.equal((await f.request('modules/custom/custom-uptimekuma/delete', 'POST')).data.code, 'installed');
  await f.request('modules/custom-uptimekuma/remove', 'POST', {});
  assert.equal((await f.request('modules/custom/custom-uptimekuma/delete', 'POST')).data.ok, true);
  assert.equal((await f.request('modules')).data.apps.some(a => a.id === 'custom-uptimekuma'), false);
  assert.equal((await f.request('modules/custom/custom-uptimekuma')).status, 404);
});
```

Adapt `start()` and the job-completion wait to the helpers the file already uses for install tests.

Add a second test, `custom image modules are refused while a job runs`: start a built-in install with the mock's existing slow-job hook, then assert that `POST modules/custom`, `POST modules/custom/<id>` and `POST modules/custom/<id>/delete` each answer 409 with code `busy`, and that `modules` lists no new entry afterwards.

- [ ] **Step 2: Run to verify it fails**

Run: `node --test tests/dashboard-mock.test.cjs`
Expected: the new test fails (unknown route or 404).

- [ ] **Step 3: Implement** the mock routes and fixtures.

- [ ] **Step 4: Run to verify it passes**

Run: `node --test tests/dashboard-mock.test.cjs`
Expected: all tests pass.

- [ ] **Step 5: Commit**

```bash
git add tests/dashboard-mock tests/dashboard-mock.test.cjs
git commit -m "Dashboard mock: simulate custom image modules"
```

---

### Task 6: The Add image dialog and the card

**Files:**
- Modify: `app/src/main/assets/dashboard.html` (Modules section `:2477-3628`, actions `:5092`, cluster placement table `:4675-4683`)
- Create: `tests/custom-modules.test.cjs`

**Interfaces:**
- Consumes: Task 4's HTTP contract and codes; the existing `api()`, `ask`/dialog helpers, `modCard`, `moduleConnectionLocale()`.
- Produces, inside the `// ---- Modules` section and before `const findMod =` (so the test slice used by `tests/minecraft-dashboard.test.cjs` covers them):

```js
const customModuleCopy = { en: {...}, 'pt-BR': {...}, ar: {...} };   // identical keys
const CUSTOM_ERRORS = {ref_bad: 'errRefBad', ref_floating: 'errRefFloating', no_arch: 'errNoArch', not_found: 'errNotFound',
  auth_required: 'errAuth', layer_unsupported: 'errLayer', network: 'errNetwork', try_later: 'errTryLater',
  name_bad: 'errName', port_bad: 'errPort', port_low: 'errPortLow', port_taken: 'errPortTaken', volume_bad: 'errVolume',
  env_bad: 'errEnv', command_bad: 'errCommand', too_many: 'errTooMany', busy: 'errBusy', installed: 'errInstalled'};
const CUSTOM_WARNINGS = {no_port: 'warnNoPort', many_ports: 'warnManyPorts', low_port: 'warnLowPort',
  no_volumes: 'warnNoVolumes', init_entrypoint: 'warnInit'};
function customErrorText(e, copy)            // translated text, or e.message for an unknown code
function customFormHtml(values, copy, {editing})   // step 2 markup
function customFormValues(form)              // {name, image, port, web, volumes, env, command}
async function customModuleDialog(id)        // id undefined: add; else edit
```

Actions on the delegated listener: `addCustomMod`, `editCustomMod` (`data-id`), `deleteCustomMod` (`data-id`).

Behaviour:

- Modules page header: an **Add image** button next to "Check for updates", disabled while a job runs.
- Step 1: image field and **Check**; a refusal shows `customErrorText` under the field and stays on step 1.
- Step 2: pre-filled from the inspect result (name, port, "Has a web page" checked when a port exists, one row per volume, empty environment rows, the image's own environment shown read-only and collapsed, warnings as notices, the download size). **Advanced** holds the start command as one text line, sent as typed in `commandLine` and read back from `GET modules/custom/<id>` (Task 4).
- A one-sentence trust notice (`copy.trust`) sits above the primary button: the image is not reviewed by Homedroid and can read the data of other modules on this phone.
- Primary button: **Add and install** when adding; when editing, **Save**, switching to **Save and update** as soon as the image field differs from the stored reference.
- Editing shows the image field at the top of step 2. Changing it re-runs the check before saving (the server does it; the page shows its refusal).
- `modCard`: for `x.custom`, a `Custom` badge beside the state, the image reference as the description line, an **Edit** button, and **Delete** when `!x.installed` (after an `ask` confirmation naming the module). Built-in cards are unchanged: every existing snapshot assertion in `tests/dashboard-redesign.test.cjs` still passes.
- Cluster placement table: no **Move** and no **Install on…** for rows whose module has `custom`.
- All visible text comes from `customModuleCopy[moduleConnectionLocale()]`. Arabic entries render with `lang="ar"` on the dialog, as the Mosquitto dialog does.

- [ ] **Step 1: Write the failing tests** in `tests/custom-modules.test.cjs`, slicing `dashboard.html` the way `tests/minecraft-dashboard.test.cjs:10-16` does

```js
test('catalogues have the same keys in every language', () => {
  const {customModuleCopy} = load();
  const en = Object.keys(customModuleCopy.en).sort();
  for (const l of ['pt-BR', 'ar']) assert.deepEqual(Object.keys(customModuleCopy[l]).sort(), en, l);
});
test('every error and warning code has copy', () => {
  const {customModuleCopy, CUSTOM_ERRORS, CUSTOM_WARNINGS} = load();
  for (const key of [...Object.values(CUSTOM_ERRORS), ...Object.values(CUSTOM_WARNINGS)]) assert.ok(customModuleCopy.en[key], key);
});
test('an unknown error code falls back to the phone\'s text', () => {
  const {customErrorText, customModuleCopy} = load();
  assert.equal(customErrorText({code: 'new_code', message: 'Something else'}, customModuleCopy.en), 'Something else');
  assert.equal(customErrorText({code: 'no_arch', message: 'x'}, customModuleCopy.en), customModuleCopy.en.errNoArch);
});
test('a custom card shows the badge, the image, Edit, and Delete only when not installed', () => {
  const {modCard} = load();
  const base = {id: 'custom-kuma', name: 'Uptime Kuma', description: '', image: 'louislam/uptime-kuma:1.23.16', custom: true,
    port: 3001, size: '≈ 180 MB', kind: 'app', enabled: true, state: 'running', restarts: 0, services: ['custom-kuma-server']};
  const on = modCard({...base, installed: true});
  assert.match(on, /louislam\/uptime-kuma:1\.23\.16/); assert.match(on, /data-act="editCustomMod" data-id="custom-kuma"/);
  assert.doesNotMatch(on, /deleteCustomMod/);
  assert.match(modCard({...base, installed: false, state: undefined}), /data-act="deleteCustomMod" data-id="custom-kuma"/);
});
test('a built-in card has none of the custom controls', () => {
  const {modCard} = load();
  const html = modCard({id: 'seerr', name: 'Seerr', description: 'd', port: 5055, kind: 'app', installed: true, enabled: true, state: 'running', restarts: 0, services: []});
  assert.doesNotMatch(html, /editCustomMod|deleteCustomMod/);
});
test('the form escapes what the image and the user supply', () => {
  const {customFormHtml, customModuleCopy} = load();
  const html = customFormHtml({name: '<b>x</b>', image: 'a/b:1', port: 3001, web: true, volumes: ['/d"><script>'], env: {K: '</textarea>'}, commandLine: ''}, customModuleCopy.en, {editing: false});
  assert.doesNotMatch(html, /<script>|<b>x<\/b>/);
});
test('a port-less module has no Open button', () => {
  const {modCard} = load();
  assert.doesNotMatch(modCard({id: 'custom-bot', name: 'Bot', description: '', image: 'a/bot:1', custom: true, port: 0, openable: false,
    kind: 'app', installed: true, enabled: true, state: 'running', restarts: 0, services: []}), />Open</);
});
```

`load()` runs the sliced script in a `node:vm` context with the stubs `tests/minecraft-dashboard.test.cjs` uses and returns the named bindings.

- [ ] **Step 2: Run to verify they fail**

Run: `node --test tests/custom-modules.test.cjs`
Expected: failures (`customModuleCopy` not defined).

- [ ] **Step 3: Implement** the catalogue, helpers, dialog, card changes, actions and the cluster table change. Write English copy first, then PT-BR and Arabic for every key.

- [ ] **Step 4: Run to verify everything passes**

Run: `node --test tests/*.test.cjs`
Expected: all pass, including `dashboard-redesign`, `minecraft-dashboard`, `cluster-dashboard`, `i18n` and `mobile-dashboard`.

- [ ] **Step 5: Look at it.** Start the mock (`tests/dashboard-mock/README.md` has the command), open the Modules page, add `louislam/uptime-kuma:1.23.16`, then `nginx:1.27` (low-port warning) and `example/private:1` (refusal). Check the dialog at a phone-width viewport and with the browser language set to `pt-BR` and `ar`.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/assets/dashboard.html tests/custom-modules.test.cjs app/src/main/java/dev/homedroid/CustomModules.kt
git commit -m "Dashboard: add images as modules from the Modules page"
```

---

### Task 7: Data folders in Files

**Files:**
- Modify: `app/src/main/java/dev/homedroid/FileBrowser.kt:62-78`, `app/src/main/java/dev/homedroid/Databases.kt:144-151`
- Modify: `app/src/main/java/dev/homedroid/CustomAppsCore.kt`
- Test: `CustomAppsCoreTest.kt`

**Interfaces:**
- Consumes: `AppDef.filesDir`, `AppDef.custom`, `Apps.dataDir`.
- Produces:

```kotlin
// CustomAppsCore
/** File-browser root id for module [id]: "custom-kuma" -> "customkuma". */
fun fileRootId(id: String): String
```

- `FileBrowser.roots()`: for each installed app with `filesDir != null`, add `FileRoot(CustomAppsCore.fileRootId(app.id), app.name, File(apps.dataDir(app), app.filesDir))`, creating the folder. The condition is the field, not the id.
- The root is `appdata/<id>/files`; `.secret` is its sibling and stays unreachable. The browser's existing symlink rule keeps links from leaving the root.
- `Databases.owners()`: map each such root id to `listOf("" to Owner(app.name, app.serviceNames))`, so writing to an SQLite file there is refused while the module runs.
- Root ids match `^[a-z0-9]{1,40}$` (`McpCore.kt:69-72`): `custom` + up to 32 characters is 38 at most.

- [ ] **Step 1: Write the failing tests**

```kotlin
@Test fun fileRootIdFitsTheMcpPattern() {
    assertEquals("customkuma", CustomAppsCore.fileRootId("custom-kuma"))
    val longest = CustomAppsCore.fileRootId("custom-" + "a".repeat(32))
    assertTrue(Regex("^[a-z0-9]{1,40}$").matches(longest))
}
@Test fun filesFolderHoldsEveryVolumeAndNothingElse() {
    val a = CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf("/config", "/data"))))
    val app = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(a)).toString()).single()
    assertEquals(CustomAppsCore.FILES_DIR, app.filesDir)
    assertTrue(app.services.single().binds.all { it.first.startsWith("@data/${app.filesDir}/") })
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest --tests 'dev.homedroid.CustomAppsCoreTest'`
Expected: `fileRootId` unresolved.

- [ ] **Step 3: Implement** `fileRootId`, the file root and the database owner mapping. Add the root to the mock's file-root list for an installed custom module so the Files page shows it (`tests/dashboard-mock/fixtures.cjs`), with one assertion in `tests/dashboard-mock.test.cjs`.

- [ ] **Step 4: Run to verify they pass**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin && node --test tests/*.test.cjs`
Expected: all pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/dev/homedroid app/src/test/java/dev/homedroid tests/dashboard-mock tests/dashboard-mock.test.cjs
git commit -m "Files: show a custom module's data folders"
```

---

### Task 8: Ports below 1024

This task is gated on an emulator check. Until it lands, a declared port below 1024 is refused with `port_low` and the form's `low_port` warning says the image cannot run yet.

**Files:**
- Modify: `app/src/main/java/dev/homedroid/CustomAppsCore.kt`, `app/src/main/assets/dashboard.html` (copy only)
- Test: `CustomAppsCoreTest.kt`, `tests/custom-modules.test.cjs`

**Interfaces:**
- Consumes: `ServiceDef.lowPorts` and `Alpine.command(portSwitch)` from Task 2.
- Produces: `effectivePort(p)` returns `p + 2000` for `p < 1024`; validation accepts `port` in `1..65535`.

- [ ] **Step 1: Check proot `-p` on the emulator.** Build and install the debug APK (`source tools/dev.sh && ./gradlew assembleDebug`, then `adb install -r app/build/outputs/apk/debug/app-debug.apk`), start Homedroid, and from the dashboard terminal run, in Alpine, a listener through the same proot with `-p` on port 80 (for example `busybox httpd -f -p 80` started via the `proot ... -p` command line printed by `Alpine.command`). From `adb shell`, `curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:2080/` must answer.
  - Answers: continue with Step 2.
  - Does not answer, or proot rejects `-p`: stop this task. Keep `port_low` as a refusal, change the `warnLowPort` copy to say such images are not supported, record the result in the spec's "To verify first", and commit only that.

- [ ] **Step 2: Write the failing tests**

```kotlin
@Test fun lowPortsShiftByTwoThousand() {
    assertEquals(2080, CustomAppsCore.effectivePort(80)); assertEquals(3001, CustomAppsCore.effectivePort(3001))
    val a = CustomAppsCore.fromJson(def("port" to 80))
    val app = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(a)).toString()).single()
    assertEquals(2080, app.port); assertTrue(app.services.single().lowPorts)
    assertEquals("Uptime Kuma", CustomAppsCore.takenPorts(emptyMap(), emptyMap(), emptySet(), listOf(a), null)[2080])
    assertEquals("port_bad", code { CustomAppsCore.fromJson(def("port" to 0)) })
}
```

Replace the `port_low` assertion in `refusesBadFields` with this test. In `tests/custom-modules.test.cjs`, assert that `warnLowPort` contains the `{port}` and `{shifted}` placeholders in all three languages.

- [ ] **Step 3: Run to verify they fail**, then implement: the `effectivePort` change, the validation floor, and `warnLowPort` copy ("This image listens on port {port}. Homedroid will run it on port {shifted}."). Remove `port_low` from the server and from `CUSTOM_ERRORS`.

- [ ] **Step 4: Run to verify they pass**

Run: `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin && node --test tests/*.test.cjs`
Expected: all pass.

- [ ] **Step 5: Commit**

```bash
git commit -am "Modules: run images that listen on ports below 1024"
```

---

### Task 9: Docs and the shipped path

**Files:**
- Create: `docs/guides/custom-images.md`
- Modify: `README.md`, `site/index.html` and its PT-BR route, `docs/i18n.md` (coverage paragraph on dashboard catalogues), `tests/release-docs.test.cjs` or `tests/resources.test.cjs` only if they enumerate guides or modules

**Interfaces:**
- Consumes: everything above.
- Produces: user-facing documentation and a recorded emulator run.

- [ ] **Step 1: Write the guide.** Sections: what it is; adding an image step by step; ports (one port per module, no remapping, the +2000 rule if Task 8 landed); where data lives and how to reach it in Files; updating by editing the tag; what commonly does not run (no `/usr/bin/env`: scratch and distroless images; `/init` entrypoints such as s6-overlay and LinuxServer images; images that need real root, extra capabilities or their own mounts; two modules wanting the same port); the trust note (an image can read other modules' data); limits of this version (no database helper yet, no cluster move, no private registries).

- [ ] **Step 2: Update README and site copy** (English and PT-BR) with a short feature paragraph linking the guide, and the `docs/i18n.md` sentence listing the dashboard catalogues (add "the Add image dialog and custom module cards").

- [ ] **Step 3: Run every automated check**

Run: `node --test tests/*.test.cjs && source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug`
Expected: all pass, BUILD SUCCESSFUL.

- [ ] **Step 4: Exercise it on the emulator** (`AGENTS.md`, "Exercise the shipped install path"). With a built-in module running beside it, record for the PR description:
  - add `louislam/uptime-kuma` at a pinned tag: check, form pre-fill, install, Open, first-run setup;
  - restart the module: data persists; the folder shows under Files; a file uploaded there is visible in the module;
  - edit an environment variable: only this module restarts, the built-in module's PID is unchanged;
  - edit the tag to another pinned version: **Save and update** runs the update job, the card returns to "Up to date";
  - refusals: `nginx` (no tag), an image without an arm64/amd64 variant for the emulator's CPU, a nonexistent repository;
  - a distroless image (for example `gcr.io/distroless/static-debian12` at a pinned tag): install fails with the `/usr/bin/env` message and the module stays "not installed";
  - an image with an `/init` entrypoint: the warning shows; note whether it starts;
  - disable, enable, remove, then Delete: `appdata/custom-…` and `images/custom-…-server` are gone;
  - with Homedroid stopped, write `{not json` into `files/custom-apps.json` (`adb shell run-as`), start it: built-in modules are listed and running.

  State in the PR which of these ran on an emulator and which on a physical phone.

- [ ] **Step 5: Commit**

```bash
git add docs README.md site
git commit -m "Docs: adding container images as modules"
```

---

## Not in this plan

- Database and cache recipes, `{{db.*}}`/`{{cache.*}}` placeholders and their form controls (spec order-of-work step 3): separate plan, after the PostgreSQL, MariaDB and Valkey emulator checks.
- Everything under the spec's Non-goals.
