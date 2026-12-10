# Custom image modules: add a container image from the dashboard

Status: design approved by the owner on 2026-12-10, including the author's decisions listed at
the end. Revised after a builder review the same day.

## Intent

Every module today is an entry in `app/src/main/assets/apps.json`, which ships inside the APK.
A user who wants to run an image that is not in the catalog has to wait for a Homedroid release
or build their own APK.

This feature lets any Homedroid user add a container image as a module from the web dashboard:
type an image reference, review a pre-filled form, install. It is meant to be easy for people
who are not developers. Not every image has to work, but the user must be able to try, and
Homedroid should say up front when an image cannot or probably will not run.

## Goals

- Add, edit, install, update and delete a module backed by a user-chosen image, with no APK
  change.
- One text field to start: the image reference. Homedroid reads the image's own metadata and
  pre-fills the rest.
- Refuse what certainly fails before downloading anything. Warn about what probably fails and
  let the user try anyway.
- A custom module behaves like a built-in one everywhere: Modules page, supervisor, update
  status, logs, domains, phone app list.
- The user can reach a custom module's data folders from the dashboard's Files page, to put a
  config file in or take data out without the terminal.
- Optional database next to the image: PostgreSQL or MariaDB, and optionally Valkey
  (Redis-compatible), from recipes Homedroid ships and has tested.
- All new dashboard copy is localized from the first change, in every locale the dashboard
  catalogues carry today (English, PT-BR, Arabic).

## Non-goals (first version)

- `docker-compose.yml` import, or more than one user-chosen image per module.
- Importing or exporting a module definition as JSON. The storage format should not rule this
  out later.
- Moving a custom module to another phone in the cluster, or replicating it.
- A form in the Android app. The phone lists custom modules as ordinary cards; adding and
  editing happen in the web dashboard only.
- Private registries (login). Only anonymous pulls, as `Oci` supports today.
- A movable library folder (`@storage`). With All Files Access, storage volumes are already
  visible inside every module at their real path.
- Floating tags (`latest`, or no tag). See "Image reference".
- Exposing add/edit through MCP.
- Changing the built-in entries in `apps.json`.

## Anti-goals

- A broken or hand-edited custom definition must never stop built-in modules from loading.
- A custom module must never report "Up to date" without the installed image having been
  compared with the wanted one (repository rule in `AGENTS.md`).
- No per-app `if (app.id == ...)` branches. Custom modules go through the same code paths as
  catalog modules; differences are data.
- No new third-party dependency.

## Constraints

Found in the code as it is today:

- All module consumers read `Apps.catalog` (`Apps.kt:91`), currently loaded once per `Apps`
  instance from the APK asset. `Dashboard`, `AppsActivity`, `FileBrowser` and `Domains` hold a
  long-lived instance; `ServerService` builds a fresh one per job.
- There is no network isolation. Every module shares the phone's loopback and ports. A process
  listens on the port its image chose; Homedroid cannot map it to another port.
- The bundled proot (Termux fork 5.1.107.95, `native/build-proot.sh`) has a `-p` option: binds
  and loopback connects to ports below 1024 are shifted up by 2000 (80 becomes 2080). The
  offset is fixed. Homedroid does not use this option yet. **Not yet verified under Homedroid's
  patched proot and seccomp mode.**
- There is no process isolation. An image runs as the Homedroid app user and can read other
  modules' data and Homedroid's own files. Deployments already give dashboard users the same
  power, so this feature does not widen what a dashboard user can do.
- `Oci.pull` already downloads the image manifest and config before the layers (`Oci.kt:45-59`).
  The config holds `ExposedPorts`, `Volumes`, `Env`, `Entrypoint`, `Cmd`, `WorkingDir`.
- `Oci`'s network code is built for a background job, not a request thread: 429/5xx responses
  sleep up to 300 s, five times (`Oci.kt:140-146`), and the token request has no timeout
  (`Oci.kt:158`). The dashboard serves requests from a fixed pool, and the cluster proxy stops
  reading after 120 s (`Cluster.kt:313`).
