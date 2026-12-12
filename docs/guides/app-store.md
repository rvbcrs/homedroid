# The app store

The **App store** tab of the **Modules** page in the web dashboard lists apps you can install
without writing or pasting anything. Pick a tile, check it, install it. Under the hood, every
store app is a `docker-compose.yml` recipe. Homedroid turns it into a compose module, exactly as
if you had pasted the file into the **Compose** tab of **Add image**. See the
[compose guide](compose-modules.md) for what that means: one card, one install, one set of
logs and one update status.

Homedroid does not run Docker. It unpacks each image and starts its program through the sandbox
it uses for its other modules (`proot`, no root needed).

## Labels

Each tile carries one label:

- **Tested**: an app from Homedroid's own store, with a recorded test on this phone's processor
  type (ABI). Someone installed the recipe exactly as shipped, completed its first-run setup
  and checked that its data survived a restart.
- **Homedroid**: an app from Homedroid's own store that has passed the import checks but has not
  been tested on this phone's ABI.
- **External**: an app from a store you added. Its tile shows the store's name instead of a
  label. It only passed the import filter below. Homedroid never claims that it works. Check
  it, read the report and expect to adjust some.

A tile that shows **Installed** is already on the phone. Selecting it goes to its module card.

## What is in the own store today

Recipes tested on an arm64-v8a Android 13 emulator (2026-12-12), each installed through the
store, with first-run setup done and its data kept across a restart:

- Uptime Kuma 2.5.13
- Vaultwarden 1.37.5. Its web vault needs HTTPS, so open it through a Homedroid domain. The
  test created an account through the Bitwarden API, not through the web page.
- Gitea 28.4.0 with PostgreSQL 18.7
- Forgejo 14.0.5

These recipes were not tested on a physical phone. An x86_64 or 32-bit phone shows them
with the **Homedroid** label until a test for that ABI is recorded.

## Add a store

1. Open **Modules**, select the **App store** tab and select **Sources…**.
2. Enter the https address of a CasaOS app store, or tap one of the five suggestions to fill
   it in. A store can be:
   - a GitHub repository URL (Homedroid fetches its `tar.gz` archive),
   - a `.tar.gz` archive URL,
   - a `.zip` archive URL, or
   - an `index.json` URL.
3. Select **Add store**. The dialog closes and the page's job box shows the import. Its result
   says how many apps were kept and how many were skipped.

An archive holds one recipe per app at `Apps/<id>/docker-compose.yml` (or `.yaml`), at any
depth. An `index.json` lists apps with a `compose_url` each. Homedroid reads the recipes as
text only. It never runs anything from a store archive.

Suggested stores: **Casa App Store** (the official CasaOS store, as a `.zip` because its
GitHub repository is about 239 MiB), **TMC Store**, **Zima App Store**, **Coolstore** and
**Casa LinuxServer**.

### What the import skips

Each recipe goes through an offline filter. An app is skipped when:

- its `x-casaos.architectures` leaves out this phone's processor,
- the compose check refuses it (the same check as the Compose tab), or
- a service is `privileged`, because privileged apps expect kernel access that `proot`
  cannot give.

An app that is too big for the module limits (a recipe over 64 KiB) is skipped too. An app
whose `compose_url` cannot be downloaded is skipped and counted. The result line lists the
counts: not for this processor, refused by the compose check, privileged, too big and could
not be downloaded. Skipped apps are not listed one by one.

Measured on an Android 13 arm64-v8a emulator, 2026-12-12:

| Store | Apps | Kept | Skipped | Time |
| --- | --- | --- | --- | --- |
| Casa App Store (`https://casaos.app/store/main.zip`) | 183 | 136 | 26 not for this processor, 9 refused, 6 privileged, 6 too big, 0 download failures | about 4 s |
| Coolstore | 62 | 51 | 9 not for this processor, 1 refused, 1 privileged | about 6 s |

