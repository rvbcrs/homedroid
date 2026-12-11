# Compose Modules Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let a dashboard user paste a project's `docker-compose.yml` (plus `.env` and other env files) and get one working multi-service module, with Homedroid adapting what proot cannot do as-is and reporting every line it cannot honour.

**Architecture:** Compose modules are `"kind": "compose"` entries in `custom-apps.json` holding the texts, image pins and port assignments. Pure Kotlin turns the texts into a project model (`YamlCore` → `ComposeEnvCore` → `ComposeCore.project`), assigns real ports, and translates to the `apps.json` shape `Apps.parse` reads, so the supervisor, installer, updates, logs, domains and Files work unchanged. A new proot extension (`--port-map`) gives each module its own guest-port → real-port map, so `8080:80` and one Postgres-on-5432 per module work.

**Tech Stack:** Kotlin + Android SDK only, `org.json`, JUnit 4 with `TemporaryFolder`; C patch on the pinned Termux proot 5.1.107.95; Go patch on the pinned tailscaled; single-file `dashboard.html`; Node built-ins for dashboard and mock tests.

**Spec:** `docs/superpowers/specs/2026-12-11-compose-modules-design.md` (approved 2026-12-11). Read it first, including "Decisions made by the author" and the owner's decision 15.

## Global Constraints

- No third-party Android/Kotlin library and no YAML library. JVM tests use only `junit:4.13.2` and `org.json`; Node tests only Node built-ins.
- Pure logic lives in `*Core.kt` with zero Android imports, each with a `*CoreTest.kt`.
- No `if (app.id == ...)` branches. Compose modules differ by data: `AppDef.compose`, `AppDef.hosts`, `ServiceDef.cmd/workdir/wrap/portMap`, `UpdateSpec.follow`, and the `compose-adaptations.json` asset.
- Built-in entries in `app/src/main/assets/apps.json` are not changed.
- `GET /api/modules` and `GET /api/overview` do no network I/O and run no `proot`.
- `Spec` stays deterministic: the port-map option lists entries sorted by guest port; the hosts file has a fixed path; every assigned port is stored and reused.
- A broken or unreadable compose entry never stops built-in or image modules from loading, and both savers keep entries they cannot parse.
- Compose input only produces binds of the form `@data/files/<path>`, `@data/volumes/<name>`, and the Homedroid-generated hosts file. Paths are normalized; nothing reaches outside `appdata/<id>/`.
- Never report `current` unless every image's installed digest equals its pin.
- Limits: compose text ≤ 65536 bytes; ≤ 8 env files, each ≤ 16384 bytes; ≤ 8 services per module; YAML depth ≤ 32; ≤ 20000 nodes after alias expansion; a port range ≤ 16 ports; `CustomAppsCore.MAX_APPS` (32) counts image and compose modules together.
- Port ranges: internal ports `20000..20999` (bound to loopback, refused from the tailnet); replacement and container-only published ports `21000..21999` (reachable). Both are below the ephemeral range 32768–60999.
- Every report code is in `ComposeCore.CODES`, and every code in `CODES` has an entry in each `customModuleCopy` locale (`en`, `pt-BR`, `ar`) with identical keys. No Android strings are added.
- Job and log output stays English (`docs/i18n.md`).
- `dashboard.html` keeps every `// ---- ...` section marker and the method boundaries listed in `AGENTS.md`.
- Commit messages are plain: no `Co-Authored-By` or "Generated with" trailers. Work on branch `feature/compose-modules`.
- Verification: `node --test tests/*.test.cjs` (baseline on macOS: 16 known failures in `media-stack` and `syncthing-run`, caused by macOS shell tools; no new ones) and `export JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/Users/rvbcrs/Library/Android/sdk && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug`.
- Runtime checks run on the emulator (AVD `Pixel_6_Pro_API_33`). The connected phone is used only when the owner says so.
- Native builds: `native/build-proot.sh` needs the Android NDK (present: `~/Library/Android/sdk/ndk/27.1.12297006`, darwin host). The tailscaled build and `go test` need Go, which is not installed: stop and ask the owner before installing it.

## Review Focus

Inputs the spec implies but no task's main tests exercise. Each has a test in the task named.

1. A compose file or `.env` saved on Windows (CRLF line endings, UTF-8 BOM) parses exactly like the LF version. (Task 3, Task 4)
2. `.env` values with `#` inside quotes, trailing spaces, an `export` prefix, an empty value (`DB_PASSWORD=`) and a duplicate key: compose's rules (last wins). (Task 4)
3. Service names with capitals, underscores or dots (`immich_server`, `Web.App`), and two names that normalize to the same one (`web_app`, `web-app`): normalized, or refused with `name_clash`. (Task 5)
4. Volume sources `C:\data:/data`, `~/x:/x`, `../up:/x`, `./a/../../b:/x`, `/:/host`, and a target of `/`: refused or re-rooted under `files/`, never outside `appdata/<id>/`. (Task 5)
5. Editing a running compose module without touching any image reference: no network call, no pull, the same real ports, and its own ports not reported as taken by itself. (Task 6, Task 9)

## File Structure

| File | Responsibility |
| --- | --- |
| Create `native/patches/proot-port-map.patch` | proot extension `--port-map` |
| Modify `native/build-proot.sh` | Runs on a macOS host too |
| Modify `native/patches/tailscale-local-port-map.patch` | `TS_LOCAL_PORT_DENY` |
| Create `app/src/main/java/dev/homedroid/PortMapCore.kt` | Port-map entries and the proot option string |
| Create `app/src/main/java/dev/homedroid/YamlCore.kt` | YAML subset parser with line numbers |
| Create `app/src/main/java/dev/homedroid/ComposeEnvCore.kt` | Env files and `${...}` interpolation |
| Create `app/src/main/java/dev/homedroid/ComposeCore.kt` | Compose model, report codes, port assignment, translation to the `apps.json` shape |
| Create `app/src/main/java/dev/homedroid/ComposeAppsCore.kt` | Stored compose definition: model, validation, load/save, edit and repin rules |
| Create `app/src/main/java/dev/homedroid/ServicesCore.kt` | argv and workdir rules for a service |
| Create `app/src/main/assets/compose-adaptations.json` | Known database image adaptations |
| Create `app/src/main/assets/setpriv-shim.sh` | The `setpriv` replacement |
| Create `app/src/main/java/dev/homedroid/ComposeModules.kt` | `/api/modules/custom` compose handlers (thin) |
| Modify `Apps.kt`, `Alpine.kt`, `Services.kt`, `Oci.kt`, `CustomAppsCore.kt`, `CustomModules.kt`, `ServerService.kt`, `AppUpdates.kt`, `AppUpdatesCore.kt`, `Dashboard.kt`, `Tailscale.kt` | Hooks, listed per task |
| Modify `app/src/main/assets/dashboard.html` | Compose tab, report, card, edit, catalogue |
| Modify `tests/dashboard-mock/server.cjs`, `tests/dashboard-mock/fixtures.cjs`, `tests/dashboard-mock.test.cjs` | Mock parity |
| Create `tests/compose-modules.test.cjs`, `tests/compose-shim.test.cjs` | Dashboard tests, shim behaviour |
| Create `app/src/test/resources/compose/` fixtures | Hand-written fixtures shaped like Immich, Gitea + Postgres and Vaultwarden projects (not copies of upstream files) |
| Create `docs/guides/compose-modules.md`; modify `docs/guides/custom-images.md`, `README.md`, `site/index.html`, `site/pt-br/index.html`, `docs/i18n.md` | Docs |

