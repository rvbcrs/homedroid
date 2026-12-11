# Compose modules: add a docker-compose project from the dashboard

Status: draft for the owner's review, 2026-12-11. Revised after a builder review the same day,
with the owner's answer on taken ports. Follows the custom image modules feature
(`2026-12-10-custom-image-modules-design.md`), which is built and merged.

## Intent

Custom image modules let a user add one container image as a module. Real self-hosted apps
rarely ship as one image: Immich, Gitea, Paperless and most others publish a
`docker-compose.yml` with the app, a database, a cache and sometimes workers, plus a `.env`
file with names, folders, ports and passwords.

The owner's words: what compose is meant for, "multiple images, but also the configuration of
names, folders, ports and so on". This feature lets any Homedroid user paste a project's
compose file (and its `.env`) into the dashboard and get one working module from it.

The owner chose that **upstream compose files should work as they are, as far as possible**.
Homedroid does the adapting: it pins floating tags, adjusts well-known database images for
Android, maps ports and service names, and, for each line it cannot honour, says which line and
why. The user should not have to rewrite a project's compose file to Homedroid's taste.

Homedroid stays an Android app for everyone, without root (owner, 2026-12-11). Docker itself is
not available on unrooted Android, so this feature translates compose into what Homedroid
already runs: processes in unpacked images under proot.

## Goals

- Paste `compose.yaml` and, optionally, `.env` (and any other `env_file` the compose names) in
  the dashboard, check it, review a per-service report, install. No APK change.
- A typical upstream file needs no edits: service-name hostnames, `${VAR:-default}` from `.env`,
  YAML anchors and merge keys, `host:container` ports, relative and named volumes all work.
- Two compose modules, or a compose module and a built-in module, can each have a database on
  its usual port (5432, 3306, 6379) without clashing.
- Every compose key Homedroid does not honour appears in the report, tied to its line, as
  ignored (with what that means) or refused (with why). Nothing is dropped silently.
- A compose module behaves like any other module: one card, supervisor, logs, update status,
  domains, Files, phone app list.
- The compose file stays the source of truth: editing the text (or pasting a newer upstream
  version) and saving is how the module changes and updates.
- Floating tags (`latest`, `release`, no tag) are accepted: pinned to a digest when checked, with
  an explicit check for newer.
