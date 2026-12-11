package dev.homedroid

// Compose project model: a compose file and its env files become typed services in start order,
// plus the report lines the dashboard shows (refuse blocks the install, warn and info do not).
// Runs after YamlCore (parsing) and ComposeEnvCore (interpolation). No Android imports.

object ComposeCore {
    const val LEVEL_REFUSE = "refuse"
    const val LEVEL_WARN = "warn"
    const val LEVEL_INFO = "info"

    const val MAX_SERVICES = 8
    const val MAX_PORT_RANGE = 16
    private const val MAX_NAME = 63

    /**
     * Every report code. Kept as one literal of string constants: the dashboard test reads it from
     * this file to check that each code has text in every locale.
     */
    val CODES: Set<String> = setOf(
        "yaml_alias", "yaml_complex_key", "yaml_dup_key", "yaml_indent", "yaml_multidoc", "yaml_syntax",
        "yaml_tab", "yaml_tag", "yaml_too_big", "yaml_too_deep", "yaml_too_many_nodes", "yaml_unterminated",
        "var_required", "var_syntax", "env_syntax",
        "env_file_missing", "no_services", "too_many_services", "build_only", "docker_socket",
        "platform_mismatch", "one_shot", "extends", "include", "depends_cycle", "depends_unknown",
        "name_bad", "name_clash", "image_bad", "command_bad", "port_bad", "port_range_big", "port_twice",
        "volume_bad", "volume_undeclared", "volumes_from", "secret_source",
        "build_ignored", "privileged", "cap_add", "devices", "sysctls", "security_opt", "network_none",
        "host_path_rerooted", "system_path_skipped", "replicas",
        "ignored_key", "localtime_skipped", "tmpfs_skipped", "readonly_ignored", "profile_skipped", "var_unset",
    )

    /** One report line. [line] is a compose line, or an env file line when params has `file`. */
    data class Line(
        val level: String, val code: String, val line: Int, val service: String?,
        val params: Map<String, String> = emptyMap(),
    )

    /** A published port: [guest] is the container port, [wanted] the host port as written (null: any). */
    data class Port(val guest: Int, val wanted: Int?, val loopback: Boolean, val published: Boolean, val line: Int)

    /** [host] is `@data/files[/<path>]` or `@data/volumes/<name>`; [guest] a normalized absolute path. */
    data class Bind(val host: String, val guest: String)

    data class Service(
        val name: String, val original: String, val image: String,
        val entrypoint: List<String>?, val command: List<String>?, val workdir: String?,
        val env: Map<String, String>, val binds: List<Bind>, val ports: List<Port>, val expose: List<Int>, val line: Int,
    )

    /**
     * [services] in start order. [aliases]: every name that must resolve to the module itself.
     * [extraHosts]: `extra_hosts` entries, `host-gateway` already replaced by 127.0.0.1.
     * [envFiles]: `.env` first, then every env_file the compose names (as first written).
     */
    class Project(
        val name: String?, val services: List<Service>, val aliases: Set<String>,
        val extraHosts: List<Pair<String, String>>, val lines: List<Line>, val envFiles: List<String>,
    )

    val Project.ok: Boolean get() = lines.none { it.level == LEVEL_REFUSE }

    /**
     * Reads [compose] with the env files in [files] (keyed by name as written; `./x` and `x` are
     * the same file). [arch] is `Oci.archFor` output, or "" to skip the platform check. Never
     * throws: every problem is a line.
     */
    fun project(compose: String, files: Map<String, String>, arch: String): Project = Reader(files, arch).read(compose)

    /** The reference to pull: the tag is dropped when a digest is present, `:latest` added when neither. */
    fun pullRef(image: String): String {
        val at = image.indexOf('@')
        if (at >= 0) {
            val name = image.substring(0, at)
            val colon = name.lastIndexOf(':')
            return (if (colon > name.lastIndexOf('/')) name.substring(0, colon) else name) + image.substring(at)
        }
        return if (image.lastIndexOf(':') > image.lastIndexOf('/')) image else "$image:latest"
    }

    /** True when the reference has no digest, so a newer image behind its tag is followed. */
    fun followed(image: String): Boolean = '@' !in image

    // ---- helpers ----

