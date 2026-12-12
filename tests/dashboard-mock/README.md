# Dashboard mock server

A dependency-free simulation of the Homedroid phone API for developing and screenshotting `app/src/main/assets/dashboard.html`
without a phone. It never runs commands, sends packets or contacts providers; uploads stay in memory.

```
node tests/dashboard-mock/server.cjs          # http://127.0.0.1:8787, password "demo"
PORT=9000 node tests/dashboard-mock/server.cjs
MOCK_NO_PREFS=1 node tests/dashboard-mock/server.cjs   # behave like an older phone without /api/ui/prefs
```

Serves the dashboard (also on each menu's direct-link path, `/ai`, `/files`, … but never `/mcp`, which belongs to MCP clients), `/vendor`, `/guides` and `/favicon.svg` from `app/src/main/assets` with the phone's CSP, and mocks every `/api` route
the page calls with fixtures from `fixtures.cjs` (mutable, in-memory; metrics vary). Unknown routes are logged and answered with 404 JSON.

Notable endpoints: settings (`sshPort`, `appsDns` validation), `modules/<id>/update`, cluster pairing, Wake on LAN, IPCam, AI, files, terminal
WebSocket, and `GET/PUT/DELETE /api/ui/prefs` (JSON object up to 256 KB; writes need the `X-Homedroid-Request: 1` header and return the saved
object with `updated`).

Direct Share (`/share/`) uses `/api/direct-share/{enter,devices,connect,depart}` for the guest device list and `{create,join,signal,poll,leave}` for pairing. The mock groups devices by same-origin browser requests and mirrors room and presence expiry. Production also checks the client’s directly connected network. Browsers running the mock exchange files directly over WebRTC.

`visual-check.cjs` is optional browser QA (needs a Playwright module and Chrome). `node --test tests/` covers the server shapes.

Console pages (`extras.cjs`): `/api/db` (files, schema, rows, query with 400/408/409 cases), `/api/docs`, `/api/domains` (+ verify, logs), `/api/ddns`, `/api/firewall` (409 on lock-out), `/api/mcp/*` (settings, token, audit, agent with approvals),
deployment `settings`, `token`, `upload`, `pipeline` and `runs`, and `/api/macropads` plus `/api/desktop/*` (the deck is validated with the dashboard's own helper code). `shots.cjs console-` screenshots every one of these pages at desktop and mobile, dark and light.

Mail and Wi-Fi repeater (`extras.cjs`): `/api/mail` follows the Stalwart module (install it through Modules, answer `/api/mail/setup`, it is "starting" for a few seconds, then ready) with `dns`, `check`, `clients`, `accounts` and `certificate`; `/api/repeater` has the switch, permission and settings. The dashboard's own helper code validates the setup. Mock-only: `POST /api/mail/_mock {phase}` and `POST /api/repeater/_mock {state, ...}` jump to a state (the screenshots use them). `shots.cjs console-mail,console-repeater` screenshots every phase.

`GET /api/diagnostics` (also under `/api/nodes/<id>/`) returns the synthetic plain-text report that Settings → Diagnostics copies or downloads: `text/plain` with a `Content-Disposition` attachment named `homedroid-diagnostics-<timestamp>.txt`, laid out like `DiagnosticsCore.format` (app, device, server, modules, job, then each service's last 60 log lines). It needs a login like every other `/api` route.

`GET /api/modules/mosquitto/connection` returns synthetic broker credentials after installation. Module and overview polling show whether connection details are available and omit the credentials.

`/api/modules/custom` simulates the container-image modules: `POST inspect` (fixtures keyed by image reference in `fixtures.cjs`, 400/422 codes), `POST` to add (installs through the module job), `GET <id>`, `POST <id>` to edit and `POST <id>/delete`. Errors carry `{error, code}` (`ref_floating`, `port_taken`, `busy`, `installed`, `not_found`, ...). Custom entries show up in `GET /api/modules` with `custom: true` and `image`. Compose modules use the same calls: `POST compose/check` answers an Immich-like report (`F.composeReport`: a `port_replaced` warning, a `localtime_skipped` note, a `build_only` refusal for a service with `build:` and no image, `env_file_missing` for an env file without text), `POST` with `kind: "compose"` adds one (422 `compose_refused` with the lines while the report refuses), and `GET <id>` / `POST <id>` read and save its texts; their rows carry `compose: true`, no `image`, and one service per report row. The full field validation stays in the JVM tests.

`/api/store` simulates the app store (`AppStore.kt`): `GET store` lists the sources (the own "Homedroid" store first, with Uptime Kuma and Vaultwarden labelled `tested` and Gitea `homedroid`) and every app with its `installed` flag, which is true while a compose module holds `storeApp: "<source>/<id>"` (compose create and edit keep that field, `GET modules/custom/<id>` returns it, and the module's row in `GET modules` carries it, as `Dashboard.kt` sends it). `GET store/app/<source>/<id>` gives `{title, compose, files: {".env"}, storeApp}` (404 `store_app_missing`); `GET store/icon/<source>/<id>` serves a 1x1 PNG with `nosniff` for the first app of an external store and 404 for every other. `POST store/sources {url}` runs an import job (202) that adds the fixture store "BigBear" (3 apps, one with markup in its title, and a `summary`) under a 12 hex id taken from the URL; An address with `nope` in it (for example `https://example.com/nope.zip`) is accepted (202) and its job fails with `store_not_casaos: This address does not hold a CasaOS app store (HTTP 404 from <host>)`, the `<code>: <English text>` error the phone's import job ends with; nothing is added. `POST store/sources/<id>/refresh` runs a job; `DELETE store/sources/<id>` removes the store and its apps. Errors: 400 `store_url_bad`, 409 `store_duplicate`, `store_limit` (20 external stores), `busy`, 404 `store_missing`. All of it also answers under `/api/nodes/<id>/`.
