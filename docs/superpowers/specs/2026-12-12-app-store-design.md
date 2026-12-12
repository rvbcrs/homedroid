# App store: pick a compose app instead of pasting one

Status: draft for the owner's review, 2026-12-12. Revised after a builder review the same day. Builds on compose modules
(`2026-12-11-compose-modules-design.md`), which is built and merged.

## Intent

Compose modules let a user paste a `docker-compose.yml` and get a working module. That still
asks the user to find a compose file that suits a phone. The owner wants people to be able to
**pick apps** instead: "zodat mensen al apps kunnen kiezen".

The owner's model (2026-12-12):

1. Homedroid keeps **its own app store**: compose recipes known to work on a phone, shipped
   **inside the APK** (owner's choice A), like `apps.json`.
2. A user can add **an external app store URL** (CasaOS-format stores such as the ones the
   owner's other project, Container Studio, offers). Homedroid imports only the apps that can
   run as a module; the rest are left out.
3. The store is reached from the **Modules page** and gets **a whole page** to show apps on
   (owner: "onder het apps tabblad, daar moet hij komen, maar dan moeten we wel een hele pagina
   hebben").

Installing a store app is installing a compose module: the recipe opens in the existing Compose
tab, already filled in, and the existing check, report and Install apply unchanged.

## Goals

- A second view on the Modules page, "App store", as a full page: app tiles with icon, name,
  tagline, category and source; search; category filter; source filter.
- Homedroid's own store ships in the APK, in the CasaOS layout, and is always available
  offline.
- A user can add, refresh and remove external store URLs. Adding or refreshing downloads the
  store once, checks every recipe offline, and keeps only the recipes that pass.
- Two labels, never mixed up: **Tested** (own store, verified on a phone or emulator) and the
  external store's name ("can be installed": passed the offline check, not tested).
- Choosing an app opens the Compose tab of the Add dialog with the recipe and a generated `.env`
  filled in. Nothing installs without the user pressing Install there.
- All new dashboard copy localized from the first change (English, PT-BR, Arabic).

## Non-goals (first version)

- The Android app library (`AppsActivity`). The store is a dashboard feature, like the Compose
  tab it feeds. (Builder's note: parity rules in AGENTS.md cover module statuses, which do not
  change here.)
- Store updates of installed apps. Once installed, a store app is an ordinary compose module:
  its compose text is the source of truth and its images follow the existing pin/follow rules.
  A newer recipe in a store does not touch it.
- Ratings, screenshots, long descriptions, install counts.
- Formats other than CasaOS (Umbrel, Runtipi, Portainer templates, Cosmos).
- Private stores (authentication), store signing.
- Automatic refresh of external stores.

## Anti-goals

- **No background network traffic.** AGENTS.md: never contact external services on behalf of
  uninstalled apps. External stores are fetched only when the user adds or refreshes one. The
  own store needs no network at all. Opening the store page never makes a request outside the
  phone.
- **The browser never loads anything from a third party.** Icons of external apps are fetched
  by the phone during import and served by the phone; the dashboard only talks to the phone.
- **Never claim an app works when it was only checked.** "Tested" is reserved for own-store
  recipes with a recorded test.
- **Never run anything from a store archive.** Recipes are read as text in memory; no archive
  path, link or script touches the disk except the recipe text and icons the importer writes
  under the store's own folder.
- No per-app special cases in Kotlin (`if (app.id == ...)`). Needs of specific images go in
  `compose-adaptations.json`, as today.

## Constraints

- Android SDK and Kotlin stdlib only. No tar or YAML library: gzip via `java.util.zip`, a small
  tar reader (512-byte headers, regular files only), YAML via the existing `YamlCore`.
- Pure logic (index parsing, tar reading, recipe filtering, `.env` generation) in a `*Core.kt`
  with JVM tests; the Android/HTTP side stays thin.
- `GET /api/modules` and `GET /api/overview` stay non-blocking; store endpoints are separate and
  never polled.
- Dashboard: single file, no build step; keep the `// ----` section markers; mock API parity in
  `tests/dashboard-mock/`; `node:vm` render/action tests.
- Update checks and store downloads carry no identifying metadata: the generic
  `User-Agent: Homedroid`, as `Oci` already sends.
- Limits, as Container Studio uses and proven sane: archive download ≤ 32 MiB, expanded ≤ 64 MiB,
  one recipe ≤ 64 KiB (the compose module's own `MAX_COMPOSE`), all recipes of one store ≤ 16 MiB, ≤ 2000 apps per store, ≤ 20 external
  stores, icon ≤ 256 KiB.

## The CasaOS store format (what is read)

A store is either:

- **an archive**: a `.tar.gz` or a `.zip` (a GitHub repository URL is turned into its
  `codeload.github.com/<owner>/<repo>/tar.gz/refs/heads/<branch>` archive, or `HEAD` when no
  branch is given), containing `Apps/<id>/docker-compose.yml` (or `.yaml`, `apps/` accepted,
  at any depth) for each app; or
- **an index**: a `index.json` with `apps: [{id, title, tagline, category, architectures, icon,
  compose_url}]`, where `compose_url` and `icon` resolve against the index URL (or `base_url`).
  Each `compose_url` is downloaded once during import.

Per app, the top-level `x-casaos` block gives `title`, `tagline`, `category`, `icon`,
`architectures`, `main` (main service), `port_map` and `scheme`. Localized values are objects
(`{en_us: ..., ...}`): take `en_us`/`en_US`/`en`, else the first value. The dashboard shows the
store's text as is, untranslated (user data, not UI copy).

Homedroid's own store uses the archive layout, unpacked, under
`app/src/main/assets/app-store/Apps/<id>/docker-compose.yml`, with its icons under
`app/src/main/assets/app-store/icons/<id>.png` (bundled, licensed as `module-icons/` are, listed
in `THIRD_PARTY.md`). An `x-homedroid` block in each own recipe records the test:
`{tested: "<date>", abis: ["arm64-v8a"], device: "<emulator or phone, Android version>", notes}`;
a recipe without it is a test failure in CI.

## What "can run as a module" means (the import filter)

For each recipe, offline, with no registry call:

1. Parse it with `ComposeCore.project(compose, files, arch)` for the phone's ABI, with the
   generated `.env` (below) as `files[".env"]`.
2. Keep it when the project has **no refusal**, and
3. `x-casaos.architectures`, when present, includes the phone's architecture (`arm64`, `arm`,
   `amd64` for the x86_64 emulator), and
4. no service sets `privileged: true` (privileged apps expect kernel access proot cannot give),
   and
5. it passes the same input validation as the Compose tab's Check (`ComposeAppsCore`: compose
   ≤ 64 KiB, `.env` ≤ 16 KiB, names), so no imported tile fails before its first Check.

Warnings and infos (ignored keys, `cap_add`, `devices`, rerooted host paths) do not exclude an
app; the user sees them in the Compose report as today.

The import result is shown after adding or refreshing: "Imported 212 of 380 apps. 168 skipped:
94 not for this processor, 51 refused by the compose check, 23 privileged, 0 could not be
downloaded." Skipped apps are not
listed individually in the first version.

## CasaOS variables (the generated `.env`)

CasaOS recipes use variables CasaOS fills in. Homedroid generates a `.env` beside the recipe
(the user sees and can edit it in the Compose tab):

| Variable | Value |
|---|---|
| `AppID` | the store app id (lowercased, `[a-z0-9-]`) |
| `PUID`, `PGID` | `1000` |
| `TZ` | the phone's time zone id |
| `DATA` / host paths under `/DATA/AppData/...` | left as is: the compose reader already reroots absolute host paths into `@data` (`host_path_rerooted`) |

Variables the recipe uses beyond these stay unset and show up as `var_unset`, as with any
pasted compose file.

## The page

The Modules page gets two tabs at the top, hash-routed like the Deployments tabs:
`#modules` (today's list, unchanged) and `#modules/store`.

```
Modules  |  App store
─────────────────────────────────────────────────────────────
[Search apps…]   [All categories ▾]   [All sources ▾]   [Sources…]

┌────────────┐ ┌────────────┐ ┌────────────┐ ┌────────────┐
│ [icon]     │ │ [icon]     │ │ [icon]     │ │ [icon]     │
│ Uptime Kuma│ │ Vaultwarden│ │ Gitea      │ │ Jellyfin   │
│ Monitoring │ │ Passwords  │ │ Git server │ │ Media      │
│ ✓ Tested   │ │ ✓ Tested   │ │ ✓ Tested   │ │ BigBear    │
└────────────┘ └────────────┘ └────────────┘ └────────────┘
```

- A tile shows icon, title, tagline (one line), category and the label (**Tested** or the
  store's name). An app already installed from the store shows **Installed** and opens its module
  card instead.
- Clicking a tile opens the Add dialog on the Compose tab, filled in: module name = title,
  compose = recipe, `.env` = generated, and runs **Check** automatically. From there everything
  is the existing compose flow.
- **Sources…** opens a dialog: the own store (always on, not removable), the external stores
  with app count, last refresh and Refresh / Remove, and an **Add store** field for a URL.
  Below the field, the suggested stores from Container Studio's list (Casa App Store,
  BigBearTechWorld, TMC Store, Zima App Store, Coolstore, Casa LinuxServer) as one-click fills of
  the URL field. Suggestions are text only: nothing is fetched until the user presses Add.
- Adding or refreshing runs as a job (`Jobs`), with progress and the import summary at the end.
- Empty states: no external stores ("Add a store to see more apps"), no search results.

## API

Under `/api/store`, never polled:

- `GET /api/store` → `{sources: [{id, name, url?, builtin, count, checkedAt?, summary?}], apps:
  [{id, source, title, tagline, category, tested, installed}]}` from disk, no network.
- `GET /api/store/app/<source>/<id>` → `{compose, files: {".env": ...}, title}` for the Compose
  tab.
- `GET /api/store/icon/<source>/<id>` → the icon bytes (own store from assets, external from the
  import cache), long cache headers; a missing icon is 404 and the tile falls back to the first
  letter.
- `POST /api/store/sources` `{url}` → starts an add job; `POST /api/store/sources/<id>/refresh`;
  `DELETE /api/store/sources/<id>`.

Errors carry a `code` the dashboard translates (`store_url_bad`, `store_too_big`,
`store_not_casaos`, `store_empty`, `store_duplicate`, `store_limit`, `store_network`, ...), with
English text as fallback, as the compose API does.

## Storage

External stores live under the app's files dir, `app-store/<source-id>/`: `source.json` (name,
url, checkedAt, summary), `apps.json` (the kept apps' metadata), `recipes/<id>.yml` and
`icons/<id>` (PNG, JPEG, WebP or SVG by content; an SVG is served with `Content-Security-Policy: sandbox; default-src 'none'` and shown only through `<img>`). A refresh writes a new folder
and swaps it in atomically, so a failed refresh leaves the old store intact.

## Approaches considered

1. **Store apps in the existing Modules list**, mixed with the `apps.json` catalog, with a
   source filter. One place to pick from, but hundreds of external apps swamp a list that is
   already long.
2. **A separate sidebar page "App store".** Room for hundreds of apps, but two catalogs in two
   places.
3. **A third tab "Store" in the Add image dialog.** Smallest to build, but hidden behind a
   button named "Add image", in a narrow dialog.

**Chosen (owner, 2026-12-12):** the store lives under the Modules page, as a full page: a second
tab on the Modules page. It keeps one place for apps (Modules) and gives the store a whole page.
The own store goes in the APK (owner's choice A over a separate GitHub repository, which would
add hosting, ownership and network fetches).

## First own-store recipes

The apps that passed the compose acceptance on the emulator (Android 13, arm64), recorded in
`x-homedroid`: Uptime Kuma 2, Vaultwarden, Gitea with PostgreSQL, Forgejo. Immich was only
checked, not installed, and stays out until tested. More recipes are added the same way: test
on a phone or emulator, record it, add the recipe.

## Left to the builder

- The tar reader's exact shape, the HTTP fetch helper (reuse `Oci.connect`'s style), the job
  wiring.
- Tile grid CSS, reusing the dashboard's card styles; RTL in Arabic.
- How the Compose tab is filled from the store (reusing the edit form's fill path is expected).
- Whether `installed` is matched by a recorded store origin in the compose module (preferred:
  store a `storeApp: "<source>/<id>"` field on the compose module when it is created from the
  store) or by name.

## Decisions after the builder review (2026-12-12)

All are the designer's calls; the owner can overrule any of them.

1. **Own-store test records are earned, not copied.** The plan ends with an emulator task that
   installs each own recipe exactly as shipped (Uptime Kuma 2, Vaultwarden, Gitea with
   PostgreSQL, Forgejo), opens its UI, restarts it, and only then writes its `x-homedroid`
   record. A recipe that fails stays out of the store. The compose acceptance of 2026-12-11 is
   evidence the apps can work, not a record for the shipped text.
2. **"Tested" is per ABI.** `x-homedroid.abis` lists the ABIs a recipe was tested on. On a phone
   whose ABI is listed, the tile says **Tested**; on another ABI, an own recipe that passes the
   import filter shows the label **Homedroid** (checked, not tested there).
3. **Cluster:** store calls follow the same `at` (target phone) as the Add dialog. Each phone
   has its own external sources, its own ABI filter and its own installed state. The own store
   is the same on every phone of the same APK version.
4. **External import, failures and limits:**
   - a failed `compose_url` fetch skips that app, counted as "could not be downloaded"; the
     import fails as a whole only when the index or archive itself cannot be read, or when no
     app is kept;
   - a missing or failed icon is not an error: the tile shows the first letter;
   - HTTPS only, at most 5 redirects, the generic `User-Agent: Homedroid`, 4 downloads in
     parallel, a 5-minute deadline for the whole import (it runs as a job, so the dashboard
     request returns at once and no proxy limit applies).
5. **`x-casaos` fields used:** `title`, `tagline`, `category`, `icon`, `architectures` and
   `port_map`. When `port_map` is one of the ports the Check publishes, the Compose tab
   pre-selects it as the Open port (`uiPort`). `main` and `scheme` are not used.
6. **The same app in two stores** is two tiles. Installed state is per `<source>/<id>`. A recipe
   can be installed twice under different names, as any compose file can.
7. **Clicking a tile runs Check**, which contacts registries. That is user-initiated and
   allowed; the "no request outside the phone" rule covers opening and browsing the store page.
8. **`.zip` stores and any-depth recipe paths** (ruling R16). The official CasaOS store is published as
   `https://casaos.app/store/main.zip` (its GitHub repository is about 239 MiB, over the limits),
   so a store may be a `.zip` as well as a `.tar.gz`, and `Apps/<id>/docker-compose.yml|yaml` is
   found at any depth of the archive.
9. **`port_map` is the published host port** (ruling R17; replaces the pre-selection rule in 5).
   Homedroid pre-selects the Open port as the container port behind that published port, not
   the `port_map` number itself.
10. **SVG icons are shown** (owner's decision, 2026-12-12). Most icons of the official CasaOS
    store are SVG. An icon is recognised by its content: an SVG root after at most an XML
    declaration, comments and a DOCTYPE without an internal subset. It is drawn only through
    `<img>` (no script, no fetches) and every icon answer carries
    `Content-Security-Policy: sandbox; default-src 'none'; img-src data:; style-src 'unsafe-inline'`,
    so an SVG opened on its own runs nothing on the dashboard's origin.