    private val NAME = Regex("[A-Za-z0-9._-]{1,253}")
    private val VOLUME_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")
    private val TAG = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
    private val IP = Regex("[0-9A-Fa-f.:]+")
    private val DRIVE = Regex("^[A-Za-z]:[\\\\/]")
    private val NOT_NAME_CHARS = Regex("[^a-z0-9]+")
    private val PROTOCOLS = setOf("tcp", "udp", "sctp")
    private val TRUE = setOf("true", "yes", "on", "1")
    private val FALSE = setOf("false", "no", "off", "0")
    private val TIME_FILES = setOf("/etc/localtime", "/etc/timezone")
    private val SYSTEM_DIRS = listOf("/proc", "/sys", "/dev")

    private fun normalizeName(name: String) = name.lowercase().replace(NOT_NAME_CHARS, "-").trim('-')
    private fun scalar(v: YNode?): String? = (v as? YScalar)?.takeIf { !it.isNull }?.value
    private fun isNull(v: YNode?) = v == null || (v is YScalar && v.isNull)
    private fun truthy(v: YNode?) = scalar(v)?.lowercase()?.let { it in TRUE } == true
    private fun falsy(v: YNode?) = scalar(v)?.lowercase()?.let { it in FALSE } == true
    private fun hasItems(v: YNode?) = when (v) {
        is YList -> v.items.isNotEmpty()
        is YMap -> v.entries.isNotEmpty()
        is YScalar -> !v.isNull && v.value.isNotEmpty()
        null -> false
    }
    private fun fileKey(name: String): String {
        var s = name.trim()
        while (s.startsWith("./")) s = s.substring(2)
        return s
    }
    private fun baseName(path: String) = path.trimEnd('/').substringAfterLast('/')

    /** Path segments with `.` and empty ones dropped and `..` applied, never above the start. */
    private fun segments(path: String): List<String> {
        val out = ArrayList<String>()
        for (c in path.split('/')) when (c) {
            "", "." -> {}
            ".." -> if (out.isNotEmpty()) out.removeAt(out.lastIndex)
            else -> out += c
        }
        return out
    }

    private fun validImage(image: String): Boolean {
        val name = image.substringBefore('@')
        val colon = name.lastIndexOf(':')
        if (colon > name.lastIndexOf('/') && !TAG.matches(name.substring(colon + 1))) return false
        return try {
            CustomAppsCore.checkRef(pullRef(image))
            true
        } catch (e: CustomAppsCore.Invalid) {
            e.code == "ref_floating"
        }
    }

    private fun archOf(cpu: String) = when (cpu) {
        "arm64", "aarch64" -> "arm64"
        "amd64", "x86_64", "x86-64" -> "amd64"
        "arm", "armhf", "armel", "armv7", "armv7l", "armv6", "armv6l" -> "arm"
        else -> cpu
    }

    /** A refusal raised inside a parsing helper; caught where the line and service are known. */
    private class Bad(val code: String, val params: Map<String, String> = emptyMap()) : Exception(code)

    private fun bad(code: String, params: Map<String, String> = emptyMap()): Nothing = throw Bad(code, params)

    private class Dep(val name: String, val line: Int, val conditionLine: Int, val oneShot: Boolean, val required: Boolean)
    private class Draft(val service: Service, val deps: List<Dep>, val dependsLine: Int)
    private class HostPath(val files: String, val rerooted: Boolean)

    // ---- reader ----

    private class Reader(files: Map<String, String>, private val arch: String) {
        private val files = HashMap<String, String>().also { m -> files.forEach { (k, v) -> m[fileKey(k)] = v } }
        private val lines = ArrayList<Line>()
        private val envFiles = arrayListOf(".env")
        private val envFileKeys = hashSetOf(".env")
        private val parsedEnv = HashMap<String, Map<String, String>>()
        private var vars: Map<String, String> = emptyMap()
        private val aliases = LinkedHashSet<String>()
        private val extraHosts = ArrayList<Pair<String, String>>()
        private var volumeNames: Set<String> = emptySet()
        private var secrets: YMap? = null
        private var configs: YMap? = null
        private val publishedBy = HashMap<Int, Pair<String, Port>>()   // guest port → service, port
        private val wantedBy = HashMap<Int, Int>()                      // host port → guest port