- Every service is launched as `proot ... /usr/bin/env -i K=V ... argv` inside the image's root
  filesystem (`Alpine.kt:57-58`). An image without `/usr/bin/env` (scratch, distroless, a single
  static binary) cannot start. Neither manifest nor config reveals this.
- Module data under `files/appdata/<id>/` is not covered by any root of the file browser or the
  database browser (`FileBrowser.kt:62-78`, `Databases.kt:51-55`).
- Built-in modules declare only their UI port. Their internal ports are hardcoded in run scripts
  in `apps.json` (adguard: 1053, 8443, 8853; fireshare: 5010; immich: 5432, 6379; romm: 3306,
  6380, 5095; syncthing: 22000).
  The manifest holds each layer's compressed size and, for multi-arch images, the platform list.
- The `oci` update driver works offline: it compares the ref stored at pull time
  (`.homedroid-image-meta.json`) with the ref in the module definition. `installApp` skips a
  pull when they match.
- Service binds accept any host path (`Services.kt:33`, the `else -> host` branch). That is fine
  for the built-in catalog and must not be reachable from user input.
- `Spec` must stay deterministic (`AGENTS.md`): anything generated (ports, passwords) is
  generated once and persisted.
- `GET /api/modules` and `GET /api/overview` are polled every 5 s and must not do network I/O.

## Approaches considered

**A. Custom modules next to the built-in catalog (chosen).** The dashboard form saves the
user's input to a file in app data. `Apps.catalog` becomes the built-in list plus custom
definitions translated into the same `AppDef`. Everything that works on `AppDef` works
unchanged. New work is the form, the image pre-check, storing and validating input, and port
handling.

**B. Image as a third source for Deployments** (`source: "image"` beside `git` and `upload`).
Gives deploy hooks and cluster replication, but a deployment is one process with no extra
services, no update status and no data-folder handling. The database option would mean
rebuilding what modules already have.

**C. Paste an `apps.json` fragment in the dashboard.** Fastest to build and most flexible, but
not usable by non-developers, which is the point of the feature. It can come later as
import/export on top of A.

The owner picked **A**: custom modules behave the same as built-in ones everywhere, and most of
the machinery exists.

## Design

### What the user sees

Modules page, new button **Add image** in the header. It opens a dialog with two steps.

Step 1, one field:

```
Image   [ ghcr.io/louislam/uptime-kuma:1.23.16        ]   [ Check ]
```

**Check** asks the phone to inspect the image (no layers downloaded). Possible results:

- Refused, with the reason: no variant for this phone's CPU; image not found or needs a login;
  the reference has no version tag or uses `latest`.
- Accepted: step 2 opens, pre-filled.

Step 2, pre-filled and editable:

```
Name            [ Uptime Kuma            ]      Download ≈ 180 MB
Port            [ 3001 ]                        (from the image)
                [x] Has a web page (show the Open button)
Data folders    /app/data                 [x]   (from the image)   [+ Add folder]
Environment     KEY = value rows                                   [+ Add variable]
Database        ( ) None  ( ) PostgreSQL  ( ) MariaDB
Cache           [ ] Valkey (works with Redis clients)
▸ Advanced      Start command (replaces the image's entrypoint and command;
                leave empty to use the image's own)

⚠ This image listens on port 80. Homedroid will run it on port 2080.
                                              [ Cancel ]  [ Add and install ]
```

- When a database or cache is chosen, the dialog lists the placeholders the user can put in
  environment values, with a copy button each (see "Placeholders"). Apps name their database
  settings differently, so Homedroid cannot fill these in by itself.
- **Add and install** saves the definition and starts the normal install job. If the install
  fails, the module stays in the list as "not installed" so the user can edit and retry.

On the Modules page a custom module is an ordinary card with a **Custom** badge, the image
reference under the name, and two extra actions: **Edit** and, when it is not installed,
**Delete** (removes the definition and its data folder, after confirmation). Module cards have
no menu today (`dashboard.html:3470-3476`); how the two actions are placed on the card is the
builder's call.