- Images whose entrypoint drops privileges in a way proot cannot fake (Uptime Kuma's `setpriv`)
  start anyway. This also fixes single custom image modules.
- All new dashboard copy localized from the first change (English, PT-BR, Arabic).

## Non-goals (first version)

- `build:` (building images). A service with only `build:` is refused.
- Anything that needs Docker itself: the Docker socket, `docker` CLI inside a container.
- `include:`, `extends:`, several compose files merged (`docker-compose.override.yml`),
  `profiles` activation (services with a profile are skipped, as compose does by default).
- One-shot setup services (a service another one waits for with
  `condition: service_completed_successfully`). The supervisor restarts every process that
  exits.
- Healthchecks, restart policies, resource limits, replicas: ignored (reported).
- Devices, GPUs, capabilities, privileged mode, sysctls: ignored with a warning, never granted.
- Private registries (login). Anonymous pulls only, as today.
- NFS/CIFS volumes, `driver_opts` mounts.
- Moving data folders to another storage volume, moving the module to another phone, MCP
  exposure, a form in the Android app. Same as custom image modules.
- Changing built-in catalog entries.

## Anti-goals

- A broken or hand-edited compose definition must never stop other modules from loading.
- Never start a service the report marked refused, and never hide an ignored key.
- Nothing in a compose file can reach a host path outside the module's own data folder.
- Never report "Up to date" for an image that was not compared with its pinned digest
  (`AGENTS.md`).
- No per-app or per-project branches. Database adaptations are data keyed by image family, not
  code keyed by app.
- No YAML or other third-party library (`AGENTS.md`).

## Constraints

Found in the code as it is today:

- Custom modules live in `custom-apps.json`, are validated by `CustomAppsCore`, merged into
  `Apps.catalog` by `CustomCatalog` (cached per file mtime/length/generation), and already
  translate into multi-service `AppDef`s through `Apps.parse`. Entries a Homedroid version
  cannot parse are kept unchanged on save (`CustomAppsCore.save`), so an older version keeps a
  compose entry intact.
- A service runs as `proot -0 --link2symlink ... -r <rootfs> -w <workdir> ... /usr/bin/env -i
  K=V argv` (`Alpine.command`). proot's `-0` fakes root: `setuid`-style privilege drops such as
  `gosu` work (the Immich and Romm Postgres/MariaDB images use them), but `setpriv` with
  capability options fails (`setpriv: activate capabilities: Permission denied`, seen with
  Uptime Kuma on the test phone on 2026-12-11).
- argv is `(svc.run ?: image.entrypoint + image.cmd) + svc.args` and the workdir is the image's
  (`Services.kt`). There is no way yet to replace only the image's `Cmd` (compose `command`)
  or to set the workdir.
- Every process shares the phone's network: one loopback, one port space, no port mapping. An
  app listens on the port it chooses. Ports below 1024 cannot be bound by an app.
- The bundled proot (Termux fork 5.1.107.95, built by `native/build-proot.sh` with Homedroid's
  patches in `native/patches/`, in CI by `.github/workflows/build.yml`) has a `port_switch`
  extension (`-p`): on `bind` it shifts ports below 1024 by +2000; on `connect`/`sendto` to
  loopback it does the same. The threshold and offset are fixed, it prints to stdout on every
  bind, and it traps `sendto` and `recvfrom`, which on arm64 are what `send()` and `recv()` use:
  every socket read and write of a traced process would stop in the tracer.
- Image rootfs `/etc/hosts` is written by `Alpine.prepareRootfs` only when missing or empty
  (`127.0.0.1 localhost`).
- Service binds accept `@data/...`, `@storage`, `@helpers` and, for the built-in catalog only,
  any host path. Custom definitions only ever produce `@data/...`.
- The `oci` update driver is offline: it compares `.homedroid-image-meta.json`'s ref with the
  ref in the definition, per image key. Online checks exist for `apk` and `pypi`
  (`AppUpdates.maybeCheckAsync`, triggered explicitly or when due, never inside polled
  endpoints).
- `Oci.inspect` reads manifest and config within a 20 s deadline, on a request thread.
  `Oci.pull` resolves an index to this phone's architecture.
- Custom modules currently refuse ports below 1024 and every port in
  `CustomAppsCore.BUILTIN_INTERNAL_PORTS` (5432, 6379, 3306, ...), whether or not the built-in
  module that uses it is installed.
- Linux hands out outgoing (ephemeral) ports from 32768–60999; a listening port in that range
  can collide with an outgoing connection.
- tailscaled runs in userspace mode and forwards every tailnet connection to `127.0.0.1` on the
  same port (`Tailscale.kt`), so anything listening on loopback is reachable from the whole
  tailnet. Homedroid's patched tailscaled already has one hook in that path:
  `TS_LOCAL_PORT_MAP` (`native/patches/tailscale-local-port-map.patch`, used for DNS 53 → 1053).
- `Deploys.RESERVED_PORTS` (2019, 2283, 5432, 6379, 8022, 8080, 8081, 8090, 8091, 8096, 8123,
  8800, 8801) and the built-in UI ports (for example 3000 AdGuard Home, 8000 Vaultwarden) are
  refused for custom modules today, installed or not. Several common upstream defaults are in
  that list (Immich 2283, anything on 8080, Gitea 3000).
- `Spec` must stay deterministic; anything generated (ports, passwords) is generated once and
  stored. `GET /api/modules` and `/api/overview` must not do network I/O.

## Approaches considered

All three share the translation rules below; they differ in what is stored and edited.

**1. The compose file stays the source of truth (chosen).** The phone stores the compose text
and env files per module and translates them into a multi-service `AppDef` whenever the
catalog is loaded (cached like today). Editing means editing the text; pasting a newer upstream
version and saving is the update. The parser and translator are pure Kotlin with JVM tests.

**2. Import once into an extended custom definition.** The compose file is translated at import
into a richer `CustomApp` (several images, services, ports), edited afterwards through the
form. Simpler storage, but a form for four services with their own env, volumes and commands is
unwieldy, and a newer upstream compose file cannot simply be pasted again.

**3. Translate in the browser.** The page parses the YAML and sends the existing JSON API a
definition. Not testable on the JVM, unavailable to the phone app and cluster, and the phone
has to validate everything again anyway. Dropped.

The owner picked **1** on 2026-12-11.

## Design

### What the user sees

The **Add image** dialog on the Modules page gets two tabs: **Image** (today's flow, unchanged)
and **Compose**.

```
[ Image ] [ Compose ]

compose.yaml   ┌──────────────────────────────────────────────┐
               │ name: immich                                 │
               │ services:                                    │
               │   immich-server:                             │
               │     image: ghcr.io/immich-app/immich-server… │
               └──────────────────────────────────────────────┘
.env           ┌──────────────────────────────────────────────┐   (optional)
               │ UPLOAD_LOCATION=./library                    │
               └──────────────────────────────────────────────┘
stack.env      [ appears when the compose names another env_file ]
                                                      [ Check ]
```

**Check** sends the texts to the phone, which parses, interpolates, inspects and pins every
image, and returns a report:

```
Name [ immich ]        Download ≈ 1.9 GB        Open button on [ 2283 · immich-server ▾ ]

✓ immich-server            immich-server:release → pinned sha256:4f2a…        ≈ 520 MB
⚠ immich-machine-learning  ≈ 1.2 GB; heavy for a phone                       line 18
✓ redis                    valkey, adapted for Android
✓ database                 postgres, adapted for Android
  ⓘ line 9   /etc/localtime binding skipped (the image's own time zone data is used)
  ⓘ line 52  shm_size ignored
✗ line 40   build: is not supported. Remove this service or give it an image.

⚠ Services are reachable from your network on their published ports.
  The images are not reviewed by Homedroid and can read other modules' data.
                                              [ Cancel ]  [ Add and install ]
```

- Lines are levels: refused (✗) blocks **Add and install**; warning (⚠) and info (ⓘ) do not.
- The report shows each published port and the real port it gets, and which services were
  adapted.
- The name defaults to the compose `name:`, else the first service's name.
- The **Open button** selector lists the published ports; none selected means the card has no
  Open button and the module cannot be a domain target (as a custom module without a port).

On the Modules page a compose module is one card with the **Custom** badge, its service count
and, under the name, "compose · N services". **Edit** reopens the Compose tab with the stored
texts and runs Check again before saving; **Delete** works as for custom image modules.

### Stored definition

Compose modules are entries in the existing `custom-apps.json`, told apart by
`"kind": "compose"` (an entry without `kind` is an image module, as today). Older Homedroid
versions fail to parse a compose entry and therefore keep it unchanged on save.

| Field | Meaning |
| --- | --- |
| `id`, `name` | As for image modules: `custom-[a-z0-9]{1,32}`, never changes |
| `kind` | `"compose"` |
| `compose` | The compose text as the user saved it |
| `files` | Env files by name: `.env` and any other `env_file` the compose references |
| `pins` | Per image reference as written after interpolation: the pinned `repo@sha256:…`, and whether it follows a floating tag |
| `imagePorts` | Per pinned reference: the ports the image config exposes, read at check time |
| `ports` | The real port assigned to each internal port (see Ports), stored so they never change |
| `uiPort` | The published port the Open button and domains use, or absent |
| `size` | Total compressed download, from the manifests |

Everything the translation needs is in the entry: loading the catalog never touches the
network. Validation on load is the same as on save; an entry that fails is skipped, logged and
kept (existing behaviour).

Limits (exact numbers are the builder's within these): compose text up to 64 KiB, at most 8 env
files of up to 16 KiB, at most 8 services per module. Shared module limit stays
`CustomAppsCore.MAX_APPS`.

### YAML subset

A small parser in a new pure Kotlin file (no Android imports, JVM-tested), producing maps,
lists and string scalars with the line number of every node:

- Block mappings and sequences; flow `[a, b]` and `{a: b}`; plain, single- and double-quoted
  scalars with YAML escapes; `|` and `>` block scalars with chomping indicators; comments;
  a leading `---`.
- Anchors, aliases and merge keys (`<<: *defaults`, `<<: [*a, *b]`).
- All scalars stay strings; the compose layer converts where it needs numbers or booleans. This
  sidesteps YAML 1.1 surprises such as `22:22` read as a number; compose uses YAML 1.2 rules.
- Refused with a line number: tags (`!!str`), several documents, complex keys, duplicate keys,
  tabs used for indentation.
- Bounded: nesting depth, total nodes after alias expansion (guards against "billion laughs"),
  input size.

### Interpolation

As compose does it, from the `.env` file only (the phone has no shell environment):
`$VAR`, `${VAR}`, `${VAR:-default}`, `${VAR-default}`, `${VAR:?message}`, `${VAR?message}`,
`${VAR:+alt}`, `${VAR+alt}`, nested defaults (`${A:-${B}}`), and `$$` for a literal `$`.
A required variable that is missing is a refusal on its line with the compose author's message.
Values in env files follow compose's `.env` rules (quotes, `#` comments, `export` prefix).
Interpolation applies to values, not keys.

A value that contains `{{secret}}` after interpolation gets the module's generated password at
start, as built-in and image modules already do. The guide suggests `DB_PASSWORD={{secret}}` in
`.env` instead of a sample password.

### From compose to `AppDef`

One compose module is one `AppDef` with one `ServiceDef` per compose service (minus skipped
ones), translated by a pure function next to `CustomAppsCore.toAppDefJson`.

**Images.** `images` holds one key per distinct pinned reference, so services that share an
image share one unpacked copy (as Romm's api, worker and web do). `update` is `oci`, which then
compares every image key with its pin.

- A tag is pinned at check time to the digest it points to (the index digest for multi-arch
  images, so `Oci.pull` still picks this phone's architecture).
- `name:tag@sha256:…` uses the digest; the tag is shown as a label.
- `platform:` naming another CPU than the phone's is a refusal.

**Service names.** Supervisor names are `<id>-<service>`, with the service name lower-cased and
limited to `[a-z0-9-]`; two services that end up with the same name are a refusal.

**Command, entrypoint, working directory.** With compose semantics:

- `entrypoint` set: argv = entrypoint + (`command` or nothing). Maps to `run`.
- Only `command` set: argv = the image's entrypoint + `command`. Needs a new optional
  `ServiceDef` field that replaces only the image's `Cmd`, resolved at start from the unpacked
  image like today, so an image update that changes the entrypoint is followed.
- String forms are split like a shell, without running one (`CustomAppsCore.splitCommand`).
- `working_dir` needs a new optional `ServiceDef` field that overrides the image's workdir.

**Environment.** `environment` (map or list), then `env_file` files in order, then the image's
own env (already the base). A bare `KEY` takes its value from `.env`, or is left out when
`.env` has none. An `env_file` the user has not supplied is a refusal, unless marked
`required: false`.

**Volumes.** The module's data folder is the compose project folder.

| Compose | Becomes |
| --- | --- |
| Relative bind (`./library:/data`, also via a variable such as `${UPLOAD_LOCATION}`) | `@data/files/<normalized path>`: visible in Files |
| Named volume (`model-cache:/cache`, top-level `volumes:`) | `@data/volumes/<name>`: not in Files |
| Anonymous volume (`- /var/lib/x`, or long syntax without `source`) | `@data/volumes/_anon-<service>-<first 8 hex of SHA-256 of the normalized target>`: not in Files, info (`volume_anonymous`). Starts empty, as named volumes do here (no copy from the image) |
| `/etc/localtime`, `/etc/timezone` | Skipped, info |
| `/var/run/docker.sock` | The service is refused (needs Docker) |
| `/proc`, `/sys`, `/dev/...` | Skipped, warning |
| Any other absolute host path (`/srv/media`) | Re-rooted under `@data/files/` (`files/srv/media`), warning |
| `tmpfs` | Skipped (a plain folder in the image), info |
| `:ro` | Bound read-write (proot has no read-only binds), info |

Paths are normalized; `..` cannot leave the module folder. Long-syntax `type: bind|volume`
entries map the same way. A bind source that does not exist is created as a folder, as Docker
does. Top-level `secrets:` and `configs:` with `file:` become binds of that file (relative, so
under `files/`) at `/run/secrets/<name>` or the config's target; other sources are refused.

**Service hostnames.** Every service name, `container_name`, `hostname`, `links` alias and
`networks.*.aliases` entry resolves to `127.0.0.1` inside every service of the
module, through a generated hosts file bound over `/etc/hosts`. `extra_hosts` entries are added;
`host-gateway` becomes `127.0.0.1`. The file lives in the module's data folder at a fixed path,
so the `Spec` stays the same when its content changes. Changed 2026-12-11: aliases are listed on
`127.0.0.1` only, not `::1`, because Task 1 showed that a dual-stack listener behind a
loopback-only port map entry binds `::ffff:127.0.0.1` and does not answer on `::1`, while
clients try `::1` first.

**Start order.** Services are ordered by `depends_on` (a cycle is a refusal). Conditions are
not waited for: a service that starts before its database is ready exits and is restarted by
the supervisor's backoff, as Immich's server does today.

**Networks.** `networks`, `network_mode: bridge|host|service:*|container:*` are accepted (all
mean the shared network Homedroid has). `network_mode: none` is a warning.

**Everything else** is ignored with an info or warning line: `restart`, `healthcheck`, `user`
(proot runs everything as fake root), `labels`, `logging`, `deploy`, resource limits,
`shm_size`, `ulimits`, `init`, `tty`, `stdin_open`, `stop_signal`, `stop_grace_period`,
`privileged`, `cap_add`/`cap_drop`, `devices`, `security_opt`, `sysctls`, `dns*`,
`pull_policy` (except `build`, refused), `x-*` keys. Unknown keys get an info line, so a newer
compose spec does not break old Homedroid versions.

### Ports

The core problem: compose relies on each container having its own network. `8080:80` means
"the app listens on 80, users reach it on 8080", and every Postgres listens on 5432. Homedroid
has one shared port space.

**Proot port map (new).** A new proot extension, built from the existing `port_switch` as a
patch in `native/patches/`, takes a per-process map of guest port → real port, each optionally
loopback-only:

- On `bind`, a mapped guest port is replaced by its real port. For a loopback-only entry the
  address is replaced too (`0.0.0.0` → `127.0.0.1`, `::` → `::1`).
- On `connect` to a loopback address (`127.0.0.0/8`, `::1`, `::ffff:127.*`), a mapped guest port
  is replaced by its real port.
- Only `bind` and `connect` are trapped, so the cost is one tracer stop per listening socket and
  per outgoing connection, not per read or write. Unconnected UDP `sendto` to a mapped loopback
  port is not translated (documented limitation).
- No output on stdout. Children inherit the map (the whole process tree is traced).

Every service of a compose module gets the same map, so `database:5432` from the app reaches
that module's own Postgres, while another module's processes, with their own map or none,
reach theirs.

**What gets mapped:**

| Port | Real port | Bound on |
| --- | --- | --- |
| Published `host:container` | `host` as written when it is usable, otherwise assigned (see Conflicts) | All addresses, or `127.0.0.1` when the compose says `127.0.0.1:host:container` |
| Published container port only (`"3000"`) | Assigned by Homedroid from the replacement range | All addresses |
| Internal: exposed by the image or listed in `expose:`, not published | Assigned by Homedroid | Loopback only |

- Assigned ports come from a fixed range below 32768, are chosen at the first save, avoid every
  taken port, and are stored in `ports`. They never change while the guest port stays.
- Internal ports bound loopback-only bring compose's "not published means not reachable from
  outside" closer: a database without `ports:` is not exposed to the LAN.
- tailscaled would still forward tailnet connections to them (see Constraints). The patched
  tailscaled gets a second setting beside `TS_LOCAL_PORT_MAP` that refuses tailnet connections
  to a port range; it is set to the fixed range internal ports are assigned from. The value
  never changes, so the tailscaled `Spec` does not change when compose modules come and go.
  Published ports stay reachable over the tailnet, like every other module.
- Loopback is still shared with other apps on the phone; the database adaptations keep their
  passwords, and the report warns when a known cache image (Redis, Valkey) runs without one.
- A container port below 1024 is fine: the map rewrites it before the kernel sees it. A host
  port below 1024 cannot be bound on Android and is treated as taken (see Conflicts).
- Port ranges (`8000-8003:8000-8003`) are supported up to 16 ports. A container port published
  twice with different protocols on different host ports is refused.
- A guest port is mapped once per module. Services that share an image inherit the same
  exposed ports (an app and its worker); that is not a clash, and only the process that
  actually binds the port gets it. Two services that publish the same container port to
  different host ports are refused, since one map cannot send one guest port to two real ports.
- A port a process binds without declaring it is not mapped; it binds as today and may clash.
  The guide says to add it under `expose:`.

**Conflicts.** Chosen by the owner after the builder review: a published host port that cannot
be used is replaced by a free one, and the report says so. A host port cannot be used when it
is below 1024, or taken by: a built-in module's UI or internal port (installed or not),
`Deploys.RESERVED_PORTS`, a deployment, another custom or compose module's real port,
Homedroid's own ports, or, when the bind probe finds it in use, another app on the phone
(probed unless the module itself runs).

- The replacement comes from a second fixed range below 32768, separate from the internal one
  (internal ports are refused from the tailnet, replacements must stay reachable). It is stored
  in `ports`, so it never changes on its own, even if the wanted port later becomes free.
- The report shows it on the port's line as a warning naming the owner, for example "2283 is
  the port of the built-in Immich; this module uses 12283". The Open button, domains and the
  card use the real port.
- A user who wants a specific port writes it in the compose file. If that port is usable, it is
  used exactly; editing the port re-evaluates only that port.
- Internal ports are always remapped, so Postgres on 5432 inside a compose module never
  conflicts with the built-in Immich's 5432.

**Fallback.** If the port map cannot be made to work (see "To verify first"), nothing can be
remapped: published ports must be equal on both sides (`2283:2283`), internal ports keep their
own number, and a port that cannot be used is refused on its line instead of replaced. The
rest of the design is unaffected.

### Known database images

Matched by image repository (after registry normalization), from a data asset; the adaptation
is applied when the service does not override its entrypoint, otherwise it becomes a warning:

- **PostgreSQL family** (`postgres`, `pgvector/pgvector`, `postgis/postgis`,
  `ghcr.io/immich-app/postgres`, `tensorchord/pgvecto-rs`): `sysvipc`,
  `-c dynamic_shared_memory_type=mmap` appended, and the loopback `pg_hba.conf` tightening from
  the Immich recipe.
- **MariaDB / MySQL** (`mariadb`, `mysql`): `--innodb-use-native-aio=0`,
  `--skip-name-resolve`, and the Romm recipe's entrypoint fix for Android's `localhost`
  hostname.
- **Redis / Valkey** (`redis`, `valkey/valkey`): the ARM64 copy-on-write check from the Immich
  recipe.
- Update, 2026-12-11 (bug fix): **Gitea / Forgejo** (`gitea/gitea`, `docker.gitea.com/gitea`,
  `codeberg.org/forgejo/forgejo`, `data.forgejo.org/forgejo/forgejo`). Not a database
  (`"database": false`, so no `db_latest`). Adaptations gained an `env` map, set under the
  compose file's own environment (the file wins; the adaptation's names first, sorted).
  This family sets `GITEA__git_0X2E_config__core_0X2E_createObject=rename`: under proot's
  `--link2symlink`, git's `link()` of a received object becomes a symlink into the push
  quarantine, which git then deletes, so every push failed with `bad pack`.

The report shows "adapted for Android" on these services. Other images run as they are.

### Privilege drops

Images whose entrypoint calls `setpriv` with capability options fail under proot. After every
pull of a custom or compose image, Homedroid replaces `setpriv` in the image with a small shim
that runs the target command as the current (fake root) user. Other tools are shimmed only if
the emulator check shows they fail (`gosu` already works). The shim is part of the unpacked
image, so no `Spec` changes. Uptime Kuma then starts with its own entrypoint, without a command
override.
Update, 2026-12-11 (Task 8): the shim is conditional, keeping the image's own `setpriv` beside it
as `setpriv.homedroid-real` and running that one whenever a probe call succeeds, because only
util-linux 2.33.1 failed under proot and an unconditional shim makes an entrypoint that re-runs
itself until the uid changes loop forever (Valkey).

### Images without `/usr/bin/env` and init systems

As for image modules: an image without `/usr/bin/env` fails its install with a clear message
naming the service; an `/init` entrypoint (s6-overlay, LinuxServer images) is a warning on its
service.

### Floating tags and updates

- Status: `oci` compares each image's installed digest with its pin, offline. "Up to date" means
  the pinned digest is installed.
- Which references are followed: every reference written with a tag (`latest`, `release`,
  `v2`, `16`, `1.23.16` alike), as `docker compose pull` does. A tag that never moves simply
  never shows an update. A reference written with a digest is never followed. A known database
  image on `latest` gets a warning: a new major version cannot read the old data folder.
- Check for newer: the existing explicit/due background check also resolves each followed tag
  again (manifest only). If it now points elsewhere, the module shows `outdated`; **Update**
  re-pins to the new digest and pulls. Updating counts as approval,
  as for other modules. This follows `AGENTS.md`'s driver rules: implemented as reusable driver
  logic in `AppUpdatesCore`/`AppUpdates` with JVM tests, never per app.
- Pins move only through **Update**, never through Check or Save. Check takes the stored pins as
  input: a reference already pinned keeps its pin and needs no network, so editing an
  environment value works offline and never pulls a new app version by surprise. Only a new or
  changed reference is resolved, and Save stores the pin the user saw in the report (the client
  sends the reviewed pins back; the server accepts them only for those references and reads
  their ports and size by digest, which is content-addressed).
- Editing: if a reference changed, saving starts the update job (only changed images are
  pulled; `installApp` already skips matching ones); otherwise `ServerService.reconcile`
  restarts only services whose `Spec` changed. Removing a service
  removes its image folder when no other service uses it; its data stays until Clear data or
  Delete.

### API

Under `/api/modules/custom`, next to the existing calls, with the same authentication:

| Call | Does |
| --- | --- |
| `POST /api/modules/custom/compose/check` | Parse, interpolate, inspect and pin; returns the report. Network I/O; not polled |
| `POST /api/modules/custom` with `kind: "compose"` | Check again, save, start the install job |
| `GET /api/modules/custom/<id>` | The stored texts for the edit form |
| `POST /api/modules/custom/<id>` | Check again, save, then update or reconcile |

Check inspects several images, so its overall deadline is longer than one inspect's but bounded
(the builder picks it under the 120 s cluster proxy limit) and images are inspected with the
existing per-request timeouts. Report lines carry `service`, `line`, `level` and a `code` the
dashboard translates, with English text as fallback.

### Files

The module's `files` folder is its Files root, as for image modules. Relative binds land there,
so a project's `./config/app.yml` can be put in place from Files before or after install. Named
volumes, `.secret` and the hosts file are outside it.

### Trust and safety

- The dialog's trust sentence covers every image in the file.
- Parser input is bounded (size, depth, node count after aliases); every derived path is
  normalized and only `@data/...` binds are produced.
- The Docker socket is refused; capabilities, devices and privileged mode are never granted
  (proot cannot grant them anyway).
- Check contacts the registries named in the file, exactly as inspect and pull do today, and
  sends nothing about the device or user.
- Env files may hold passwords; stored in app-private storage like image module env, returned
  only to an authenticated dashboard session.

### Tests

Following `AGENTS.md`:

- YAML subset: every construct above, line numbers, refusals, limits, alias bomb.
- Interpolation: every form, nesting, `$$`, missing required variables.
- Translation: services and order, image dedupe and pins, command/entrypoint/workdir rules,
  env precedence, every volume row of the table, hosts aliases, port map entries and assigned
  ports, refusal and ignore codes with lines, database adaptations.
- Storage: compose entries round-trip; an entry an older parser cannot read is kept.
- Update status with pins and followed tags.
- Golden test: a copy of Immich's published `docker-compose.yml` and `example.env` in test
  fixtures translates without refusals.
- Dashboard mock and render tests for the Compose tab, report levels, edit, error codes,
  catalogue parity (en, pt-BR, ar).

Runtime behaviour (the proot port map, shims, database adaptations, real projects) can only be
confirmed on an emulator or phone and is reported separately.

### Docs

Guide under `docs/guides/` (what works as-is, what is adapted, what is refused, `{{secret}}`,
`expose:` for undeclared ports), README and site copy (English and PT-BR), `docs/i18n.md`
coverage.

## To verify first

Short emulator checks before the code that depends on them:

1. **Port map.** The patched proot builds for all ABIs in CI; under Homedroid's seccomp mode
   and with `PROOT_NO_SECCOMP`, a server binding 80 and 5432 is reachable on the mapped real
   ports, a client in the same map reaches it by guest port, a process outside the map does
   not, and loopback-only entries are not reachable from the LAN. With the tailscaled
   setting, a port in the internal range is refused from the tailnet and a published one
   is not.

   Note, 2026-12-11: the proot half passed on the emulator (Pixel 6 Pro AVD, Android 13,
   arm64, kernel 5.15). The runs used Homedroid's app context (a shell from its own sshd:
   `untrusted_app` with the app seccomp filter), the argv of a running image module's proot
   and `--port-map=80:8080,5432:20001:lo`, once in proot's seccomp mode and once with
   `PROOT_NO_SECCOMP=1`, with the same results. The built-in web server, which uses 8080,
   was turned off for the run. A listener on guest 80 answered on `127.0.0.1:8080` from
   outside the map, and by guest port (`127.0.0.1`, `::1`, `::ffff:127.0.0.1`) from a second
   proot with the same map and from a child in the same tree; `127.0.0.1:80` was refused
   outside the map. The loopback-only 5432 was bound on `127.0.0.1:20001` (IPv4 socket) or
   `::ffff:127.0.0.1:20001` (dual-stack IPv6 socket; the plan chose this over `::1`), answered
   on `127.0.0.1:20001` and was refused on the LAN address `10.0.2.15:20001`.
   `python3 -m http.server --bind :: 5432` answered `http://127.0.0.1:5432/` from inside the
   map. Malformed values, 65 entries and a repeated option make proot exit with an error before
   the guest runs; 64 entries are accepted. A socket with `IPV6_V6ONLY` refuses
   `::ffff:127.0.0.1` with `EINVAL`. The patch gives such a loopback-only IPv6 bind one sysexit
   stop and, on `EINVAL`, runs it again on `::1`, and the program gets that second result.
   So v6-only listeners work: nginx's stock `listen 5432; listen [::]:5432;` started and
   bound `127.0.0.1:20001` and `::1:20001` side by side, and it answered on both. A python
   listener with `IPV6_V6ONLY` set bound `::1:20001`. Dual-stack and IPv4 listeners keep
   `::ffff:127.0.0.1:20001` and `127.0.0.1:20001`. All of this was checked in both modes. Limits:
   a v6-only listener is not reachable on `127.0.0.1` and a dual-stack one is not reachable on
   `::1`, unless the program opens both sockets; `getsockname` reports the real port. Not yet
   checked: the armeabi-v7a and x86_64 builds at runtime (they compile on a macOS host), the
   32-bit `socketcall` path, CI, and the tailscaled half, which comes with the tailscaled
   setting.
2. **Privilege drops.** Which of `setpriv`, `su-exec`, `gosu`, `s6-setuidgid`, `chpst` fail under
   proot `-0`; the `setpriv` shim lets Uptime Kuma start with its own entrypoint.

   Note, 2026-12-11: checked on the same emulator, in Homedroid's app context, with the argv
   of a running image module's proot (`-0 --link2symlink`, the image as root).
   - Uptime Kuma `louislam/uptime-kuma:1.23.16`, added as a custom module without a command,
     loops on `setpriv: activate capabilities: Permission denied` and `exited with 127`. Its
     image is Debian 10 with util-linux 2.33.1. After its `usr/bin/setpriv` was replaced by
     the shim (Task 8 Step 3, as written) and the module restarted, it logged
     `Listening on 3001` and answered HTTP 302 to `/dashboard`.
   - Of the four `setpriv` versions tested, only 2.33.1 fails. It fails on every call except
     `--dump`, even `setpriv id -u`. The other three switch the user (`id -u` gives 999) with
     `--reuid=<user> --regid=<user> --clear-groups`: 2.39.3 in `mariadb:11.4.8` (Ubuntu
     24.04), 2.41 in `postgres:17.6` and 2.41.5 in `valkey/valkey:8.1.13` (both Debian 13).
     Not tested: versions 2.34 to 2.38, and capability options such as `--inh-caps` or
     `--bounding-set` on the newer versions.
   - These work too: `gosu` 1.19 (`postgres:17.6` and `postgres:17.6-alpine`) and 1.17
     (`mariadb:11.4.8`), plus `runuser -u` and `su -s`. `postgres:17.6-alpine` now ships
     `gosu`, not `su-exec`. `su-exec`, `s6-setuidgid` (s6) and `chpst -u` (runit) all work as
     well; they were installed from Alpine 3.24 packages, because none of the pulled images
     has them. Under `-0` the new uid is faked; the app's supplementary groups stay listed.
   - **Do not shim a `setpriv` that works.** Valkey's entrypoint re-runs itself as long as
     `id -u` is 0: `exec setpriv --reuid=valkey --regid=valkey --clear-groups -- "$0" "$@"`.
     With the shim first in `PATH`, the uid stays 0 and the entrypoint loops: 80 shim calls
     in 5 s, ended by `timeout` (rc 124). With the image's own `setpriv` it starts. So the
     shim must replace `setpriv` only where it fails. One option is to probe it after the
     pull inside proot with `setpriv --reuid 0 --regid 0 --clear-groups id -u`. That exact
     probe ran on two versions only: it failed on 2.33.1 and printed 0 on 2.41. It is not
     validated on other versions, or for entrypoints that pass capability options. None of
     the other tools tested (`gosu`, `su-exec`, `s6-setuidgid`, `chpst`, `runuser`, `su`)
     needed a shim.
   - **`tini` fails as a Homedroid daemon.** `valkey/valkey:8.1.13` has the entrypoint
     `tini -- docker-entrypoint.sh`. As a custom module, it loops on
     `[FATAL tini (N)] tcsetpgrp failed: Permission denied`. tini calls `tcsetpgrp` on stdin
     and ignores only `ENOTTY` and `ENXIO`. On a pipe, the call fails with `EACCES` here.
     The Supervisor's daemon stdin is a pipe whose write end it closes. No AVC denial was
     logged, so the exact cause is not confirmed. By hand, tini fails the same way with a
     pipe as stdin, also with `tini -s`, and works with stdin from `/dev/null`. `dumb-init`
     (Uptime Kuma) works with a pipe. Fix options:
     - Services start daemons with stdin from `/dev/null`, for example
       `redirectInput(File("/dev/null"))` instead of closing the pipe. Daemons still read
       EOF.
     - Per image, a wrap `["/bin/sh", "-ec", "exec \"$@\" </dev/null", "sh"]`. This was
       checked with Valkey (check 3).
3. **Databases.** Official `postgres`, `mariadb` and `valkey` images start with the adaptations,
   on their default guest ports behind the map.

   Note, 2026-12-11: checked on the same emulator, in Homedroid's app context. Setup:
   - Each image was pulled as a custom module without a port and then disabled.
   - Each was then started by hand with that module's proot argv, a data bind, and
     `--port-map=5432:20001:lo,3306:20002:lo,6379:20003:lo`.
   - stdin was a pipe, like the Supervisor's.
   - Clients were the image's own, run in a second proot with the same map, on the default
     guest port.

   All three answered on `127.0.0.1` and `::1` inside the map. All three were refused on the
   guest port outside the map and on the real port from the LAN address.

   - **`postgres:17.6`.**
     - As pulled, without `sysvipc`: initdb stops with `could not create shared memory
       segment: Function not implemented` (`shmget`).
     - With the candidate (`sysvipc`, the mmap `args`, the Immich script ending in
       `exec "$@"`): it starts.
       - It logs `listening on IPv4 address "0.0.0.0", port 5432` and on `"::"`, and binds
         `127.0.0.1:20001` and `::1:20001` (v6-only retry). So `listen_addresses='*'` works
         behind an `lo` entry.
       - `psql` reaches it at `-h 127.0.0.1 -p 5432`, `-h ::1` and `-h localhost`;
         `inet_server_port()` reports 20001. A parallel query starts its 2 workers.
     - Two gaps in the candidate script:
       - The first start of a new folder trusts loopback (`psql -w` without a password
         connected). initdb writes trust lines, and the script only tightens them at the
         next start.
       - With `POSTGRES_HOST_AUTH_METHOD=trust` and no password, the second start tightens
         to md5 and the clients fail with `fe_sendauth: no password supplied`. In Docker,
         those clients match `host all all all trust` over the network.
     - The script below closes the first gap. For the second, it keeps loopback trust when
       the compose file sets `trust`, which is a policy choice (below). Checked:
       - Password, first start and restart: `scram-sha-256` on loopback, no-password login
         refused. Same result with `postgres:17.6-alpine`.
       - `trust`: no-password login works at both starts.
       - Tightening of an older folder: same code as the candidate, which logged
         `Homedroid: pg_hba.conf now requires a password on loopback`.
     - Policy (decided by the owner on 2026-12-11): when the compose file sets
       POSTGRES_HOST_AUTH_METHOD=trust, the wrap keeps loopback trust (upstream files work
       as-is), and the module report adds the warning `db_trust` on that service: any app on
       the phone can then connect without a password.
     - Without the mmap argument, initdb picks `sysv`, which works with `sysvipc`. `posix`
       fails at start (`could not open shared memory segment "/PostgreSQL.…": No such file or
       directory`, Android has no `/dev/shm`). Keep `dynamic_shared_memory_type=mmap`: it
       overrides `posix` in a configuration or folder made elsewhere.
   - **`mariadb:11.4.8`.**
     - The hostname inside proot is `localhost`.
     - Without the wrap, the first start fails at "Securing system users" with
       `ERROR 1133 (28000) ... Can't find any matching row in the user table`. That folder
       stays broken: initialisation is skipped from then on, and every TCP login gets
       `1130 - Host '127.0.0.1' is not allowed to connect`. The Romm recipe clears such a
       folder. The adaptation does not need to, because it applies from the first start.
     - With the candidate (the script below and both `args`), a new folder initialises and
       starts:
       - `Server socket created on IP: '0.0.0.0'` and `'::'`, bound on `127.0.0.1:20002` and
         `::1:20002`.
       - `mariadb -h 127.0.0.1 -P 3306` logs in as the created user (`t2@%`) and as root.
       - `root@localhost` is kept.
     - Neither argument was needed on an idle emulator:
       - Native AIO was on (io_uring `ENOSYS`, then libaio), and a 50,000-row insert ran.
       - `skip_name_resolve` is already 1 from the image's `05-skipcache.cnf`.
     - Under heavy host load, a run without arguments stalled for 4 min and failed with
       `ERROR 2026 (HY000): TLS/SSL error: certificate is not yet valid`. A run with
       `--innodb-use-native-aio=0` under the same load did initialise. The cause was not
       isolated.
     - Keep both arguments: they are harmless. `mysql` images were not tested.
   - **`valkey/valkey:8.1.13`** (the newest 8.1 patch).
     - As a module it does not start because of `tini` (check 2).
     - With stdin from `/dev/null`, its entrypoint (with its own `setpriv`) runs
       `valkey-server *:6379`. The default `bind * -::*` gives `127.0.0.1:20003` and
       `::1:20003`. `valkey-cli -h 127.0.0.1 -p 6379 ping` returns `PONG`.
     - Without a password, any loopback client gets in. With `--requirepass` appended, the
       server refuses with `NOAUTH Authentication required.`, so the `cache_no_password`
       warning is right.
     - No ARM64 copy-on-write warning: `valkey-server --check-system` gives
       `[madvise-free-fork-bug]...OK` on kernel 5.15.41, and the start log has no warning.
       Phones with older arm64 kernels were not checked; the Immich recipe's check stays
       the reference there.
     - `redis` images were not tested.

   Values for `compose-adaptations.json` (Task 6):

   | Family | `sysvipc` | `args` | `wrap` |
   | --- | --- | --- | --- |
   | `postgres` | `true` | `["-c", "dynamic_shared_memory_type=mmap"]` | `["/bin/sh", "-ec", <PostgreSQL script>, "sh"]` |
   | `mariadb` | no | `["--innodb-use-native-aio=0", "--skip-name-resolve"]` | `["/bin/sh", "-ec", <MariaDB script>, "sh"]` |
   | `redis` (`cache: true`) | no | none | none, unless Task 8 keeps daemon stdin a pipe: then `["/bin/sh", "-ec", "exec \"$@\" </dev/null", "sh"]` (checked) |
   | `gitea` (`database: false`, `env`: `GITEA__git_0X2E_config__core_0X2E_createObject=rename`; added by the bug fix) | no | none | none |

   The checked argv was the wrap followed by the image's entrypoint and command. For
   example: `/bin/sh -ec <script> sh docker-entrypoint.sh postgres -c
   dynamic_shared_memory_type=mmap`.

   PostgreSQL script:

   ```sh
   # initdb's default pg_hba.conf trusts every connection over 127.0.0.1 and ::1, and loopback is
   # not a trust boundary. A compose file that asks for trust (POSTGRES_HOST_AUTH_METHOD=trust) keeps
   # it, so any app on the phone can connect without a password; the module report warns about this
   # (owner decision 2026-12-11, see the policy line above). Otherwise a new data folder gets
   # scram-sha-256 on loopback from initdb, and one created before that is tightened in place where
   # a loopback line still says trust. md5 there accepts a password stored either way.
   d="${PGDATA:-/var/lib/postgresql/data}"
   h="$d/pg_hba.conf"
   if [ "${POSTGRES_HOST_AUTH_METHOD:-}" != trust ]; then
     if [ -f "$h" ] && grep -Eq '^host[[:space:]].*(127[.]0[.]0[.]1/32|::1/128)[[:space:]]+trust' "$h"; then
       sed -E 's,^(host[[:space:]].*(127[.]0[.]0[.]1/32|::1/128)[[:space:]]+)trust,\1md5,' "$h" > "$h.homedroid" &&
         cat "$h.homedroid" > "$h"
       rm -f "$h.homedroid"
       echo 'Homedroid: pg_hba.conf now requires a password on loopback'
     fi
     if [ ! -s "$d/PG_VERSION" ] && [ -n "${POSTGRES_PASSWORD:-}${POSTGRES_PASSWORD_FILE:-}" ]; then
       case " ${POSTGRES_INITDB_ARGS:-} " in
         *" --auth-host"*|*" --auth="*|*" --auth "*|*" -A"*) ;;
         *) export POSTGRES_INITDB_ARGS="--auth-host=scram-sha-256 ${POSTGRES_INITDB_ARGS:-}" ;;
       esac
     fi
   fi
   exec "$@"
   ```

   MariaDB script:

   ```sh
   # MariaDB's first start runs DROP USER root@<hostname> to tidy up. Android's hostname is
   # localhost, so that drops root@localhost and the next statement fails with ERROR 1133. Run a
   # copy of the image's entrypoint that skips the drop when the host is localhost.
   case "$1" in
   docker-entrypoint.sh|/usr/local/bin/docker-entrypoint.sh)
     e=/tmp/homedroid-mariadb-entrypoint.sh
     sed "s/@@hostname,/IF(@@hostname='localhost','',@@hostname),/" /usr/local/bin/docker-entrypoint.sh > "$e"
     chmod 755 "$e"
     shift
     set -- "$e" "$@"
     ;;
   esac
   exec "$@"
   ```
4. **Acceptance.** Immich's upstream compose file and example `.env` install and work; then
   Gitea with Postgres, and Vaultwarden.

   Note, 2026-12-11: run on the emulator only (Pixel 6 Pro AVD, Android 13, arm64, kernel
   5.15.41, 4 GB RAM). The data partition was grown to 14 GB for the run, which reset the
   emulator's user data, so Homedroid was installed fresh. The build was the debug APK of
   `a83d625`; the acceptance run changed no product code. The upstream files were fetched at
   run time and not committed. Every step went through the dashboard API with the dashboard
   password, apart from the dashboard step named under Vaultwarden.
   - **Sibling module.** The built-in Mosquitto (Alpine under proot) ran through the whole
     run. Its proot and `mosquitto` kept PIDs 6377 and 6379 through every check, install,
     restart, edit, remove and delete below.
   - **Daemon stdin (R6).** The built-in daemons have `/dev/null` as stdin: Caddy, sshd,
     Mosquitto's proot and `mosquitto`. After about 30 minutes, SSH, web hosting and
     Mosquitto were still running with 0 restarts.
   - **Uptime Kuma**, from the upstream `compose.yaml` (`louislam/uptime-kuma:2`).
     - Check: no refusals. The tag was pinned and followed. `3001:3001` kept 3001; `restart`
       got an info line.
     - The first install failed with `── failed: timeout` after the 416 MB layer. The
       emulator measured about 14 MB/s while the retry ran, and the retry installed. The
       job printed `/usr/bin/setpriv: shim installed (the image's own is tried first)`.
     - The UI answered on 3001. The first-run setup (SQLite, an admin account) worked, and
       an HTTP monitor reported Up.
     - After disable and enable, the admin login and the monitor were still there.
     - Edit, with Wi-Fi and mobile data off: `TZ` was added under `environment`. Check took
       0.19 s and returned the same pin and port. Save answered `updating: false` and
       started no job. `.homedroid-image-meta.json` kept its inode and mtime. Only Kuma got
       a new PID, and its environment had the new `TZ`.
     - Before **Check for updates** ran, the update status was `unknown`. After it, the
       status was `current`.
     - Remove, then Delete: the image folder and `appdata/custom-uptimekuma` were gone.
     - **Bug found here, fixed afterwards.** Each stop of this module (disable, edit, remove)
       left the old `uptime-kuma` process alive: PPID 1, `TracerPid: 0`, 2 threads, about
       170 MB RSS each, until a force-stop of Homedroid. Cause, confirmed: `dumb-init` starts
       the app in its own session, outside the group that the Supervisor SIGKILLs after the
       3 s `GRACE_MS`; that SIGKILL kills proot before `--kill-on-exit` can act, and the
       kernel detaches the tracees. **Fixed** by `native/patches/proot-ptrace-exitkill.patch`:
       with `--kill-on-exit`, proot also sets `PTRACE_O_EXITKILL`, so the kernel kills every
       tracee when proot dies. Emulator, Uptime Kuma 1.23.16: before the fix, disable left
       `node` (167 MB), Kuma's `nscd` and its `sudo service nscd stop` with PPID 1; after it,
       disable, restart and remove left no process, and the siblings kept their PIDs.
   - **Uptime Kuma 1.x**, from the upstream 1.23.X `docker/docker-compose.yml`
     (`louislam/uptime-kuma:1`, Debian 10, util-linux 2.33.1). The shim was installed. The
     module started with the image's own entrypoint and no command override. It logged
     `Starting application with user 0 group 0` and `Listening on 3001` and answered HTTP
     302. Its log had no `setpriv` line. Removed and deleted.
   - **Vaultwarden**, from the wiki's minimal compose (`vaultwarden/server:latest`,
     `11001:80`).
     - Check: no refusals; guest port 80 went to the real port 11001.
     - Rocket logged `launched from http://0.0.0.0:11001`, and `/alive` answered 200.
       Nothing listened on port 80.
     - The web vault refused to register an account: `Insecure URL not allowed. All URLs
       must use HTTPS.` This is upstream behaviour without HTTPS. An account was registered
       through the API instead (`register/send-verification-email`, then `register/finish`),
       and a password login returned a token.
     - After disable and enable, the login still worked.
     - Dashboard step, in the phone's own control panel (the in-app WebView): the card
       showed the Custom badge, `compose · 1 service`, Port 11001 and Up to date. **Edit**
       opened the stored texts. With Wi-Fi and mobile data off, `SIGNUPS_ALLOWED` was changed
       to `"false"` and **Check** was run. The report rendered `pinned sha256:4fe17f415f90…`
       and `Port 80 is reachable on 11001.`, and the button said **Save**. Save started no
       job, and the image metadata was unchanged. Vaultwarden got a new PID with
       `SIGNUPS_ALLOWED=false`, and the login still worked.
     - Removed and deleted.
   - **Gitea with PostgreSQL**, from the PostgreSQL example on docs.gitea.com (`gitea:28.4.0`,
     `postgres:18`).
     - Check: no refusals.
       - `222:22` became 21000, a warning with owner `low` (below 1024).
       - `3000:3000` became 21001, a warning with owner `AdGuard Home`.
       - The database's 5432 got 20000 on loopback.
       - The `/etc/localtime` and `/etc/timezone` binds were skipped with info lines.
       - The suggested Open button port was 22, the lowest published guest port; 3000 was
         picked instead.
     - Install: PostgreSQL ran adapted (`--sysvipc`, `-c dynamic_shared_memory_type=mmap`,
       the wrap). The server ran `s6-svscan`, `gitea web` and `sshd`.
     - The hosts file held `127.0.0.1 server gitea db`. Gitea's installer, prefilled with
       `db:5432`, created its tables, and an admin account was registered.
     - **Port map**, checked by hand in Homedroid's app context (its own sshd), in a second
       proot with the module's map:
       - `psql -h db -p 5432` returned `inet_server_port()` 20000. Without a password it got
         `fe_sendauth: no password supplied`.
       - Outside the map, `127.0.0.1:5432` was refused and `127.0.0.1:20000` answered.
       - `10.0.2.15:20000` was refused. `10.0.2.15:21000` and `10.0.2.15:21001` answered.
         Port 3000 was refused on both addresses.
     - **Shim.** The image's own `setpriv` is util-linux 2.41.5. Through the shim,
       `setpriv --reuid=999 --regid=999 --clear-groups id -u` printed 999, so the real
       `setpriv` was used.
     - After disable and enable, the account and an empty repository were still there.
     - Edit, offline: `TZ` was added to the server service only. Check took 0.05 s with the
       same pins and ports, and Save answered `updating: false`.
       - Only the server restarted: `s6-svscan` went from PID 10113 to 10422, and
         `gitea web` from 10124 to 10431.
       - PostgreSQL kept PID 10114, and Mosquitto kept its PIDs.
       - No job ran, and both image metadata files were unchanged.
     - Removed and deleted. No process was left behind.
     - **Bug found here, fixed afterwards.** `git push` over HTTP was refused with
       `remote rejected (bad pack)`, and creating a repository with a first commit failed with
       `unpack should have generated <sha>, but I can't find it!`. Cause, confirmed: under
       `--link2symlink`, the objects that git moves out of the push quarantine became symlinks
       to `.l2s` files inside it, and dangled once git deleted it. **Fixed** by the `gitea`
       adaptation (`core.createObject=rename`). Emulator, same stack: before, HTTP 500 and
       `bad pack`; after, a new repository with a first commit, HTTP and SSH push, and a clone
       that matches the pushed commits. Forgejo 14 with SQLite also pushes.
   - **Immich: not run on the emulator (owner decision); check on a phone.**
     - Only Check ran, with the v3.4.2 release `docker-compose.yml` and `example.env`: no
       refusals, ≈ 822 MB in total.
     - The services ran in this order: `immich-machine-learning`, `redis`, `database`,
       `immich-server`. `redis` and `database` were marked adapted.
     - Ports: 2283 became 21000 (`port_replaced`, owner Immich). The database's 5432 got
       20000 on loopback, and Valkey's 6379 got 20001 on loopback.
     - Warning: `cache_no_password` on `redis`.
     - Info lines: `container_name`, `restart` and `healthcheck` on every service, `shm_size`
       on the database, and the skipped `/etc/localtime` bind on the server.
     - The two digest references were kept, and the two `v3` tags were pinned and followed.
   - **Report wording (minor).**
     - `container_name` gets the info line `container_name is ignored.`, although the name
       does resolve as a host name.
     - Valkey is marked "adapted for Android", although its family changes nothing.
   - **Not checked:**
     - the tailnet half, because Task 11 is pending and Tailscale was not signed in;
     - the Files page listing a compose module (only the folders on disk were checked);
     - an update after a followed tag moved;
     - the `tini` path, which needs Immich's Valkey;
     - the MariaDB and MySQL adaptation at runtime (no MariaDB project was installed);
     - the armeabi-v7a and x86_64 builds;
     - a physical phone.

## Order of work

1. The four checks above (the port map patch is the riskiest part).
2. YAML subset, interpolation, translation and the report: pure code and tests.
3. Storage, check and save API, catalog merge, new `ServiceDef` fields, hosts file, port map
   wiring, the tailscaled range setting, shims, database adaptations.
4. Dashboard Compose tab, report, edit, i18n, mock.
5. Following floating tags.
6. Docs and the acceptance run.

## Left to the builder

- The parser's internal structure and file layout beyond "pure Kotlin, JVM-tested".
- The proot option syntax for the map and how `Alpine.command` passes it.
- The assigned port range (below 32768) and exact limits.
- How the hosts file and the shim are put in place, within the rules above.
- The data asset format for database adaptations.
- Report wording and dialog markup, within the dashboard's components.
- The overall Check deadline.

## Decisions made by the author, for the owner to check

1. Ports are solved with a new proot port map, with "equal ports only" as fallback.
2. Internal (unpublished) ports are bound to loopback only.
3. Absolute host paths are re-rooted under the module's `files` folder with a warning, not
   refused; the Docker socket is refused.
4. Capabilities, devices and privileged mode are warnings, not refusals.
5. One-shot setup services, `build:`, `extends:` and `include:` are refused in the first
   version.
6. Services sharing an image share one unpacked copy.
7. Floating tags are pinned at Check and followed through the background update check.
8. The `setpriv` shim also applies to single custom image modules.
9. Compose modules are stored in `custom-apps.json` beside image modules.
10. At most 8 services per module.

Added after the builder review:

11. Every tagged reference is followed for updates; digest references are not.
12. Pins move only through Update; Check and Save reuse stored and reviewed pins, so edits work
    offline.
13. Internal ports are refused from the tailnet by a fixed-range setting in the patched
    tailscaled.
14. Ports inherited from a shared image are mapped once per module, not refused.

Decided by the owner after the builder review:

15. A published host port that cannot be used (taken, reserved or below 1024) is replaced by a
    free one with a warning in the report, instead of being refused.