        private fun add(level: String, code: String, line: Int, service: String?, params: Map<String, String>) {
            lines += Line(level, code, line, service, params)
        }
        private fun refuse(code: String, line: Int, service: String?, params: Map<String, String> = emptyMap()) =
            add(LEVEL_REFUSE, code, line, service, params)
        private fun warn(code: String, line: Int, service: String?, params: Map<String, String> = emptyMap()) =
            add(LEVEL_WARN, code, line, service, params)
        private fun info(code: String, line: Int, service: String?, params: Map<String, String> = emptyMap()) =
            add(LEVEL_INFO, code, line, service, params)

        private fun result(name: String?, services: List<Service>) =
            Project(name, services, aliases, extraHosts.distinct(), lines.distinct(), envFiles)

        fun read(compose: String): Project {
            files[".env"]?.let { text ->
                try {
                    vars = ComposeEnvCore.parseEnvFile(text)
                } catch (e: ComposeEnvCore.Error) {
                    refuse(e.code, e.line, null, mapOf("file" to ".env"))
                    return result(null, emptyList())
                }
                parsedEnv[".env"] = vars
            }
            val root = try {
                ComposeEnvCore.interpolateTree(YamlCore.parse(compose), vars) { name, line ->
                    info("var_unset", line, null, mapOf("name" to name))
                }
            } catch (e: YamlCore.Error) {
                refuse(e.code, e.line, null)
                return result(null, emptyList())
            } catch (e: ComposeEnvCore.Error) {
                val params = LinkedHashMap<String, String>()
                if (e.variable.isNotEmpty()) params["name"] = e.variable
                params["message"] = e.message
                refuse(e.code, e.line, null, params)
                return result(null, emptyList())
            }
            if (root !is YMap) {
                refuse("no_services", root.line, null)
                return result(null, emptyList())
            }

            var projectName: String? = null
            var servicesEntry: YEntry? = null
            for ((key, e) in root.entries) when (key) {
                "name" -> {
                    if (!isNull(e.value) && scalar(e.value) == null) refuse("name_bad", e.keyLine, null)
                    projectName = scalar(e.value)?.trim()?.ifEmpty { null }
                }
                "services" -> servicesEntry = e
                "volumes" -> volumeNames = (e.value as? YMap)?.entries?.keys.orEmpty()
                "networks" -> {}
                "secrets" -> secrets = e.value as? YMap
                "configs" -> configs = e.value as? YMap
                "include" -> refuse("include", e.keyLine, null)
                else -> info("ignored_key", e.keyLine, null, mapOf("key" to key))
            }
            val defs = servicesEntry?.value as? YMap
            if (servicesEntry == null || defs == null || defs.entries.isEmpty()) {
                refuse("no_services", servicesEntry?.keyLine ?: root.line, null)
                return result(projectName, emptyList())
            }

            val kept = ArrayList<Triple<String, String, YEntry>>()   // original, normalized, entry
            val byName = HashMap<String, String>()                     // normalized → original
            for ((original, e) in defs.entries) {
                val name = normalizeName(original)
                val profiles = (e.value as? YMap)?.entries?.get("profiles")
                if (profiles != null && hasItems(profiles.value)) {
                    info("profile_skipped", profiles.keyLine, name.ifEmpty { original })
                    continue
                }
                if (!NAME.matches(original) || name.isEmpty() || name.length > MAX_NAME) {
                    refuse("name_bad", e.keyLine, original)
                    continue
                }
                val first = byName[name]
                if (first != null) {
                    refuse("name_clash", e.keyLine, name, mapOf("name" to first))
                    continue
                }
                byName[name] = original
                kept += Triple(original, name, e)
            }
            if (kept.isEmpty()) refuse("no_services", servicesEntry.keyLine, null)
            if (kept.size > MAX_SERVICES) refuse("too_many_services", servicesEntry.keyLine, null)
            val drafts = kept.map { (original, name, e) -> readService(original, name, e) }
            return result(projectName, startOrder(drafts))
        }

        // ---- one service ----