---

### Task 1: proot port map

**Files:**
- Create: `native/patches/proot-port-map.patch`
- Modify: `native/build-proot.sh`
- Create: `app/src/main/java/dev/homedroid/PortMapCore.kt`, `app/src/test/java/dev/homedroid/PortMapCoreTest.kt`
- Modify: `app/src/main/java/dev/homedroid/Alpine.kt` (`command`)
- Modify: `docs/superpowers/specs/2026-12-11-compose-modules-design.md` ("To verify first": dated note)

**Interfaces:**
- Produces: `data class PortMapping(val guest: Int, val real: Int, val loopback: Boolean)`; `PortMapCore.option(entries: List<PortMapping>): String?`; `Alpine.command(..., portMap: String? = null)` adds `--port-map=<value>` when non-null.

The extension, as a new `src/extension/port_map/port_map.c` modelled on `port_switch.c` (registered in `src/cli/proot.h` as `--port-map` with separator `=`, its handler in `src/cli/proot.c`, the object added to the makefile's object list, the callback declared in `extension.h`):

- Value: comma-separated `GUEST:REAL` or `GUEST:REAL:lo`, ports 1–65535, at most 64 entries, no duplicate guest. Anything else makes proot exit with an error before starting the guest.
- `bind` (and `SYS_BIND` via `socketcall`): a mapped guest port becomes its real port, for `AF_INET` and `AF_INET6`. For an `lo` entry the address is also replaced: IPv4 → `127.0.0.1`; IPv6 → `::ffff:127.0.0.1`, so a dual-stack socket keeps accepting the IPv4 loopback clients that service-name hostnames produce.
- `connect` (and `SYS_CONNECT`): when the destination is `127.0.0.0/8`, `::1` or `::ffff:127.0.0.0/104` and its port is mapped, the port becomes the real port.
- Only `bind`, `connect` and `socketcall` are filtered, without `FILTER_SYSEXIT`. No `sendto`/`recvfrom`, no stdout output. Write back the whole `sockaddr_in`/`sockaddr_in6` (`port_switch.c` writes `sizeof(pointer)`).

- [ ] **Step 1: Write `PortMapCoreTest`**

```kotlin
@Test fun optionSortsByGuestAndMarksLoopback() =
    assertEquals("80:8080,5432:20001:lo", PortMapCore.option(listOf(PortMapping(5432, 20001, true), PortMapping(80, 8080, false))))
@Test fun emptyIsNull() = assertNull(PortMapCore.option(emptyList()))
@Test(expected = IllegalArgumentException::class) fun duplicateGuestRefused() { PortMapCore.option(listOf(PortMapping(80, 8080, false), PortMapping(80, 8081, false))) }
@Test(expected = IllegalArgumentException::class) fun outOfRangeRefused() { PortMapCore.option(listOf(PortMapping(0, 8080, false))) }
```

- [ ] **Step 2: Run, expect FAIL** (`./gradlew testDebugUnitTest --tests dev.homedroid.PortMapCoreTest`: unresolved `PortMapCore`).
- [ ] **Step 3: Implement `PortMapCore` and the `portMap` parameter of `Alpine.command`** (added right after the `-p` handling).
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Make `native/build-proot.sh` work on a macOS host.** Prebuilt dir `$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64`; replace GNU `sed -i '1i ...'` with a temp-file rewrite; `nproc` falls back to `getconf _NPROCESSORS_ONLN`; `sha256sum -c` falls back to `shasum -a 256 -c`. Linux behaviour unchanged.
- [ ] **Step 6: Write the patch** against a fresh extract of the pinned tarball (`patch -p1 --dry-run` from the source root must succeed after the existing `proot-*.patch` files, in glob order).
- [ ] **Step 7: Build.** `ANDROID_NDK_HOME=~/Library/Android/sdk/ndk/27.1.12297006 native/build-proot.sh arm64-v8a` → `app/src/main/jniLibs/arm64-v8a/libproot.so` rebuilt. If the build cannot run on this host, stop and report BLOCKED with the error.
- [ ] **Step 8: Verify on the emulator.** `./gradlew assembleDebug`, install `app-arm64-v8a-debug.apk` on `Pixel_6_Pro_API_33`, start the server, install any small custom image module so Alpine and an image exist, copy a running service's proot argv from `/proc/<pid>/cmdline` (via `adb shell run-as dev.homedroid`), and run Alpine's busybox `nc` under it with `--port-map=80:8080,5432:20001:lo`, with seccomp on and with `PROOT_NO_SECCOMP=1`:
  - `nc -l -p 80` inside the map is reachable at `127.0.0.1:8080` from outside the map, and at `127.0.0.1:80` from a second process inside the same map.
  - From outside any map, `127.0.0.1:80` is refused.
  - `nc -l -p 5432` binds `127.0.0.1:20001` only (`netstat -ltn`), not the emulator's LAN address.
  - A dual-stack IPv6 listener (`python3 -m http.server --bind :: 5432` after `apk add python3`) accepts `127.0.0.1:5432` from inside the map.
- [ ] **Step 9: Record the results** as a dated note under "To verify first", check 1, in the spec. If any point fails and cannot be fixed in the patch, record it and stop with DONE_WITH_CONCERNS: the spec's fallback then applies to later tasks.
- [ ] **Step 10: Commit** `native/patches/proot-port-map.patch native/build-proot.sh PortMapCore.kt PortMapCoreTest.kt Alpine.kt` and the spec note: `proot: --port-map extension for per-module ports`.

### Task 2: Runtime checks for privilege drops and database images

**Files:**
- Modify: `docs/superpowers/specs/2026-12-11-compose-modules-design.md` (dated notes under checks 2 and 3)

**Interfaces:**
- Produces: the facts Task 6 (adaptation values) and Task 8 (which tools get a shim) rely on, written in the spec notes.

No product code. Use the Task 1 APK on the emulator and the existing custom image API (`POST /api/modules/custom`, Bearer auth with the emulator's dashboard password).

- [ ] **Step 1: Privilege drops.** Add `louislam/uptime-kuma:1.23.16` without a command; confirm the `setpriv` failure in its log. Through `run-as`, replace `usr/bin/setpriv` in `files/images/<id>-server/` with the shim text from Task 8 Step 3, restart the module, and confirm `Listening on 3001`. Inside proot `-0`, run `<tool> <user> id -u` (or the tool's own syntax) for each of `gosu`, `su-exec`, `s6-setuidgid`, `chpst` that a pulled image provides (`postgres:17.6` has `gosu`, `postgres:17.6-alpine` has `su-exec`), and note which fail.
- [ ] **Step 2: Databases.** Run `postgres:17.6`, `mariadb:11.4.8` and a current `valkey/valkey:8.1` patch tag as custom modules without a port and with `--port-map` entries `5432:20001:lo`, `3306:20002:lo`, `6379:20003:lo` (by hand through `run-as`, as in Task 1 Step 8). Start each with the candidate adaptation from Task 6's asset table, and connect with the image's own client (`psql`, `mariadb`, `valkey-cli`) from a second process in the same map on the default port. Note the exact arguments and wrapper changes each needed, and whether Valkey hit the ARM64 copy-on-write warning.
- [ ] **Step 3: Record** both results as dated notes under checks 2 and 3 in the spec.
- [ ] **Step 4: Commit** the spec: `Compose modules: runtime check results`.

### Task 3: YAML subset parser

**Files:**
- Create: `app/src/main/java/dev/homedroid/YamlCore.kt`, `app/src/test/java/dev/homedroid/YamlCoreTest.kt`

**Interfaces:**
- Produces:

```kotlin
sealed class YNode { abstract val line: Int }
class YScalar(val value: String, val isNull: Boolean, override val line: Int) : YNode()
class YList(val items: List<YNode>, override val line: Int) : YNode()
class YEntry(val keyLine: Int, val value: YNode)
class YMap(val entries: Map<String, YEntry>, override val line: Int) : YNode()   // insertion order
object YamlCore {
    class Error(val code: String, val line: Int) : Exception("$code at line $line")
    const val MAX_BYTES = 65536; const val MAX_DEPTH = 32; const val MAX_NODES = 20000
    fun parse(text: String): YNode
}
```

Scalars are always strings; `isNull` is true for an empty value or an unquoted `~`, `null`, `Null`, `NULL`. A merge key (`<<`) is not an entry: its maps are merged in, with explicit keys winning over merged ones and earlier maps in a `<<: [...]` list winning over later ones. Error codes: `yaml_tab`, `yaml_indent`, `yaml_syntax`, `yaml_tag`, `yaml_multidoc`, `yaml_complex_key`, `yaml_dup_key`, `yaml_alias`, `yaml_too_deep`, `yaml_too_big`, `yaml_too_many_nodes`, `yaml_unterminated`. Block scalar indentation indicators (`|2`) are `yaml_syntax`.

- [ ] **Step 1: Write the tests** (names and key assertions):
  - `blockMapsAndLists`, `sequenceAtKeyIndent` (`ports:\n- "80"` and `ports:\n  - "80"` give the same tree).
  - `flowCollections`: `["8080:80", '443']` → two scalars; `{A: 1, B: "x y"}` → `"1"`, `"x y"`.
  - `quotedScalars`: `'it''s'` → `it's`; `"a\tb\u00e9"` → tab and `é`; plain `22:22` → `"22:22"`.
  - `blockScalars`: `|` keeps the final newline, `|-` strips it, `>` folds lines into spaces, `>-`.
  - `comments`: `--- # x`, full-line comments, `key: v # c` → `v`, `url: http://x/#frag` → keeps `#frag`.
  - `anchorsAliasesMerge`: `x-env: &env {A: "1", B: "2"}` with `<<: *env` and `B: "3"` → A=1, B=3; `<<: [*a, *b]` with the same key in both → `*a`'s value.
  - `lineNumbers`: `services.web.image`'s `keyLine` is 3 in a 3-line file; list items carry their own lines.
  - `nullValues`: `volumes:\n  db-data:` → `isNull`; `"null"` quoted → not null.
  - `crlfAndBom` (Review Focus 1): the LF fixture and a `\uFEFF` + CRLF copy give equal trees.
  - `refusals`: one assertion per error code, each checking `code` and `line` (a tab indent on line 2 → `yaml_tab`, line 2; a second key `image` → `yaml_dup_key` on the second one's line; nine levels of ten aliases each → `yaml_too_many_nodes`; 33 nested maps → `yaml_too_deep`; 65537 bytes → `yaml_too_big`).
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement `YamlCore.parse`.** A line-based reader for block structure with a small scanner for flow collections and quoted scalars; aliases are expanded while counting nodes toward `MAX_NODES`.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit** `YamlCore.kt YamlCoreTest.kt`: `Compose modules: YAML subset parser`.

### Task 4: Env files and interpolation

**Files:**
- Create: `app/src/main/java/dev/homedroid/ComposeEnvCore.kt`, `app/src/test/java/dev/homedroid/ComposeEnvCoreTest.kt`

**Interfaces:**
- Consumes: `YNode` types (Task 3).
- Produces:

```kotlin
object ComposeEnvCore {
    class Error(val code: String, val variable: String, val message: String, val line: Int) : Exception(message)
    fun parseEnvFile(text: String): LinkedHashMap<String, String>
    fun interpolate(value: String, vars: Map<String, String>, line: Int = 0, onUnset: (String) -> Unit = {}): String
    fun interpolateTree(node: YNode, vars: Map<String, String>, onUnset: (name: String, line: Int) -> Unit = { _, _ -> }): YNode
}
```

Codes: `var_required` (`message` is the author's text, or `"<VAR> is required"`), `var_syntax`, `env_syntax`. An unknown `${VAR}` becomes an empty string and calls `onUnset`. `interpolateTree` changes scalar values only, never keys.

- [ ] **Step 1: Write the tests:**
  - `forms`: with `A=a`, `E=` (empty), `U` unset: `${A:-d}`→`a`, `${E:-d}`→`d`, `${E-d}`→``, `${U-d}`→`d`, `${A:+x}`→`x`, `${E:+x}`→``, `${E+x}`→`x`, `$A`→`a`, `${A}b`→`ab`, `$$A`→`$A`, `${U:-${A:-z}}`→`a`.
  - `requiredMissing`: `${U:?set U}` throws `Error("var_required", "U", "set U", line)`; `${E?x}` returns ``.
  - `badSyntax`: `${A` throws `var_syntax`.
  - `unsetReported`: `${U}` → `` and `onUnset("U")` called once.
  - `envFileRules` (Review Focus 2): `export A=1`, `B="x # y"`, `C=v # c`, `D='$A'`, `E=`, `F=  pad  `, `G="${A}2"`, duplicate `A=3` → A=3, B=`x # y`, C=`v`, D=`$A`, E=``, F=`pad`, G=`12`; `bad line` → `env_syntax`.
  - `envFileCrlfBom` (Review Focus 1).
  - `treeValuesOnly`: `{"${A}": "${A}"}` → key unchanged, value `a`.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.** In an env file, single-quoted values are literal; unquoted and double-quoted values interpolate from keys defined earlier in the same file.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit**: `Compose modules: env files and interpolation`.

### Task 5: Compose project model and report

**Files:**
- Create: `app/src/main/java/dev/homedroid/ComposeCore.kt`, `app/src/test/java/dev/homedroid/ComposeCoreTest.kt`
- Create: `app/src/test/resources/compose/immich/compose.yaml`, `.../immich/env`, `.../gitea/compose.yaml`, `.../vaultwarden/compose.yaml`

**Interfaces:**
- Consumes: `YamlCore.parse`, `ComposeEnvCore` (Tasks 3, 4); `CustomAppsCore.splitCommand`.
- Produces:

```kotlin
object ComposeCore {
    const val LEVEL_REFUSE = "refuse"; const val LEVEL_WARN = "warn"; const val LEVEL_INFO = "info"
    val CODES: Set<String>
    data class Line(val level: String, val code: String, val line: Int, val service: String?, val params: Map<String, String> = emptyMap())
    data class Port(val guest: Int, val wanted: Int?, val loopback: Boolean, val published: Boolean, val line: Int)
    data class Bind(val host: String, val guest: String)
    data class Service(
        val name: String, val original: String, val image: String,
        val entrypoint: List<String>?, val command: List<String>?, val workdir: String?,
        val env: Map<String, String>, val binds: List<Bind>, val ports: List<Port>, val expose: List<Int>, val line: Int,
    )
    class Project(val name: String?, val services: List<Service>, val aliases: Set<String>,
                  val extraHosts: List<Pair<String, String>>, val lines: List<Line>, val envFiles: List<String>)
    val Project.ok: Boolean   // no LEVEL_REFUSE line
    fun project(compose: String, files: Map<String, String>, arch: String): Project
    fun pullRef(image: String): String      // tag dropped when a digest is present; ":latest" added when neither
    fun followed(image: String): Boolean    // true when the reference has no digest
}
```

`services` is in start order. `name` is the normalized service name (lower case, runs of `[^a-z0-9]` become `-`, trimmed); `original` is as written. `Bind.host` is `@data/files/<normalized relative path>` or `@data/volumes/<name>`. `envFiles` is `.env` first, then every `env_file` the compose names, in order. `arch` is `Oci.archFor` output; an empty `arch` skips the platform check.

Codes and levels (all in `CODES`, together with Tasks 3, 4, 6 and 9's):
- refuse: the `yaml_*` codes, `var_required`, `var_syntax`, `env_syntax`, `env_file_missing` {file}, `no_services`, `too_many_services`, `build_only`, `docker_socket`, `platform_mismatch` {platform}, `one_shot`, `extends`, `include`, `depends_cycle`, `depends_unknown` {name}, `name_bad`, `name_clash` {name}, `image_bad`, `port_bad`, `port_range_big`, `port_twice` {port}, `volume_bad`, `volume_undeclared` {name}, `volumes_from`, `secret_source` {name};
- warn: `build_ignored`, `privileged`, `cap_add`, `devices`, `sysctls`, `security_opt`, `network_none`, `host_path_rerooted` {path, to}, `system_path_skipped` {path}, `replicas`;
- info: `ignored_key` {key}, `localtime_skipped`, `tmpfs_skipped`, `readonly_ignored`, `profile_skipped`, `var_unset` {name}.

Rules beyond the spec's tables: a short-syntax volume source starting with `.`, `/` or `~` is a bind path, anything else is a named volume; `..` that would leave the project folder, `~`, and absolute paths are re-rooted under `files/` with `host_path_rerooted`; a source with a drive letter or more than three `:`-parts is `volume_bad`; `environment` overrides `env_file` values; `restart`, `healthcheck`, `user`, `labels`, `logging`, `deploy`, `container_name` (as a key), `version` (top level) and every key the spec lists under "Everything else" produce `ignored_key` with the key; `privileged`, `cap_add`, `devices`, `sysctls`, `security_opt` produce their own warn codes. A service named in another's `depends_on` with `condition: service_completed_successfully` gets `one_shot`. A top-level `secrets:` or `configs:` entry with `file:` becomes a `Bind` of that file (mapped like a bind source) at `/run/secrets/<name>`, or at the service's `target` for configs (default `/<name>`); any other source is `secret_source`.

- [ ] **Step 1: Write the fixtures.** Hand-written, shaped like the upstream projects: Immich-like (services `immich-server`, `immich-machine-learning`, `redis`, `database`; `container_name`s; `image: ghcr.io/immich-app/immich-server:${IMMICH_VERSION:-release}`; `${UPLOAD_LOCATION}:/data`; `/etc/localtime:/etc/localtime:ro`; `env_file: [.env]`; `ports: ['2283:2283']`; `depends_on`; `healthcheck`; `restart: always`; a `name:tag@sha256:` reference; named volume `model-cache`; `shm_size`) with an env file (`UPLOAD_LOCATION=./library`, `DB_DATA_LOCATION=./postgres`, `DB_PASSWORD=postgres`, `DB_USERNAME=postgres`, `DB_DATABASE_NAME=immich`); Gitea + Postgres (`3000:3000`, `"222:22"`, `./gitea:/data`, `./postgres:/var/lib/postgresql/data`); Vaultwarden (`80` published as `8000:80`, `./vw-data:/data`).
- [ ] **Step 2: Write the tests:**
  - `immichFixture`: `ok`; services in order `redis`, `database`, `immich-machine-learning`, `immich-server` (dependencies first, file order otherwise); `immich-server`'s binds contain `Bind("@data/files/library", "/data")`; `localtime_skipped` on the localtime line; aliases contain `database`, `redis`, `immich_postgres`, `immich_redis`; `pullRef` of the digest reference drops the tag.
  - `gitea` and `vaultwarden` fixtures: `ok`; ports `Port(3000, 3000, false, true, _)`, `Port(22, 222, false, true, _)`, `Port(80, 8000, false, true, _)`.
  - `commandForms`: string `command: npm start` → `["npm", "start"]`; `entrypoint: []` → empty list, not null.
  - `envPrecedence`: env_file `A=1`, `environment: {A: 2}` → `A=2`; bare `- KEY` with `.env` `KEY=v` → `v`, without → absent.
  - `serviceNames` (Review Focus 3): `immich_server` → `immich-server`; `Web.App` → `web-app`; `web_app` + `web-app` → `name_clash`.
  - `volumePaths` (Review Focus 4): each source listed there → expected `Bind.host` or `volume_bad`; never a host outside `@data/files/` or `@data/volumes/`.
  - `ports`: `"127.0.0.1:8080:80"` → loopback published; `"3000"` → `wanted == null`, published; `- 8080` given as a YAML integer; `"8000-8003:8000-8003"` → four ports; 17 ports → `port_range_big`; `8080:80` and `8081:80` → `port_twice`.
  - `refusalsAndIgnores`: one case per code above, asserting level, code, line and service; `profiles` → service absent and `profile_skipped`; `network_mode: host` → no line.
  - `platform`: `platform: linux/amd64` with `arch = "arm64"` → `platform_mismatch`; with `arch = ""` → no line.
  - `codesComplete`: every `Line.code` produced across this test class is in `CODES`.
- [ ] **Step 3: Run, expect FAIL.**
- [ ] **Step 4: Implement `ComposeCore.project`, `pullRef`, `followed`, `CODES`.**
- [ ] **Step 5: Run, expect PASS.**
- [ ] **Step 6: Commit**: `Compose modules: project model and report`.

### Task 6: Port assignment, adaptations and translation

**Files:**
- Modify: `app/src/main/java/dev/homedroid/ComposeCore.kt`, `ComposeCoreTest.kt`
- Create: `app/src/main/assets/compose-adaptations.json`
- Create: `app/src/main/java/dev/homedroid/ComposeAppsCore.kt` (model classes only; storage comes in Task 7)

**Interfaces:**
- Consumes: `Project`, `Service`, `Port`, `Line` (Task 5); `PortMapping` (Task 1).
- Produces:

```kotlin
class Pin(val digest: String, val follow: Boolean)          // digest: "<repo as written>@sha256:<64 hex>"
class PortAssignment(val real: Int, val wanted: Int?)
class ComposeApp(val id: String, val name: String, val compose: String, val files: Map<String, String>,
                 val pins: Map<String, Pin>, val imagePorts: Map<String, List<Int>>,
                 val ports: Map<Int, PortAssignment>, val uiPort: Int?, val size: String)
// in ComposeCore:
val INTERNAL_RANGE = 20000..20999
val REPLACEMENT_RANGE = 21000..21999
const val OWNER_LOW = "low"
class Assigned(val ports: Map<Int, PortAssignment>, val lines: List<Line>)
fun assignPorts(project: Project, imagePorts: Map<String, List<Int>>, stored: Map<Int, PortAssignment>,
                taken: Map<Int, String>, inUse: (Int) -> Boolean): Assigned
class Adaptation(val family: String, val repos: List<String>, val sysvipc: Boolean, val args: List<String>,
                 val wrap: List<String>, val cache: Boolean)
fun parseAdaptations(json: String): List<Adaptation>
fun hostsFile(project: Project): String
fun toAppDefJson(app: ComposeApp, project: Project, adaptations: List<Adaptation>): JSONObject
fun sizeLabel(bytes: Long): String     // "≈ 520 MB" below 1 GiB, "≈ 1.9 GB" from 1 GiB
fun staleImageDirs(id: String, keys: Set<String>, existing: List<String>): List<String>
```

`imagePorts`, `pins` and `ports` keys: written image reference, written image reference, guest port. `ComposeApp.uiPort` is a guest port.

`assignPorts`: guest ports are the union of every service's published container ports, `expose`, and its image's `imagePorts`, once per module. Per guest port:
- Published with `wanted = h`: if `stored[guest]?.wanted == h`, keep the stored real port. Otherwise use `h` when `h >= 1024`, `h !in taken` and `!inUse(h)`. Otherwise take the lowest free port of `REPLACEMENT_RANGE` and add warn `port_replaced` {wanted, real, owner}. `owner` is `taken[h]`, `CustomAppsCore.OWNER_PHONE` when only `inUse` said so, or `OWNER_LOW`.
- Published without `wanted`: the stored real port, else the lowest free port of `REPLACEMENT_RANGE`.
- Internal: the stored real port, else the lowest free port of `INTERNAL_RANGE`.
- "Free" means not in `taken`, not already assigned in this module, and `!inUse`. An exhausted range gives refuse `ports_exhausted`.

`toAppDefJson` output: `id`, `name`, `description: ""`, `port` = real port of `uiPort` (0 when null), `openable` = `uiPort != null`, `size`, `arches: []`, `custom: true`, `compose: true`, `filesDir: "files"`, `install: "true"`, `uninstall: "true"`, `data: []`, `run: []`, `hosts` = `hostsFile(project)`, and these fields:
- `images`: one key per distinct pin; the key is the normalized name of the first service using it.
- `update`: `{kind: "oci", follow: {key: written ref}}` for followed pins.
- `services`, per service: `name`, `image` key, `env`, `binds`, `sysvipc`, `args`, `wrap`, and `portMap` (the same `[[guest, real, loopback]]` list for every service, sorted by guest). With `entrypoint` set, `run` = entrypoint + (command or nothing). With only `command` set, `cmd` = command. `workdir` when set.

Adaptations: apply when the service's `entrypoint` is null and the pin's repository matches one of `repos`. Compare after normalizing (`postgres` → `docker.io/library/postgres`, `ghcr.io/x/y` as is). They set `sysvipc`, append `args`, and set `wrap`. Report lines:
- warn `adapt_skipped` when the entrypoint is overridden;
- warn `cache_no_password` for a `cache` family service with neither `--requirepass` in its command nor an env key containing `PASSWORD`;
- warn `db_latest` for an adapted image followed on `latest` or no tag.

Asset `compose-adaptations.json`, values from Task 2's notes. Expected starting point:
- `postgres`: repos `docker.io/library/postgres`, `docker.io/pgvector/pgvector`, `docker.io/postgis/postgis`, `ghcr.io/immich-app/postgres`, `docker.io/tensorchord/pgvecto-rs`. `sysvipc: true`, `args: ["-c", "dynamic_shared_memory_type=mmap"]`, `wrap`: the Immich recipe's `pg_hba.conf` tightening as `["/bin/sh", "-ec", "<script ending in exec \"$@\">", "sh"]`.
- `mariadb`: repos `docker.io/library/mariadb`, `docker.io/library/mysql`. `args: ["--innodb-use-native-aio=0", "--skip-name-resolve"]`, `wrap`: the Romm recipe's localhost-hostname fix (when `$1` is `docker-entrypoint.sh`, run the sed-patched copy instead).
- `redis`: repos `docker.io/library/redis`, `docker.io/valkey/valkey`. `cache: true`, `wrap` only if Task 2 showed the copy-on-write warning blocks start.

- [ ] **Step 1: Write the tests:**
  - `assignPublishedFree`: `8000:80`, nothing taken → `ports[80] == PortAssignment(8000, 8000)`, no lines.
  - `assignReplacedWithOwner`: `2283:2283`, `taken = {2283: "Immich"}` → real 21000, warn `port_replaced` {wanted 2283, real 21000, owner Immich}.
  - `assignLowAndProbe`: `80:80` → owner `low`; `inUse(8000)` true → owner `phone`.
  - `assignKeepsStored` (Review Focus 5): stored `{80: (21003, 8000)}` and `8000` now free → still 21003; stored `{80: (8000, 8000)}` and `8000` in `taken` → still 8000.
  - `assignInternal`: postgres image port 5432 not published → real 20000, `loopback` in the port map; the same image port in two services → one entry.
  - `exhausted`: 1000 internal ports taken → refuse `ports_exhausted`.
  - `translationImmich`: images deduped (two services, one image → one key); `immich-server` has `cmd` absent and `run` absent (image's own); `database` has `sysvipc`, the mmap args and the `wrap`; every service's `portMap` is identical; `hosts` has a `127.0.0.1` line listing `database` and `immich_postgres`; `update.follow` maps the server key to the written `release` reference; every bind host starts with `@data/`.
  - `entrypointOverrideSkipsAdaptation` → `adapt_skipped`; `cacheWithoutPassword` → `cache_no_password`; `dbOnLatest` → `db_latest`.
  - `extraHosts`: `host.docker.internal:host-gateway` → `127.0.0.1 host.docker.internal`.
  - `adaptationsAssetParses`: the asset (read like `AppsTest` reads `apps.json`) parses, and every repo is fully qualified.
  - `sizeLabels`: 545259520 → `"≈ 520 MB"`, 2040109466 → `"≈ 1.9 GB"`.
  - `staleDirs`: id `custom-imm`, keys {server, database}, existing [`custom-imm-server`, `custom-imm-old`, `custom-other-x`] → [`custom-imm-old`].
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit**: `Compose modules: ports, adaptations and translation`.

### Task 7: Storage and catalog merge

**Files:**
- Modify: `app/src/main/java/dev/homedroid/ComposeAppsCore.kt`, `CustomAppsCore.kt`, `Apps.kt`
- Create: `app/src/test/java/dev/homedroid/ComposeAppsCoreTest.kt`; modify `AppsTest.kt`

**Interfaces:**
- Consumes: `ComposeApp`, `Pin`, `PortAssignment`, `ComposeCore.project`, `ComposeCore.toAppDefJson`, `ComposeCore.parseAdaptations` (Tasks 5, 6).
- Produces:

```kotlin
object ComposeAppsCore {
    const val KIND = "compose"
    const val MAX_COMPOSE = 65536; const val MAX_FILES = 8; const val MAX_FILE = 16384; const val MAX_SERVICES = 8
    fun fromJson(o: JSONObject): ComposeApp         // throws CustomAppsCore.Invalid
    fun toJson(a: ComposeApp): JSONObject
    fun load(file: File, log: (String) -> Unit = {}): List<ComposeApp>
    fun save(file: File, apps: List<ComposeApp>, log: (String) -> Unit = {})
}
// ServiceDef gains: cmd: List<String>? = null, workdir: String? = null, wrap: List<String> = emptyList(), portMap: List<PortMapping> = emptyList()
// AppDef gains: compose: Boolean = false, hosts: String? = null
// UpdateSpec gains: follow: Map<String, String> = emptyMap()
// Apps gains: fun composeApps(): List<ComposeApp>; fun saveCompose(list: List<ComposeApp>)
// Apps.merge(builtin: List<AppDef>, custom: List<CustomApp>, compose: List<ComposeApp> = emptyList(), adaptations: List<ComposeCore.Adaptation> = emptyList()): List<AppDef>
```

- `CustomAppsCore.fromJson` refuses any entry with a `kind` (`Invalid("kind_other")`), so the two parsers never accept each other's entries.
- Both savers share one private writer in `CustomAppsCore`: it writes the given entries and keeps every old entry that the calling kind cannot parse. That is the existing `keptEntries` behaviour, generalized with a validity predicate.
- `ComposeAppsCore.fromJson` codes: `id_bad`, `name_bad`, `compose_bad` (empty or over `MAX_COMPOSE`), `files_bad` (count, size, name not `.env` or a relative path without `..`), `pins_bad` (digest not `<repo>@sha256:<64 hex>`), `ports_bad` (key or real outside 1–65535), `size_bad`.
- In `CustomCatalog`, a compose entry whose `project(compose, files, arch = "")` is not `ok` is skipped and logged.
- `Apps` reads the adaptations asset once per instance and passes it to `CustomCatalog.get`.
- `Apps.parse` reads the new service fields (`portMap` as `[[g, r, lo]]`), `compose`, `hosts` and `update.follow`.

- [ ] **Step 1: Write the tests:**
  - `roundTrip`: `fromJson(toJson(a))` equals `a` field by field.
  - `eachSaverKeepsTheOther`: image save keeps a compose entry byte-identical, and vice versa; a hand-broken compose entry survives both.
  - `invalidEntries`: one case per code.
  - `AppsTest.mergeCompose`: a stored Immich-fixture `ComposeApp` merges into an `AppDef` with `compose`, `custom`, four services, the `portMap` on each, `hosts`, and `update.follow`; a compose entry with a refused project leaves built-ins and image modules intact.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS** (the full `testDebugUnitTest`, since `Apps.parse` changed).
- [ ] **Step 5: Commit**: `Compose modules: storage and catalog merge`.

### Task 8: Launching services, hosts file and the setpriv shim

**Files:**
- Create: `app/src/main/java/dev/homedroid/ServicesCore.kt`, `app/src/test/java/dev/homedroid/ServicesCoreTest.kt`
- Modify: `app/src/main/java/dev/homedroid/Services.kt`, `Oci.kt` (companion), `ServerService.kt` (`installApp`)
- Create: `app/src/main/assets/setpriv-shim.sh`, `tests/compose-shim.test.cjs`; add a shim test to the existing Oci test class

**Interfaces:**
- Consumes: `ServiceDef` fields, `AppDef.hosts`, `AppDef.compose` (Task 7); `PortMapCore.option`, `Alpine.command(portMap)` (Task 1); `ComposeCore.staleImageDirs` (Task 6).
- Produces: `ServicesCore.argv(svc: ServiceDef, image: ImageConfig?): List<String>`; `ServicesCore.workdir(svc: ServiceDef, image: ImageConfig?): String`; `Oci.writeShims(rootfs: File, shim: String): List<String>` (returns the replaced paths).

`argv` = `svc.wrap` + (`svc.run` ?: image entrypoint + (`svc.cmd` ?: image cmd)) + `svc.args`. `workdir` = `svc.workdir` ?: image workdir ?: `/root`.

- [ ] **Step 1: Write the tests:**
  - `ServicesCoreTest`: `run` wins over image and `cmd`; `cmd` replaces only the image cmd; `wrap` is prefixed and `args` appended; no image → `run` + `args`; workdir precedence.
  - Oci shim test (`TemporaryFolder`): a rootfs with `bin/sh` and `usr/bin/setpriv` → replaced, mode executable, returns `["usr/bin/setpriv"]`; no `bin/sh` → nothing replaced; no setpriv → nothing; a second call → no change.
  - `tests/compose-shim.test.cjs`: run the asset with `sh`. `--reuid=1000 --regid 1000 --init-groups --inh-caps=-all echo hi` prints `hi`; `--reuid 1000 -- printf x` prints `x`; `--clear-groups env` runs `env`.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Add the shim asset**, exactly:

```sh
#!/bin/sh
# Homedroid: proot cannot change capabilities or users, so run the command as the current user.
while [ $# -gt 0 ]; do
  case "$1" in
    --) shift; break ;;
    --reuid|--regid|--ruid|--euid|--rgid|--egid|--groups|--inh-caps|--ambient-caps|--bounding-set|--securebits|--pdeathsig|--selinux-label|--apparmor-profile|--landlock-access|--landlock-rule) shift 2 ;;
    -*) shift ;;
    *) break ;;
  esac
done
exec "$@"
```

- [ ] **Step 4: Implement:**
  - `ServicesCore`. `Services.serviceSpec` uses `ServicesCore`, passes `PortMapCore.option(svc.portMap)` as `portMap`, and, when `app.hosts != null`, writes `appdata/<id>/.compose/hosts` if its content differs and binds it to `/etc/hosts`.
  - `Oci.writeShims` replaces `usr/bin/setpriv` and `bin/setpriv`, plus any tool Task 2 found failing (as further paths with the same shim when its option syntax fits, otherwise recorded as not shimmed in the ledger).
  - `installApp`: after each pull of an `app.custom` image, read the asset and call `writeShims`. For an `app.compose` app, remove the `staleImageDirs` folders after its pulls.
- [ ] **Step 5: Run, expect PASS.**
- [ ] **Step 6: Commit**: `Compose modules: service launch rules, hosts file and setpriv shim`.

### Task 9: Pinning and the compose API

**Files:**
- Modify: `app/src/main/java/dev/homedroid/Oci.kt`, `CustomModules.kt`, `CustomAppsCore.kt` (`takenPorts`), `Dashboard.kt` (`/api/modules` fields), `ComposeAppsCore.kt`
- Create: `app/src/main/java/dev/homedroid/ComposeModules.kt`
- Test: the Oci test class, `CustomAppsCoreTest.kt`, `ComposeAppsCoreTest.kt`

**Interfaces:**
- Consumes: everything from Tasks 5–8.
- Produces:

```kotlin
fun Oci.resolve(ref: String, deadlineMs: Long = 20_000): String   // "<repo as written>@sha256:<hex>", throws InspectError like inspect
// Oci companion:
internal fun digestOf(manifestBytes: ByteArray): String           // "sha256:<hex>"
fun pinnedRef(written: String, digest: String): String            // tag dropped, registry/repo as written
// CustomAppsCore:
fun takenPorts(builtin: Map<Int, String>, deploys: Map<Int, String>, reserved: Set<Int>, custom: List<CustomApp>,
               exceptId: String?, compose: List<ComposeApp> = emptyList()): Map<Int, String>
// ComposeAppsCore:
fun editAction(old: ComposeApp, new: ComposeApp, installed: Boolean): CustomAppsCore.EditAction
```

- `ComposeCore` additions to `CODES`: refuse `ports_exhausted` (Task 6), `inspect_no_arch`, `inspect_not_found`, `inspect_auth_required`, `inspect_layer_unsupported`, `inspect_network`, `inspect_try_later`; warn `port_replaced`, `adapt_skipped`, `cache_no_password`, `db_latest` (Task 6), `init_entrypoint`, `big_image` (compressed size ≥ 1 GiB).
- `CHECK_DEADLINE_MS = 90_000` for one Check across all images; each request keeps `Oci`'s existing timeouts.
- `editAction`: `UPDATE` when installed and any pin differs; `RECONCILE` when pins are equal; `NONE` when not installed.

API (inside the existing `CustomModules.handle`, delegating to `ComposeModules`):

| Call | Body | Response |
| --- | --- | --- |
| `POST /api/modules/custom/compose/check` | `{compose, files, id?, pins?}` | 200 report (below); 400 `too_big`/`files_bad` for request shape only; 409 `busy` while a job runs |
| `POST /api/modules/custom` | `{kind: "compose", name, compose, files, pins, uiPort}` | `{ok, id}`; 422 `{code: "compose_refused", lines}` |
| `GET /api/modules/custom/<id>` | — | `{id, kind: "compose", name, compose, files, uiPort}` |
| `POST /api/modules/custom/<id>` | as create | `{ok, updating}`; 422 as create |
| `POST /api/modules/custom/<id>/delete` | — | as for image modules |

Report shape: `{ok, name, size, files: [".env", ...], services: [{name, image, pinned, size, adapted}], lines: [{level, code, line, service, params}], ports: [{guest, real, wanted, published, loopback, service}], uiPort, pins: {ref: {digest, follow}}}`. `uiPort` suggests the first published guest port.

Check flow:
1. `project(...)`.
2. Per distinct written reference: with `id`, a stored pin for that reference is reused with its stored `imagePorts` and size, without network. Otherwise a request pin whose repository matches is inspected by digest. Otherwise `resolve(pullRef)` then inspect by digest. Inspect errors become `inspect_<code>` lines on that service's `image` line.
3. `takenPorts` covers built-in UI ports, `BUILTIN_INTERNAL_PORTS`, deployments, `Deploys.RESERVED_PORTS` + `OWN_PORTS` + the SSH port, image modules, and other compose modules' real ports, leaving out `id`.
4. `assignPorts`, with `inUse` = `!Dashboard.portFree` except for ports already assigned to this module while it runs.

Create and edit run the same flow with the given pins, then save and call `ServerService.install` / `editAction`. Image module `portRefusal` passes the compose list to `takenPorts`. `/api/modules` adds `compose: true` and `services` (count) for compose entries; `image` stays only for image modules. The module limit counts both kinds. Delete handles a compose id like an image id (definition, data folder, every image folder).

- [ ] **Step 1: Write the tests:**
  - `digestOf`: known bytes → known `sha256:` value.
  - `pinnedRef("ghcr.io/a/b:release", d) == "ghcr.io/a/b@$d"`; `pinnedRef("postgres", d) == "postgres@$d"`.
  - `takenPortsIncludesCompose`: compose real ports owned by its name; `exceptId` leaves them out.
  - `editActionCases` (Review Focus 5): equal pins with installed → `RECONCILE`; a changed pin → `UPDATE`; not installed → `NONE`.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement**, refactoring `Oci.fetchJson` so `resolve` sees the raw manifest bytes. `resolve` follows the tag to the index or manifest the registry serves, without choosing an architecture.
- [ ] **Step 4: Run, expect PASS.** Then do a manual API smoke test on the emulator: Check the Vaultwarden fixture, create it, edit an env value (`updating: false`), delete it.
- [ ] **Step 5: Commit**: `Compose modules: pinning and API`.

### Task 10: Following floating tags

**Files:**
- Modify: `app/src/main/java/dev/homedroid/AppUpdatesCore.kt`, `AppUpdates.kt`, `ComposeAppsCore.kt`, `ServerService.kt` (update action)
- Test: `AppUpdatesCoreTest.kt`, `ComposeAppsCoreTest.kt`

**Interfaces:**
- Consumes: `UpdateSpec.follow` (Task 7), `Oci.resolve`, `pinnedRef` (Task 9).
- Produces:

```kotlin
// AppUpdatesCore:
fun checkFollow(pinned: Map<String, String>, resolved: Map<String, String?>, nowSec: Long = 0L): UpdateInfo
// ComposeAppsCore:
fun repin(app: ComposeApp, newPins: Map<String, Pin>, imagePorts: Map<String, List<Int>>, size: String): ComposeApp
// AppUpdates:
fun availablePins(appId: String): Map<String, String>    // written ref -> new pinned ref; empty when none
```

- `checkFollow` returns `outdated` when any resolved value differs from its pin, `current` when all are equal, and `unknown` when any is null.
- `statusFor` keeps the offline `oci` result whenever it is not `current`. Otherwise it returns the cached online result for apps with a non-empty `follow`, so `current` always rests on both checks.
- `maybeCheckAsync` includes apps with a non-empty `follow` and resolves each followed reference in the background.
- `ACTION_UPDATE` on an app with `availablePins` (data-driven, no id check), inside the job:
  1. Inspect the new digests and call `repin`.
  2. Run `assignPorts` with the stored assignments, so only new guest ports get real ports. A refusal fails the job with the English message.
  3. Save, reload the `AppDef`, and run the normal install.

- [ ] **Step 1: Write the tests:** `checkFollow` (all three outcomes); `repin` (pins and `imagePorts` replaced, `ports` untouched, other fields equal).
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS** (full `testDebugUnitTest`).
- [ ] **Step 5: Commit**: `Compose modules: follow floating tags in update checks`.

### Task 11: tailscaled refuses internal ports

**Files:**
- Modify: `native/patches/tailscale-local-port-map.patch`, `app/src/main/java/dev/homedroid/Tailscale.kt`

**Interfaces:**
- Consumes: `ComposeCore.INTERNAL_RANGE` (Task 6).
- Produces: tailscaled env `TS_LOCAL_PORT_DENY` = `"20000-20999"`, built from `INTERNAL_RANGE`.

- [ ] **Step 1: Check for Go.** If `go version` fails, stop and report BLOCKED: the owner decides whether to install Go.
- [ ] **Step 2: Extend the patch.** Parse `TS_LOCAL_PORT_DENY` (comma-separated ports and `a-b` ranges). Tailnet TCP and UDP flows forwarded to loopback on a denied port are refused before dialing. Add a Go test file to the patch: `TestLocalPortDeny` covers parsing, ranges, malformed entries and the refusal decision.
- [ ] **Step 3: Run** `go test ./wgengine/netstack -run TestLocalPortDeny` in the patched source tree prepared by `native/build.sh`. Expect PASS.
- [ ] **Step 4: Set the env value in `Tailscale.spec()`**, next to `TS_LOCAL_PORT_MAP`.
- [ ] **Step 5: Build** `native/build.sh arm64-v8a` (tailscaled only, if the script allows). The tailnet check (a denied port refused, a published port reachable) needs the owner's tailnet: list it in the final report as an owner check.
- [ ] **Step 6: Commit**: `tailscaled: refuse tailnet connections to internal compose ports`.

### Task 12: Dashboard Compose tab

**Files:**
- Modify: `app/src/main/assets/dashboard.html`, `tests/dashboard-mock/server.cjs`, `tests/dashboard-mock/fixtures.cjs`, `tests/dashboard-mock.test.cjs`
- Create: `tests/compose-modules.test.cjs`

**Interfaces:**
- Consumes: the API and report shape (Task 9); `ComposeCore.CODES` (Tasks 5, 6, 9).

What changes:
- **Add image dialog:** gets `Image` / `Compose` tabs; the Image flow is unchanged.
- **Compose tab:**
  - textareas for `compose.yaml` and `.env`, plus one per extra name in the last report's `files`;
  - **Check**: report grouped per service with ✗/⚠/ⓘ, `line N`, and the "adapted for Android" mark;
  - name field, Open-button select over published ports (`<guest> · <service>`, showing the real port), total size, trust sentence and network warning;
  - **Add and install** is disabled while any line is `refuse` and posts the create body with the reported `pins`.
- **Card:** a compose card shows the Custom badge and "compose · N services" (plural form via `Intl.PluralRules(locale).select(n)`; `ar` has every category). **Edit** loads `GET`, opens the Compose tab, and runs Check with `id` before Save.
- **Catalogue:** new keys go in `customModuleCopy`, including `composeCodes[code]` templates with `{wanted}`, `{real}`, `{owner}`, `{key}`, `{path}`, `{to}`, `{file}`, `{name}`, `{port}`, `{platform}`, and the owner code `low`. An unknown code renders as the code with its params.
- **Mock:** handles the four calls with an Immich-like fixture report (one `port_replaced`, one `localtime_skipped`, one `build_only` variant fixture for the disabled state).

- [ ] **Step 1: Write the tests** in `tests/compose-modules.test.cjs` (slicing like `tests/custom-modules.test.cjs`):
  - tabs render and switch;
  - Check renders every line level with its translated text and line number;
  - a `refuse` line disables Add;
  - Add posts `{kind: "compose", name, compose, files, pins, uiPort}`;
  - Edit fetches and posts to `/api/modules/custom/<id>`;
  - card plural text for 1, 2 and 4 services in each locale;
  - `codesParity`: read `ComposeCore.kt`, collect the `CODES` set, and assert every code has an entry in `en`, `pt-BR` and `ar`, with identical key sets across locales.
  - Mock tests in `tests/dashboard-mock.test.cjs` cover the four calls.
- [ ] **Step 2: Run** `node --test tests/compose-modules.test.cjs tests/dashboard-mock.test.cjs`, expect FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `node --test tests/*.test.cjs`, expect PASS apart from the 16 known baseline failures.
- [ ] **Step 5: Commit**: `Compose modules: dashboard Compose tab`.

### Task 13: Docs and acceptance run

**Files:**
- Create: `docs/guides/compose-modules.md`
- Modify: `docs/guides/custom-images.md`, `README.md`, `site/index.html`, `site/pt-br/index.html`, `docs/i18n.md`, the spec ("To verify first", check 4)

**Interfaces:**
- Consumes: the finished feature.

- [ ] **Step 1: Write the guide.** It covers what works as-is, what is adapted, what is refused or ignored and why, `{{secret}}` in `.env`, `expose:` for undeclared ports, replaced ports, the network and tailnet behaviour, and Files.
- [ ] **Step 2: Update the other docs.** `custom-images.md`: Uptime Kuma no longer needs a command override. README and both site pages, English and PT-BR, carry the same claims. `docs/i18n.md` coverage gets the new dashboard copy.
- [ ] **Step 3: Run the acceptance check on the emulator** with the real upstream files fetched at run time (not committed): Immich's published `docker-compose.yml` and `example.env`; Gitea with Postgres; Vaultwarden; Uptime Kuma. For each one:
  - check, install, and open the UI;
  - restart the module and confirm the data persists;
  - confirm sibling modules keep their PIDs;
  - edit an env value and confirm no pull;
  - delete it.

  Record the results as a dated note under check 4.
- [ ] **Step 4: Run the full verification** (Node and Gradle commands from Global Constraints).
- [ ] **Step 5: Commit**: `Compose modules: guide, docs and acceptance notes`.