**Edit** opens step 2 with one more field at the top: the image reference.

In the Cluster placement table (`dashboard.html:4675-4683`), which uses the first online phone's
module list as the catalog for all phones, **Move** and **Install on…** are hidden for custom
entries.

### Image reference

- Accepted: `[registry/]repo:tag` and `[registry/]repo@sha256:...`, parsed the way `Oci` parses
  them today (Docker Hub default, `library/` for one-part names).
- Refused: no tag, or the tag `latest`. Reason: the offline `oci` driver would report such a
  module as up to date forever, which breaks the "never report current unverified" rule. The
  refusal message tells the user to pick a version tag and shows an example.
- Update flow for custom modules: the user edits the reference in the Edit form. A changed
  reference is inspected again before it is saved (same refusals as step 1). Saving then starts
  the normal update job at once, so the new image and any other changes made in the same edit
  take effect together; the button reads **Save and update**. If the job fails, the stored ref
  no longer matches the installed one, the existing `oci` driver reports `outdated`, and the
  normal Update button retries. No new update driver.

### Stored definition

One file in app data, `custom-apps.json` under `Paths.root`, holding a list of definitions.
A definition is the form's input, not a full `AppDef`:

| Field | Meaning |
| --- | --- |
| `id` | `custom-` + `[a-z0-9]{1,32}`, derived from the name at creation, unique, never changes |
| `name` | Display name |
| `image` | Image reference |
| `port` | Port the app listens on, as the image declares it (may be below 1024); absent for a module with no listener (a bot, a worker) |
| `web` | Whether the port serves a web page: shows the Open button and allows the module as a domain target. Always false without a port |
| `volumes` | Guest paths that must persist |
| `env` | Variables the user set (not the image defaults) |
| `command` | Optional start command override, stored as an argument list. It replaces both the image's entrypoint and command (the meaning of `ServiceDef.run`). The form takes one line and splits it with a small quote-aware splitter in `CustomAppsCore` |
| `db` | Absent, or kind (`postgres` / `mariadb`), recipe major version, assigned port |
| `cache` | Absent, or `valkey` with its assigned port |

Rules:

- Written atomically (temp file, then rename), only after validation.
- Validated again on load. An invalid definition is skipped and logged; an unreadable file
  yields no custom modules. Built-in modules always load.
- Ids have no hyphen after the prefix, so one module's service names can never be a prefix of
  another's (`MainActivity.kt:608` matches services by `"<id>-"`).
- `custom` is reserved and cannot collide with a built-in id (no built-in id starts with
  `custom-`; a test asserts this for the catalog).

### From definition to `AppDef`

A pure function in a new `CustomAppsCore.kt` (no Android imports) turns a definition into the
same structure `Apps.parse` produces:

- `images`: `server` = the user's image; plus `db` = the recipe's pinned image when a database
  is chosen.
- `services`: the database (if any), the cache (if any), then `server`.
- `server` binds: each volume maps to `@data/files/<name>`, where `<name>` is derived from the
  guest path (`/app/data` becomes `app-data`). Keeping user volumes under one `files` folder
  separates them from `.secret` and from database data (see "Files access"). User input can never produce a host path outside the
  module's data folder: only `@data/...` binds are generated.
- `server` run: the image's own entrypoint and command unless `command` is set.
- `update`: `{ "kind": "oci" }`.
- `arches`: empty (the pre-check already matched this phone; a wrong arch fails at pull with the
  existing message).
- `size`: from the manifest's layer sizes, stored with the definition at check time.
- `install`: `true`, or `apk add --no-cache valkey` when the cache is chosen.
- `description`: empty; the UI shows the image reference instead.
- `openable`: the definition's `web`. A module without a port gets `openable: false`; the
  builder checks every consumer of `AppDef.port` (dashboard card, Domains, Tailscale routes,
  phone app) so a port-less module is never offered as a target.