        private fun readService(original: String, name: String, entry: YEntry): Draft {
            aliases += original
            var hasImage = false
            var image: String? = null
            var imageLine = entry.keyLine
            var buildLine = 0
            var entrypoint: List<String>? = null
            var command: List<String>? = null
            var workdir: String? = null
            var envFileNode: YNode? = null
            var envNode: YNode? = null
            var deps: List<Dep> = emptyList()
            var dependsLine = entry.keyLine
            val binds = ArrayList<Bind>()
            val ports = ArrayList<Port>()
            val expose = ArrayList<Int>()
            for ((key, e) in (entry.value as? YMap)?.entries.orEmpty()) {
                val v = e.value
                when (key) {
                    "image" -> { hasImage = true; image = scalar(v); imageLine = e.keyLine }
                    "build" -> buildLine = e.keyLine
                    "platform" -> checkPlatform(v, name)
                    "entrypoint" -> entrypoint = argv(v, name)
                    "command" -> command = argv(v, name)
                    "working_dir" -> workdir = scalar(v)
                    "environment" -> envNode = v
                    "env_file" -> envFileNode = v
                    "volumes" -> readVolumes(v, name, binds)
                    "ports" -> readPorts(v, name, ports)
                    "expose" -> readExpose(v, name, expose)
                    "depends_on" -> { deps = readDepends(v); dependsLine = e.keyLine }
                    "container_name" -> {
                        alias(scalar(v), v.line, name)
                        info("ignored_key", e.keyLine, name, mapOf("key" to key))
                    }
                    "hostname" -> alias(scalar(v), v.line, name)
                    "links" -> (v as? YList)?.items?.forEach { item ->
                        scalar(item)?.split(':')?.forEach { part -> alias(part, item.line, name) }
                    }
                    "networks" -> (v as? YMap)?.entries?.values?.forEach { net ->
                        ((net.value as? YMap)?.entries?.get("aliases")?.value as? YList)?.items?.forEach {
                            alias(scalar(it), it.line, name)
                        }
                    }
                    "network_mode" -> if (scalar(v) == "none") warn("network_none", e.keyLine, name)
                    "extra_hosts" -> readExtraHosts(v, name)
                    "secrets" -> readSecrets(v, false, name, binds)
                    "configs" -> readSecrets(v, true, name, binds)
                    "extends" -> refuse("extends", e.keyLine, name)
                    "volumes_from" -> refuse("volumes_from", e.keyLine, name)
                    "privileged" -> if (truthy(v)) warn("privileged", e.keyLine, name)
                    "cap_add", "devices", "sysctls", "security_opt" -> if (hasItems(v)) warn(key, e.keyLine, name)
                    "deploy" -> {
                        info("ignored_key", e.keyLine, name, mapOf("key" to key))
                        val replicas = (v as? YMap)?.entries?.get("replicas")
                        if (replicas != null && (scalar(replicas.value)?.toIntOrNull() ?: 1) > 1) {
                            warn("replicas", replicas.keyLine, name)
                        }
                    }
                    "scale" -> if ((scalar(v)?.toIntOrNull() ?: 1) > 1) warn("replicas", e.keyLine, name)
                    "tmpfs" -> if (hasItems(v)) info("tmpfs_skipped", e.keyLine, name)
                    "read_only" -> if (truthy(v)) info("readonly_ignored", e.keyLine, name)
                    "pull_policy" ->
                        if (scalar(v) == "build") refuse("build_only", e.keyLine, name)
                        else info("ignored_key", e.keyLine, name, mapOf("key" to key))
                    "profiles" -> {}
                    else -> info("ignored_key", e.keyLine, name, mapOf("key" to key))
                }
            }
            val img = image
            when {
                !hasImage && buildLine > 0 -> refuse("build_only", buildLine, name)
                !hasImage -> refuse("image_bad", entry.keyLine, name)
                img.isNullOrEmpty() || !validImage(img) -> refuse("image_bad", imageLine, name)
                buildLine > 0 -> warn("build_ignored", buildLine, name)
            }
            val env = LinkedHashMap<String, String>()
            envFileNode?.let { readEnvFiles(it, name, env) }
            envNode?.let { readEnvironment(it, name, env) }
            val service = Service(name, original, img.orEmpty(), entrypoint, command, workdir, env, binds, ports,
                expose.distinct(), entry.keyLine)
            return Draft(service, deps, dependsLine)
        }

