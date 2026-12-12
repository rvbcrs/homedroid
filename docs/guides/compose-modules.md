# Add a docker-compose project as a module

Most self-hosted apps do not ship as one container image. Immich, Gitea and many others publish
a `docker-compose.yml` with the app, a database, a cache and sometimes a worker, plus a `.env`
file with names, folders, ports and passwords. You can paste such a project into the web
dashboard. Homedroid turns all its services into one module: one card, one install, one set of
logs, and one update status.

Homedroid does not run Docker. It unpacks each image and starts its program through the same
sandbox it uses for its other modules (`proot`, no root needed). Homedroid adapts the compose
file to the phone, so in most cases you can paste the upstream file as it is. For each line it
cannot honour, the report names the line and the reason.

For a single image, see [Add a container image as a module](custom-images.md).

To install a ready-made recipe without pasting anything, see [The app store](app-store.md).

## Add a compose project

1. Open **Modules** in the web dashboard and select **Add image**.
2. Select the **Compose** tab.
3. Paste the project's compose file in the first box.
4. Paste its `.env` file in the second box, if the project has one. If the compose file names
   another file under `env_file:`, a box for that file appears. Paste it there.
5. Select **Check**. Homedroid reads the files, asks the registries about every image and pins
   each image to the exact version it points to now. It downloads no image yet. A check can
   take up to 90 seconds for a project with several large images.
6. Read the report:
   - **Name**: the name on the module card. It defaults to the compose `name:`, else to the
     first service.
   - One row per service, with its pinned image, its download size and "adapted for Android"
     for a known database, cache, Gitea or Forgejo image.
   - One line per port, with the real port it gets on the phone.
   - **Open button**: the published port that the card's **Open** button and domains use. Pick
     **No Open button** for a project without a web page.
   - Notes, warnings and refusals, each tied to a line of the file. A refusal blocks the install.
     Warnings and notes do not.
7. Select **Add and install**. The progress shows in the job panel. When it finishes, the module
   appears with a **Custom** badge and "compose · N services" under its name.

You can add up to 32 custom modules. Image modules and compose modules count together. A compose
module can have up to 8 services. The compose file can be up to 64 KiB, and you can add up to 8
env files of up to 16 KiB each.

## What works as it is

- `${VAR}`, `$VAR`, `${VAR:-default}`, `${VAR-default}`, `${VAR:?message}`, `${VAR:+alt}`,
  nested defaults and `$$`. Values come from the `.env` file you paste only, because the phone
  has no shell environment. The `.env` follows compose's rules: quotes, `#` comments, an
  `export` prefix, and the last copy of a key wins.
- YAML anchors, aliases and merge keys (`<<: *defaults`).
- Service names as host names. A service reaches another one at `database:5432`, `redis:6379`
  and so on. This also works for `container_name`, `hostname`, `links` aliases and network
  aliases. `extra_hosts` entries are added, and `host-gateway` means the phone itself.