`Apps.catalog` returns built-in + custom. Long-lived `Apps` holders must see a newly added or
edited module without an app restart; the built-in part stays parsed once. Holders today:
`Dashboard`, `AppsActivity`, `FileBrowser`, `Domains`, `Mail`, `Databases`, and the lazy catalog
in `MainActivity.kt:595`.

### Files access

Chosen by the owner after the builder review: a custom module's data folders are visible in
Files.

- `AppDef` gets an optional field naming a folder inside the module's data folder that the file
  browser may show. The custom derivation sets it to `files`. `FileBrowser.roots()` adds one
  root per installed module that has the field, labelled with the module name. No per-app
  branch; built-in modules simply do not set it.
- The root is `appdata/<id>/files`, so `.secret` and the database and cache data folders, which
  are its siblings, are outside it. Nothing has to be hidden by name.
- Root ids must match the pattern MCP's file tools accept (`^[a-z0-9]{1,40}$`,
  `McpCore.kt:69-72`), so the root id is the module id without its hyphen. The roots are
  readable through MCP like every other file root; the dialog's trust sentence covers this.
- The database browser builds on the file roots (`Databases.kt:51-55`), so SQLite files in
  these folders become browsable. `Databases.owners()` must map each such root to the module's
  services, so that writing is refused while the module runs, as for other apps.
- Files can be changed while the module runs, as in every other root. A module that only reads
  its config at start needs a restart from its card; the guide says so.

### Ports

- **Declared port** is what the image listens on. **Effective port** is what Homedroid shows,
  opens and proxies to: the declared port, or declared + 2000 when it is below 1024.
- For a module whose declared port is below 1024, its `server` service is started with proot's
  `-p`. This is a new optional flag on `ServiceDef` and `Alpine.command`; it is off for every
  existing module, so no existing `Spec` changes.
- At save time the effective port, and any database/cache port, must not be used by: a built-in
  catalog module's UI port (installed or not), a hand-kept list of the internal ports built-in
  modules use (see Constraints; a test keeps it in step with `apps.json` where it can), a
  deployment, another custom module, or Homedroid's own listeners. In addition the port is
  probed on the phone (as `Dashboard.portFree` does) unless the module itself is running.
  Otherwise the save is refused, naming who has the port when known. Many apps let the port be
  changed with an environment variable; the message says so.
- Only the chosen port is checked. An image's other exposed ports are not managed; with `-p`
  every low port the image binds is shifted, not only the chosen one. The guide says so.
- Database and cache ports are picked by Homedroid at creation from a fixed range, checked
  against the same list, and stored in the definition. They never change afterwards.

If `-p` turns out not to work under Homedroid's proot build (see "To verify first"), the
fallback is to refuse declared ports below 1024 with a clear message. The rest of the design is
unaffected.

### Database and cache recipes

Shipped as data in a new asset (templates in the same shape as a `services` entry), based on
the recipes that already run in the catalog:

- **MariaDB**: the `romm` recipe (image `mariadb:11.4.8`, the wrapper that survives Android's
  `localhost` hostname, `--bind-address=127.0.0.1`, small buffer pool), plus `--port`.
- **PostgreSQL**: the `immich` recipe adapted to the official `postgres` image (`sysvipc`,
  `dynamic_shared_memory_type=mmap`, `listen_addresses=127.0.0.1`, scram auth, the `pg_hba.conf`
  tightening), plus the port. The exact pinned tag is chosen during implementation after it has
  run on the emulator. If the official image does not run, fall back to the image `immich`
  already uses (proven, larger); if that cannot be made generic either, ship MariaDB and Valkey
  only and say so in the form.
- **Valkey**: the `immich`/`romm` recipe (Alpine package, password file, loopback only), with
  its own data folder and port.

Each recipe: one database, one user, the module's generated secret as password
(`Apps.secret`), data under `@data/`. The definition stores the recipe's major version, so a
later Homedroid release can bump a minor version (the module then shows `outdated` and updates
normally) but never silently moves an existing data folder to a new major version.

The built-in `immich` and `romm` entries are not changed.

### Placeholders