        private fun checkPlatform(v: YNode, service: String) {
            val platform = scalar(v) ?: return
            if (arch.isEmpty()) return
            val parts = platform.lowercase().split('/')
            val os = if (parts.size >= 2) parts[0] else "linux"
            val cpu = if (parts.size >= 2) parts[1] else parts[0]
            if (os != "linux" || archOf(cpu) != arch) {
                refuse("platform_mismatch", v.line, service, mapOf("platform" to platform))
            }
        }

        private fun argv(v: YNode, service: String): List<String>? = when (v) {
            is YScalar ->
                if (v.isNull) null
                else try {
                    CustomAppsCore.splitCommand(v.value)
                } catch (e: CustomAppsCore.Invalid) {
                    refuse("command_bad", v.line, service); null
                }
            is YList ->
                if (v.items.all { it is YScalar && !it.isNull }) v.items.map { (it as YScalar).value }
                else { refuse("command_bad", v.line, service); null }
            is YMap -> { refuse("command_bad", v.line, service); null }
        }

        private fun alias(value: String?, line: Int, service: String) {
            if (value == null) return
            if (NAME.matches(value)) aliases += value else refuse("name_bad", line, service)
        }

        private fun readExtraHosts(v: YNode, service: String) {
            val entries = ArrayList<Triple<String, String, Int>>()
            when (v) {
                is YList -> for (item in v.items) {
                    val s = scalar(item)
                    val cut = s?.let { if ('=' in it) it.indexOf('=') else it.indexOf(':') } ?: -1
                    if (s == null || cut <= 0) refuse("name_bad", item.line, service)
                    else entries += Triple(s.substring(0, cut), s.substring(cut + 1), item.line)
                }
                is YMap -> for ((host, e) in v.entries) entries += Triple(host, scalar(e.value).orEmpty(), e.keyLine)
                is YScalar -> if (!v.isNull) refuse("name_bad", v.line, service)
            }
            for ((host, raw, line) in entries) {
                val ip = raw.trim().removePrefix("[").removeSuffix("]").let { if (it == "host-gateway") "127.0.0.1" else it }
                if (NAME.matches(host) && IP.matches(ip)) extraHosts += host to ip else refuse("name_bad", line, service)
            }
        }

        // ---- environment ----

        private fun readEnvFiles(v: YNode, service: String, env: MutableMap<String, String>) {
            val refs = ArrayList<Triple<String, Boolean, Int>>()   // name as written, required, line
            fun ref(n: YNode) {
                val path = if (n is YMap) scalar(n.entries["path"]?.value) else scalar(n)
                if (path.isNullOrEmpty()) refuse("env_syntax", n.line, service)
                else refs += Triple(path, !(n is YMap && falsy(n.entries["required"]?.value)), n.line)
            }
            if (v is YList) v.items.forEach(::ref) else if (!isNull(v)) ref(v)
            for ((path, required, line) in refs) {
                val key = fileKey(path)
                if (envFileKeys.add(key)) envFiles += path
                val text = files[key]
                if (text == null) {
                    if (required) refuse("env_file_missing", line, service, mapOf("file" to path))
                    continue
                }
                val values = parsedEnv[key] ?: try {
                    ComposeEnvCore.parseEnvFile(text).also { parsedEnv[key] = it }
                } catch (e: ComposeEnvCore.Error) {
                    refuse(e.code, e.line, service, mapOf("file" to path)); continue
                }
                env.putAll(values)
            }
        }

        /** `environment` wins over env_file values; a bare KEY takes its value from .env, if any. */
        private fun readEnvironment(v: YNode, service: String, env: MutableMap<String, String>) {
            fun put(key: String, value: String?, line: Int) {
                if (key.isEmpty() || key.any { it == '=' || it.isWhitespace() || it.isISOControl() }) {
                    refuse("env_syntax", line, service); return
                }
                env[key] = value ?: vars[key] ?: return
            }
            when (v) {
                is YMap -> for ((key, e) in v.entries) {
                    val value = e.value
                    if (value is YScalar) put(key, if (value.isNull) null else value.value, e.keyLine)
                    else refuse("env_syntax", e.keyLine, service)
                }
                is YList -> for (item in v.items) {
                    val s = scalar(item)
                    if (s == null) { refuse("env_syntax", item.line, service); continue }
                    val eq = s.indexOf('=')
                    if (eq < 0) put(s, null, item.line) else put(s.substring(0, eq), s.substring(eq + 1), item.line)
                }
                is YScalar -> if (!v.isNull) refuse("env_syntax", v.line, service)
            }
        }