Homedroid shows PNG, JPEG, WebP and SVG icons, recognised by their content, never by the name a
store gives. An SVG is drawn as an image only: it runs no script and loads nothing, and opened on
its own it is served sandboxed. A tile without a usable icon shows the app's first letter. A store
added before SVG icons were supported gets them on its next **Refresh**.

### When an import fails

The job box says why, in the page's language; **Show log** keeps the details in English.
An address that answers with an HTTP error, such as a mistyped repository, is reported as
not a CasaOS app store. A connection that fails or drops is reported as a network error. A
failed refresh keeps the store's previous copy listed and usable. A refresh that cannot fetch
an app's icon in time keeps the icon that app had.

### Limits

| What | Limit |
| --- | --- |
| Download of one archive | 32 MiB |
| Archive after unpacking | 64 MiB |
| One recipe | 64 KiB |
| Apps per store | 2000 |
| Stores you add | 20 |
| One icon | 256 KiB |

Stores load over https only, with at most 5 redirects. An import has a 5-minute deadline.

## Nothing is fetched until you ask

The App store page reads only the phone's local copy. Homedroid fetches a store only when you
select **Add store** or **Refresh**. Downloads send the generic header `User-Agent: Homedroid`
and nothing that identifies you or your phone. Selecting a tile runs the compose **Check**,
which asks the image registries about the images, as the Compose tab always did.

**Remove** takes a store's apps off the page. Modules you already installed from it keep running.

## What a tile does

Selecting a tile that is not installed opens **Add image** on the **Compose** tab, filled from the recipe and checked. Homedroid fills in the
variables CasaOS recipes expect:

| Variable | Value |
| --- | --- |
| `AppID` | the store app id, lower case |
| `PUID`, `PGID` | `1000` |
| `TZ` | the phone's time zone |

Paths under `/DATA/AppData/...` are moved into the module's own data folder. A variable the
recipe uses beyond these stays unset and shows up in the report, as with any pasted compose
file. You can edit the `.env` before installing.

The module name is the store's title, cut to 40 characters, the longest name a module can
have. You can change it before installing.

A CasaOS recipe's `port_map` is the **published host port**. Homedroid pre-selects the
**Open** button's port as the container port behind that published port. Without a
`port_map`, the phone's own suggestion from the check stands.

The same app in two stores gives two tiles. The apps keep what the stores write: titles,
taglines and categories are shown as they are, untranslated.

## Add a recipe to Homedroid's own store

Own recipes live under `app/src/main/assets/app-store/Apps/<id>/docker-compose.yml`, with an
icon at `app/src/main/assets/app-store/icons/<id>.png`.

1. **Choose an app** with a license that lets you ship its recipe, and a public image that
   runs under `proot`. See [Add a docker-compose project](compose-modules.md) for what works.
2. **Pin every image** to an exact version tag (a tag with a `.`, such as `1.37.5`) or to a
   digest. Bare major tags such as `16` and `latest` fail `OwnStoreTest`.
3. **Install and exercise the recipe exactly as shipped**: install it through the store, open
   its UI, finish the first-run setup, do the app's core job with disposable data, restart
   the module and confirm the data persists.
4. **Record the test**, only after step 3, in an `x-homedroid` block:

   ```yaml
   x-homedroid:
     tested: "2026-12-12"
     abis:
       - arm64-v8a
     device: Android emulator (Pixel 6 Pro AVD), Android 13
     notes: What you installed, did and kept after a restart.
   ```

   Do not copy a record from another recipe, and do not write one for something you did not
   run. Bumping an image version means testing again and writing a new date.
5. **Add the icon** only if its license allows redistribution. List it in `THIRD_PARTY.md` and
   `app/src/main/assets/module-icons/LICENSES.txt`.
6. Run `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug` and
   `node --test tests/*.test.cjs`, then open a pull request. State the device and the
   workload, and attach a screenshot of the app running.

A recipe that fails its test stays out of the store.