Usable in environment values of the user's image, replaced when the `AppDef` is derived:

`{{db.host}}` `{{db.port}}` `{{db.name}}` `{{db.user}}` `{{db.password}}` `{{db.url}}`
`{{cache.host}}` `{{cache.port}}` `{{cache.password}}` `{{cache.url}}` and the existing
`{{secret}}`.

Passwords resolve through the existing `{{secret}}` mechanism in `Services.kt`, so they are
never written into the definition file. A placeholder for something not chosen (for example
`{{db.url}}` without a database) is a validation error at save time.

### Pre-check

A new `Oci` operation that fetches only the manifest (and index) and the config blob, and
returns: whether a variant for this phone's CPU exists, exposed ports, volumes, image
environment, entrypoint and command, and total compressed layer size.

It runs on a dashboard request thread, so it must be bounded: an overall deadline of about 20 s,
a timeout on every request including the token request, and no long retry sleeps (a 429 or 5xx
becomes a "try again later" refusal). `Oci.pull`'s behaviour for install jobs does not change.

Outcomes, sent to the dashboard as codes the page translates (the pattern `BatteryGuardCore`
uses), with English text as fallback:

- Refuse: no matching CPU variant; not found; authentication required; network error;
  unsupported layer type; bad reference; floating tag.
- Warn: declared port below 1024 (will be shifted); no exposed port (user must type one);
  several exposed ports (first TCP one pre-selected); no volumes declared (data would not
  survive an update unless the user adds a folder); the entrypoint is `/init` (an init system
  such as s6-overlay, used by all LinuxServer images, which expects to be process 1 and
  probably will not start; the warning suggests setting a start command).

One certain failure cannot be seen before the download: an image without `/usr/bin/env`. After
the pull, the install step checks for it (for any image, not per app) and fails the install with
its own clear message instead of leaving a module that crashes on start. The message is English,
like all job output (`docs/i18n.md`). Making such images
run is a later improvement.

The suggested name comes from the last part of the repository name.

### API

All under the dashboard's existing authentication, placed before the generic
`/api/modules/<id>/<action>` route:

| Call | Does |
| --- | --- |
| `POST /api/modules/custom/inspect` | Pre-check an image reference. Does network I/O; not polled. |
| `POST /api/modules/custom` | Validate, save a new definition, start the install job. |
| `GET /api/modules/custom/<id>` | The stored definition, for the edit form. |
| `POST /api/modules/custom/<id>` | Validate and save changes, then `ServerService.reconcile`. |
| `POST /api/modules/custom/<id>/delete` | Only when not installed: remove definition and data folder. |

`GET /api/modules` adds `custom: true` and `image` to custom entries and stays free of network
I/O. Install, update, enable, disable, remove and clear use the existing module actions.

Editing:

- Changing env, volumes or command changes the derived `Spec`; reconcile restarts only that
  module. Name and port do not enter a `Spec` (the port only when it crosses 1024); for those
  the save triggers the domain sync, not a restart.
- Changing the image reference re-inspects it (network I/O in this call only then), saves, and
  starts the update job (see "Image reference").
- Database kind and cache cannot be changed after creation (the data folder belongs to one
  engine). The form shows them read-only when editing.
- Removing a volume from the list does not delete its folder; "Clear data" and "Delete" do.

### Trust and safety

- Adding an image is running code as Homedroid. The dialog says so in one sentence before
  **Add and install**: the image is not reviewed by Homedroid and can read the data of other
  modules on this phone.
- New endpoints require the same authentication as deployments. They are not exposed over MCP.
- Validation at the API boundary and again at load: id shape, name length, reference syntax,
  port range, absolute normalized guest paths without `..`, env key syntax, size limits on
  every field and on the number of volumes and variables.
- The inspect call contacts, over HTTPS, the registry named in the reference
  (`registry-1.docker.io` for Docker Hub), the token service that registry points to, and any
  host the registry redirects a blob download to, exactly as a pull does today. It sends nothing
  about the device or user.