        // ---- volumes, secrets and configs ----

        private fun readVolumes(v: YNode, service: String, binds: MutableList<Bind>) {
            if (v !is YList) {
                if (!isNull(v)) refuse("volume_bad", v.line, service)
                return
            }
            for (item in v.items) try {
                when (item) {
                    is YScalar -> shortVolume(if (item.isNull) "" else item.value, item.line, service, binds)
                    is YMap -> longVolume(item, service, binds)
                    is YList -> bad("volume_bad")
                }
            } catch (b: Bad) {
                refuse(b.code, item.line, service, b.params)
            }
        }

        private fun shortVolume(spec: String, line: Int, service: String, binds: MutableList<Bind>) {
            if (DRIVE.containsMatchIn(spec)) bad("volume_bad")
            val parts = spec.split(':')
            if (parts.size > 3) bad("volume_bad")
            if (parts.size == 1) {
                guest(parts[0])   // anonymous volume: the image's own folder stays in place
                return
            }
            val source = parts[0]
            if (source.isEmpty()) bad("volume_bad")
            val readOnly = parts.getOrNull(2)?.split(',')?.any { it == "ro" || it == "readonly" } == true
            mount(source, source[0] in "./~", parts[1], readOnly, line, service, binds)
        }

        private fun longVolume(m: YMap, service: String, binds: MutableList<Bind>) {
            val type = scalar(m.entries["type"]?.value)
            val source = scalar(m.entries["source"]?.value)?.ifEmpty { null }
            val target = scalar(m.entries["target"]?.value) ?: bad("volume_bad")
            val readOnly = truthy(m.entries["read_only"]?.value)
            when (type) {
                "tmpfs" -> info("tmpfs_skipped", m.line, service)
                "bind" -> mount(source ?: bad("volume_bad"), true, target, readOnly, m.line, service, binds)
                "volume", null ->
                    if (source == null) guest(target)
                    else mount(source, type == null && source[0] in "./~", target, readOnly, m.line, service, binds)
                else -> bad("volume_bad")
            }
        }

        private fun mount(
            source: String, isPath: Boolean, target: String, readOnly: Boolean, line: Int, service: String,
            binds: MutableList<Bind>,
        ) {
            val guest = guest(target)
            if (baseName(guest) == "docker.sock" || (isPath && baseName(source) == "docker.sock")) bad("docker_socket")
            val host = if (isPath) {
                if (DRIVE.containsMatchIn(source)) bad("volume_bad")
                if (source.startsWith("/")) {
                    val abs = "/" + segments(source).joinToString("/")
                    if (abs in TIME_FILES) {
                        info("localtime_skipped", line, service); return
                    }
                    if (SYSTEM_DIRS.any { abs == it || abs.startsWith("$it/") }) {
                        warn("system_path_skipped", line, service, mapOf("path" to source)); return
                    }
                }
                val h = hostPath(source)
                if (h.rerooted) warn("host_path_rerooted", line, service, mapOf("path" to source, "to" to h.files))
                "@data/" + h.files
            } else {
                if (!VOLUME_NAME.matches(source)) bad("volume_bad")
                if (source !in volumeNames) bad("volume_undeclared", mapOf("name" to source))
                "@data/volumes/$source"
            }
            binds += Bind(host, guest)
            if (readOnly) info("readonly_ignored", line, service)
        }

        /** A normalized absolute container path, never `/` itself. */
        private fun guest(target: String): String {
            if (!target.startsWith("/") || target.any { it == ':' || it.isISOControl() }) bad("volume_bad")
            val parts = segments(target)
            if (parts.isEmpty()) bad("volume_bad")
            return "/" + parts.joinToString("/")
        }