- `host:container` ports, `127.0.0.1:host:container`, ranges of up to 16 ports, and container
  ports below 1024. See [Ports](#ports).
- Relative binds (`./library:/data`, also through a variable such as `${UPLOAD_LOCATION}`),
  named volumes and anonymous volumes. See [Where the data lives](#where-the-data-lives).
- `environment` (map or list), `env_file`, `entrypoint`, `command` and `working_dir`, with
  compose's rules.
- `depends_on`: services start in that order. Homedroid does not wait for a service to be
  healthy. A service that starts before its database is ready exits, and the supervisor starts
  it again after a short wait.
- Floating tags such as `release`, `latest` or `16`. Homedroid pins each one to a digest when
  you check the file. See [Update to a new version](#update-to-a-new-version).
- `networks` and `network_mode` (`bridge`, `host`, `service:…`): all services of a module share
  one network.

## What Homedroid adapts

- **Databases and caches.** The official PostgreSQL images (`postgres`, `pgvector/pgvector`,
  `postgis/postgis`, `ghcr.io/immich-app/postgres`, `tensorchord/pgvecto-rs`), MariaDB and MySQL
  get settings that let them run on Android. The report shows "adapted for Android" on these
  services. The PostgreSQL settings were tested on an Android emulator; the MariaDB and MySQL
  settings are not yet tested. If the compose file sets its own `entrypoint` for such a service,
  Homedroid cannot adapt it and warns you. Redis and Valkey are recognised too and marked the same way, but they
  run unchanged. Without a password, the report warns that other apps on the phone can reach the
  cache.
- **PostgreSQL passwords on loopback.** A new PostgreSQL data folder requires a password for
  connections over loopback. If the compose file sets `POSTGRES_HOST_AUTH_METHOD=trust`,
  Homedroid keeps that setting so the project works as upstream wrote it. The report then
  warns: any app on the phone can connect to that database without a password.
- **Gitea and Forgejo.** The images `gitea/gitea`, `docker.gitea.com/gitea`,
  `codeberg.org/forgejo/forgejo` and `data.forgejo.org/forgejo/forgejo` get the environment
  variable `GITEA__git_0X2E_config__core_0X2E_createObject=rename`. Gitea and Forgejo pass it on
  to git, which then renames pushed objects into place. Without it, every push fails with
  `bad pack`, because the sandbox emulates the hard links that git uses for this. A value for
  that variable in the compose file wins. As for databases, an `entrypoint` of your own skips
  the adaptation, and the report warns you. Tested on an Android emulator: Gitea 28.4.0 with
  PostgreSQL 18 (push over HTTP and SSH, and a new repository with a first commit), and
  Forgejo 14 with SQLite.
- **Privilege drops.** Some images drop root with a `setpriv` that fails in the sandbox, for
  example Uptime Kuma 1.23. When Homedroid installs or updates an image, it puts a small wrapper
  in place of the image's own `setpriv`. Each time the program calls `setpriv`, the wrapper
  first tests the image's own one. If the test passes, the image's `setpriv` runs as usual. If
  it fails, the wrapper runs the program as the current user. These images start without an
  `entrypoint:` or `command:` of your own.
- **Ports.** Each service sees the ports from the compose file. Homedroid maps them to real
  ports on the phone. See [Ports](#ports).
- **Absolute host paths.** A bind such as `/srv/media:/media` is kept inside the module's own
  folder, as `files/srv/media`, with a warning. Nothing in a compose file can reach a folder
  outside the module.

## What is refused or ignored

A refused line blocks the install. Remove it, or change it, and check again.

| Refused | Why |
| --- | --- |
| A service with only `build:` | Homedroid cannot build images. Give the service an `image:`. |
| `/var/run/docker.sock` | There is no Docker on the phone. |
| `extends:`, `include:`, `volumes_from:` | Not supported yet. Copy the settings into the file. |
| A service another one waits for with `condition: service_completed_successfully` | The supervisor starts every process again when it exits, so one-shot setup services cannot work. |
| A `platform:` for another CPU | The phone cannot run it. |
| A missing `env_file` or a missing required variable (`${VAR:?message}`) | Paste the file or set the variable. An `env_file` marked `required: false` may be absent. |
| An image the registry cannot find, or one without a version for the phone's CPU | Nothing to install. Only public images work. |
| Two services that publish the same container port to different host ports | One port map cannot send one guest port to two real ports. |
| A `depends_on` loop or a name that is not a service, invalid YAML, YAML tags such as `!!str`, more than one YAML document | The file cannot be read as written. |

Ignored keys get a note or a warning, so you can see what each one means for the project:

- `restart`, `healthcheck`, `user`, `labels`, `logging`, `deploy`, resource limits, `shm_size`,
  `ulimits`, `init`, `tty`, `stdin_open`, `stop_signal`, `stop_grace_period`, `pull_policy`,
  `dns` settings and `x-*` keys: notes. Each service runs once, as the sandbox's fake root, and
  the supervisor restarts it when it exits.
- A stop or restart gives each service 3 seconds to exit, whatever `stop_grace_period` says.
  After that, the service is killed, together with every process it started. A service that
  needs longer to shut down, such as Uptime Kuma, is stopped part way. Databases recover from
  this on their next start.
- `privileged`, `cap_add`, `devices`, `sysctls`, `security_opt`: warnings. The sandbox cannot
  grant them.
- `/etc/localtime` and `/etc/timezone` binds are skipped; the image uses its own time zone data.
  `tmpfs` becomes a normal folder. `:ro` is ignored, so the files stay writable.
- `/proc`, `/sys` and `/dev` binds are skipped with a warning.
- Services with a `profiles:` entry are skipped, as `docker compose up` does by default.
- `network_mode: none` is ignored with a warning: the service shares the module network.
- A `build:` beside an `image:` is ignored; the image is used.
- `replicas` and `scale`: one copy of each service runs.
- Keys Homedroid does not know get a note, so a newer compose file still works.

## Passwords with `{{secret}}`

Many projects ship an `.env` with a sample password, such as Immich's `DB_PASSWORD=postgres`.
Replace it with `{{secret}}`:

```
DB_PASSWORD={{secret}}
```

Homedroid generates one random password per module. When the services start, it puts that
password wherever `{{secret}}` appears in `environment` and `env_file` values, including values
that come from the `.env`. `{{secret}}` is not replaced in `command:`, `entrypoint:`, ports or
any other key: there it stays as the literal text. The database and the app then use the same
password, and nobody has to type it. It uses only letters and digits. Set it before the first
install. A database keeps the password it was created with, so changing `DB_PASSWORD` later
locks the app out of its own database.

## Ports

On Docker each container has its own network. On the phone all modules share one, so Homedroid
maps every port the project uses:

| Port in the compose file | Real port on the phone | Reachable from |
| --- | --- | --- |
| Published, `host:container` | `host`, when the phone can use it. Otherwise a replacement from 21000–21999 | Your network |
| Published, `127.0.0.1:host:container` | As above | This phone, and your tailnet when Tailscale is on |
| Published, container port only (`"3000"`) | A free port from 21000–21999 | Your network |
| Not published: exposed by the image or listed under `expose:` | A free port from 20000–20999 | This phone only (loopback) |

- Inside the module, services still use the ports in the compose file. Immich's server reaches
  its own PostgreSQL at `database:5432`, even while the built-in Immich module also uses 5432.
- A host port is replaced when the phone cannot use it: it is below 1024, another module, a
  deployment or Homedroid uses it, or another app on the phone holds it. The report names the
  owner, for example "Port 2283 is not available (Immich); port 21000 is used instead". The
  Open button, domains and the card use the real port.
- Homedroid stores every real port it assigns. A port does not change on its own, even if the
  port you wanted becomes free later. To get a specific port, write it in the compose file. If
  the phone can use it, Homedroid uses exactly that port.
- Only declared ports are mapped. If a program listens on a port that is neither published,
  listed under `expose:`, nor declared by its image, it binds that port as it is and may clash
  with another module. Add the port under `expose:` on that service.
- Published ports, including replacements, are reachable over Tailscale like every other
  module. This includes ports published on `127.0.0.1`: Tailscale forwards tailnet connections
  to the phone's loopback on every port outside 20000–20999.
- Homedroid's Tailscale refuses tailnet connections to the internal ports 20000–20999 before it
  forwards anything to the phone's loopback: TCP gets a reset, and UDP is dropped. This is
  verified by Go tests; it is not yet checked on a real tailnet.
- The range 20000–20999 is reserved for compose internals. You cannot choose a port in it for a
  module, a deployment or SSH.

Loopback is shared with the other apps on the phone. Keep the passwords of databases and caches
set, as described above.

## Where the data lives

The module's data folder is the compose project folder:

- A relative bind such as `./library:/data` is stored in the module's `files` folder, as
  `files/library`. These folders show up in **Files**, under the module's name, once the module
  is installed. You can upload a project's config file there before you install or after.
- A named volume such as `model-cache:/cache` is stored beside it, in `volumes/model-cache`. It
  survives updates and restarts, but **Files** does not show it.
- An anonymous volume, a container path without a source such as `- /var/lib/app` (or a long
  entry with `type: volume` and no `source:`), gets a volume of its own:
  `volumes/_anon-<service>-<hash>`. The hash comes from the container path, so the same compose
  file always uses the same folder. It survives updates and restarts like a named volume, and
  the report notes each one. **Files** does not show it.
- A named or anonymous volume starts empty. Unlike Docker, Homedroid does not copy what the
  image has at that path into it, so those files are hidden. For example, `- /app/node_modules`
  does not keep the image's own `node_modules` visible.
- The module's secret and the generated hosts file are not shown in **Files** either.

Data that a service writes outside a bind or a volume is lost when its image is updated.

## Update to a new version

- Each image is pinned to a digest when you check the file. "Up to date" means that the pinned
  digest is installed.
- Images written with a tag (`release`, `latest`, `16`, `1.23.16`) are followed. **Check for
  updates** on the Modules page, and the regular background check, ask the registry where each
  tag points now. If a tag has moved, the card shows an update. **Update** pins the new digest
  and downloads it. An image written with a digest (`@sha256:…`) is never followed.
- A known database image on `latest` or without a tag gets a warning: a new major version
  cannot read the old data folder. Pin a major version such as `postgres:16`.

## Edit

Select **Edit** on the card. The Compose tab opens with the stored files. Change them and select
**Check** again before you save.

- An image that you did not change keeps its pin and needs no network. Changing an environment
  value, a port or a bind downloads nothing. **Save** restarts only the services whose settings
  changed; other modules keep running.
- Homedroid keeps each image under the name of the first service, in start order, that uses it.
  If you rename that service, or change `depends_on` so that another service using the image
  starts first, the image moves to a new folder. **Save** then downloads that image again,
  which needs the network.
- A new or changed image reference is pinned when you check. The button then says **Save and
  update**, and only the changed images are downloaded.
- Pasting a newer upstream compose file and saving it is how you move to a new upstream
  release.
- A removed service's image folder is deleted. Its data stays until **Clear data** or **Delete**.

## Remove and delete

- **Remove** uninstalls the module and its images. Its data stays, unless you tick **Also
  delete its settings and database**.
- **Clear data** deletes its data and starts it again like a fresh install.
- **Delete** (on a module that is not installed) erases its files, settings and data. This
  cannot be undone.

## What often does not run

- **Images that need Docker itself**, real root, extra capabilities or devices.
- **Images that start with `/init`**, such as those built on s6-overlay. The report warns you. A
  `command:` or `entrypoint:` that runs the app directly sometimes works.
- **Images without `/usr/bin/env`** (scratch and distroless images). The install stops and names
  the service.
- **Heavy projects.** Each service is a real process on the phone. Machine learning images
  and large databases need several GB of storage and much memory. The report warns about
  large images.

If a module installs but a service does not start, open its log from the **Services** list on
the **Overview** page.

## Trust

Homedroid does not review images. Every service of a compose module runs as the same Android
user as the rest of Homedroid, so it can read the data of other modules on the phone. Add only
projects from authors you trust. The registries named in the file are contacted when you check,
install and look for updates. Homedroid sends them nothing about you or the phone.