- Environment values may hold secrets the user typed. They are stored in app-private storage
  like deployment env, and returned only to an authenticated dashboard session.

### Tests

Following `AGENTS.md`:

- `CustomAppsCoreTest.kt`: validation (accept and reject cases, limits), definition to `AppDef`
  (binds only under `@data`, service order, placeholders, ports, low-port flag), port conflict
  detection, load of malformed and legacy files, id rules.
- `Oci` inspect: parsing of manifests, indexes and configs from fixtures (single-arch,
  multi-arch, missing arch, no ports, no volumes).
- `Apps`: built-in + custom merge, a broken custom file leaves built-ins intact.
- File roots: a custom module's root covers `files` only; `.secret` and database folders are
  not reachable through it, including through `..` and symlinks (the browser's existing rules).
- `tests/dashboard-mock/` and `tests/dashboard-mock.test.cjs`: the new endpoints.
- `tests/dashboard-redesign.test.cjs` (or a new `tests/custom-modules.test.cjs`): rendering of
  the dialog, the badge, edit/delete actions, error-code translation, catalogue parity.
- A catalog test asserting no built-in id starts with `custom-`.

Runtime behaviour (pulling, proot, the database recipes, `-p`) can only be confirmed on an
emulator or phone and is reported separately from the automated tests.

### Docs

README section and site copy (English and PT-BR) describing the feature and its limits;
`docs/i18n.md` coverage table; a short guide under `docs/guides/` with the list of things that
commonly stop an image from running (needs real root, init systems such as s6-overlay, fixed
low ports when two modules want the same one).

## To verify first

Three things the design relies on that have not been run. Each is a short emulator check and
should come before the code that depends on it:

1. proot `-p` under Homedroid's patched build and seccomp mode: a process binding port 80 is
   reachable on 2080.
2. The official `postgres` image starts under proot with the adapted recipe on a non-default
   port.
3. MariaDB and Valkey recipes on non-default ports.

Note, 2026-12-10: none of the three checks has run yet. For check 1, the implementation took
the documented fallback: custom modules refuse ports below 1024 (`port_low`), so no `-p` remapping
is used. The emulator run of the plan's Task 9 Step 4 has not been done either.

## Order of work

1. Single image without database: storage, `CustomAppsCore`, catalog merge, inspect, API,
   dialog, card, edit/delete, ports, tests, docs. Usable on its own. Volumes already use the
   `files` folder layout, so step 2 needs no data migration.
2. Files access: the file root, database-browser ownership, tests.
3. Database and cache recipes, placeholders, their form controls and tests.

## Left to the builder

- How long-lived `Apps` holders notice a changed definition file.
- The port range for databases and caches, and how Homedroid's own listener ports are listed.
- Field size limits and the exact naming of data folders derived from guest paths.
- File and function layout beyond `CustomAppsCore.kt` and the recipe asset.
- Dialog markup and styling, within the dashboard's existing components.
- The exact PostgreSQL tag, after the emulator check.

## Decisions made by the author, for the owner to check

These were not discussed and are proposals:

1. `latest` and tag-less references are refused; updating means editing the tag.
2. No movable library folder in the first version.
3. Database kind and cache are fixed after creation.
4. Deleting a definition also deletes its data folder (after confirmation).
5. Ports below 1024 are shifted by 2000 via proot `-p`, with refusal as fallback.
6. The phone app shows custom modules but has no form.
7. The built-in `immich` and `romm` recipes are copied, not refactored into shared templates.
8. One SQL database plus optional Valkey per module, not several databases.

Added after the builder review:

9. Images without `/usr/bin/env` (scratch, distroless) are not supported in the first version;
   the install fails with a clear message.
10. An `/init` entrypoint (s6-overlay, LinuxServer images) gives a warning, not a refusal.
11. The port is optional; a module without one has no Open button and cannot be a domain target.
12. Changing the image reference in Edit starts the update at once.
13. "Start command" replaces entrypoint and command together.

Decided by the owner after the builder review:

14. Custom modules' data folders are shown in Files, built as its own step after the first
    working version.