        /**
         * Where a host path lands under the module's `files` folder. Relative paths stay where they
         * are; `~`, absolute paths and `..` above the project folder are re-rooted under `files/`.
         */
        private fun hostPath(source: String): HostPath {
            var rest = source
            val parts = ArrayList<String>()
            var rerooted = false
            if (rest.startsWith("~")) {
                rerooted = true; parts += "home"; rest = rest.substring(1)
            } else if (rest.startsWith("/")) {
                rerooted = true
            }
            val base = parts.size
            for (c in rest.split('/')) when (c) {
                "", "." -> {}
                ".." -> if (parts.size > base) parts.removeAt(parts.lastIndex) else rerooted = true
                else -> {
                    if (c.any { it == ':' || it.isISOControl() }) bad("volume_bad")
                    parts += c
                }
            }
            return HostPath(if (parts.isEmpty()) "files" else "files/" + parts.joinToString("/"), rerooted)
        }

        /** Service `secrets:`/`configs:` entries; only top-level definitions with `file:` can be bound. */
        private fun readSecrets(v: YNode, isConfig: Boolean, service: String, binds: MutableList<Bind>) {
            if (v !is YList) {
                if (!isNull(v)) refuse("secret_source", v.line, service, mapOf("name" to ""))
                return
            }
            val defs = if (isConfig) configs else secrets
            for (item in v.items) try {
                val name = (if (item is YMap) scalar(item.entries["source"]?.value) else scalar(item))
                    ?: bad("secret_source", mapOf("name" to ""))
                val target = if (item is YMap) scalar(item.entries["target"]?.value) else null
                val def = (defs?.entries?.get(name)?.value as? YMap)?.entries
                val file = scalar(def?.get("file")?.value)?.ifEmpty { null } ?: bad("secret_source", mapOf("name" to name))
                val path = when {
                    target != null && target.startsWith("/") -> target
                    isConfig -> "/" + (target ?: name)
                    else -> "/run/secrets/" + (target ?: name)
                }
                val guest = guest(path)
                val h = hostPath(file)
                if (h.rerooted) warn("host_path_rerooted", item.line, service, mapOf("path" to file, "to" to h.files))
                binds += Bind("@data/" + h.files, guest)
            } catch (b: Bad) {
                refuse(b.code, item.line, service, b.params)
            }
        }

        // ---- ports ----

        private fun readPorts(v: YNode, service: String, out: MutableList<Port>) {
            if (v !is YList) {
                if (!isNull(v)) refuse("port_bad", v.line, service)
                return
            }
            for (item in v.items) try {
                val parsed = when (item) {
                    is YScalar -> shortPort(if (item.isNull) "" else item.value, item.line)
                    is YMap -> longPort(item)
                    is YList -> bad("port_bad")
                }
                for (p in parsed) addPort(p, service, out)
            } catch (b: Bad) {
                refuse(b.code, item.line, service, b.params)
            }
        }

        /** One guest port maps to one real port per module, and a host port is published once. */
        private fun addPort(p: Port, service: String, out: MutableList<Port>) {
            val prev = publishedBy[p.guest]
            if (prev != null) {
                if (prev.first == service && prev.second.wanted == p.wanted && prev.second.loopback == p.loopback) return
                bad("port_twice", mapOf("port" to p.guest.toString()))
            }
            val wanted = p.wanted
            if (wanted != null && wantedBy[wanted]?.let { it != p.guest } == true) {
                bad("port_twice", mapOf("port" to wanted.toString()))
            }
            publishedBy[p.guest] = service to p
            if (wanted != null) wantedBy[wanted] = p.guest
            out += p
        }

        /** `[ip:][host[-range]:]container[-range][/protocol]`, the IP optionally in brackets. */
        private fun shortPort(raw: String, line: Int): List<Port> {
            var s = protocol(raw.trim())
            var ip: String? = null
            if (s.startsWith("[")) {
                val end = s.indexOf(']')
                if (end < 0 || s.getOrNull(end + 1) != ':') bad("port_bad")
                ip = s.substring(1, end)
                s = s.substring(end + 2)
            }
            val parts = s.split(':')
            return when {
                ip != null && parts.size == 2 -> publish(parts[1], parts[0], ip, line)
                ip == null && parts.size == 1 -> publish(parts[0], null, null, line)
                ip == null && parts.size == 2 -> publish(parts[1], parts[0], null, line)
                ip == null && parts.size == 3 -> publish(parts[2], parts[1], parts[0], line)
                else -> bad("port_bad")
            }
        }

        private fun longPort(m: YMap): List<Port> {
            val target = scalar(m.entries["target"]?.value) ?: bad("port_bad")
            scalar(m.entries["protocol"]?.value)?.let { if (it.lowercase() !in PROTOCOLS) bad("port_bad") }
            return publish(target, scalar(m.entries["published"]?.value), scalar(m.entries["host_ip"]?.value), m.line)
        }

        private fun protocol(s: String): String {
            val slash = s.indexOf('/')
            if (slash < 0) return s
            if (s.substring(slash + 1).lowercase() !in PROTOCOLS) bad("port_bad")
            return s.substring(0, slash)
        }

        private fun publish(container: String, host: String?, ip: String?, line: Int): List<Port> {
            val c = range(container)
            val h = if (host.isNullOrEmpty()) null else range(host)
            val sizes = h?.let { it.last - it.first == c.last - c.first } ?: false
            // A host range for one container port means "any of these": treated as any port.
            if (h != null && !sizes && c.first != c.last) bad("port_bad")
            val loopback = ip != null && (ip.startsWith("127.") || ip == "::1")
            return c.mapIndexed { i, guest -> Port(guest, if (sizes) h!!.first + i else null, loopback, true, line) }
        }

        private fun range(s: String): IntRange {
            val dash = s.indexOf('-')
            val first = portNumber(if (dash < 0) s else s.substring(0, dash))
            val last = if (dash < 0) first else portNumber(s.substring(dash + 1))
            if (last < first) bad("port_bad")
            if (last - first + 1 > MAX_PORT_RANGE) bad("port_range_big")
            return first..last
        }

        private fun portNumber(s: String): Int = s.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: bad("port_bad")

        private fun readExpose(v: YNode, service: String, out: MutableList<Int>) {
            if (v !is YList) {
                if (!isNull(v)) refuse("port_bad", v.line, service)
                return
            }
            for (item in v.items) try {
                out += range(protocol(scalar(item) ?: bad("port_bad")))
            } catch (b: Bad) {
                refuse(b.code, item.line, service, b.params)
            }
        }

        // ---- start order ----

        private fun readDepends(v: YNode): List<Dep> = when (v) {
            is YList -> v.items.mapNotNull { item -> scalar(item)?.let { Dep(it, item.line, item.line, false, true) } }
            is YMap -> v.entries.map { (target, e) ->
                val m = (e.value as? YMap)?.entries.orEmpty()
                val condition = m["condition"]
                Dep(target, e.keyLine, condition?.keyLine ?: e.keyLine,
                    scalar(condition?.value) == "service_completed_successfully", !falsy(m["required"]?.value))
            }
            is YScalar -> listOfNotNull(scalar(v)?.let { Dep(it, v.line, v.line, false, true) })
        }

        /** Kahn's sort over depends_on; among services that are ready, the earliest in the file goes first. */
        private fun startOrder(drafts: List<Draft>): List<Service> {
            val index = HashMap<String, Int>()
            drafts.forEachIndexed { i, d -> index[d.service.original] = i }
            val deps = drafts.map { d ->
                d.deps.mapNotNull { dep ->
                    val j = index[dep.name]
                    if (j == null) {
                        if (dep.required) refuse("depends_unknown", dep.line, d.service.name, mapOf("name" to dep.name))
                    } else if (dep.oneShot) {
                        refuse("one_shot", dep.conditionLine, drafts[j].service.name)
                    }
                    j
                }.toSet()
            }
            val n = drafts.size
            val done = BooleanArray(n)
            val order = ArrayList<Int>()
            while (true) {
                val next = (0 until n).firstOrNull { i -> !done[i] && deps[i].all { done[it] } } ?: break
                done[next] = true
                order += next
            }
            if (order.size < n) {
                // What is left waits on a cycle. Drop services nothing left depends on until only
                // the services on a cycle remain, and report those.
                val left = (0 until n).filter { !done[it] }.toMutableSet()
                while (true) {
                    val leaf = left.firstOrNull { i -> left.none { j -> i in deps[j] } } ?: break
                    left -= leaf
                }
                for (i in left.sorted()) refuse("depends_cycle", drafts[i].dependsLine, drafts[i].service.name)
                order += (0 until n).filter { !done[it] }
            }
            return order.map { drafts[it].service }
        }
    }
}
