# Add a container image as a module

Homedroid's module list is a fixed catalog. If the app you want is not in it, but it ships
as a container image, you can add that image yourself from the web dashboard. You do not
need to rebuild Homedroid. The new module installs, starts, updates and is removed like any
other module.

Homedroid does not run Docker. It unpacks the image and starts its program through the same
sandbox it uses for its own modules (`proot`, no root needed). Many images work. Some cannot
work this way: see [What often does not run](#what-often-does-not-run).

Only public images can be added. Pick an image that has a version for your phone's CPU
(arm64 on most phones).

If the app ships as a `docker-compose.yml` with a database or a cache, add the whole project
instead: see [Add a docker-compose project as a module](compose-modules.md).

## Add an image

1. Open **Modules** in the web dashboard and select **Add image**.
2. Type the image reference, for example `louislam/uptime-kuma:1.23.16`, and select
   **Check**. Homedroid asks the registry about the image. It downloads nothing yet.
3. Review the form that fills in:
   - **Name**: the name on the module card. You can change it.
   - **Port**: the port the app listens on. Leave it empty for an app that has none, such as a
     bot.
   - **Has a web page**: turn this on to get an **Open** button on the card.
   - **Data folders**: folders inside the image where the app keeps its data.
   - **Environment variables**: settings the app reads when it starts. Variables the image
     already sets are listed but are not copied.
   - **Advanced, Start command**: replaces the image's own entrypoint and command. Leave it
     empty unless the image needs it. Put quotes around an argument that contains spaces.
4. Read any notices. They tell you what the image declares and what probably needs your
   attention, for example an image that lists no data folders.
5. Select **Add and install**. The progress shows in the job panel. When it finishes, the
   module appears with a **Custom** badge.

Use a fixed version, never a moving one. The image must have a tag such as `:1.23.16`, or a
digest such as `@sha256:...`. A name with no tag, or with `:latest`, is refused, so that an
update never happens by surprise.

You can add up to 32 custom modules.

Custom cards have **Edit** and, while the module is not installed, **Delete**.

## Ports

A custom module gets one port.

- Homedroid does not change the port. The app must listen on the port you enter, and that is
  the port you use to reach it.
- Ports below 1024 are not supported yet. If the image listens on one (80 for example),
  you get a notice and the port is refused. Many images let you choose the port with an
  environment variable. Set it, then enter the new port (8080, for example).
- Two modules cannot share a port. If another module, a deployment, Homedroid itself or
  another app on the phone already uses the port, Homedroid refuses the change and names what
  uses it: the module or deployment by its name, "a built-in module" for a port a catalog
  module uses inside, "Homedroid", or "another app on this phone". Pick another port and set
  the matching environment variable.

## Where the data lives

Each data folder you list is kept on the phone, outside the image. It is not lost when you
update or restart the module. When you remove the module, the data stays, unless you tick
**Also delete its settings and database**. See [Remove and delete](#remove-and-delete).

On the phone, the folders sit under the module's own `appdata` folder, in `files`. A folder
`/app/data` is stored as `files/app-data`. You cannot reach this path from other apps on the
phone, but you can reach it from the dashboard:

1. Open **Files**.
2. Pick the location with the module's name. It appears once the module is installed.
3. Browse, upload, download or delete files as in any other location.

Uploading a file here is how you give the app a config file or media. The app sees it at
the matching folder inside the image.

Files shows only the data folders. The module's secrets, which Homedroid keeps next to them,
are not shown. The **Databases** page can read an SQLite file in these folders. It refuses to
write to it while the module is running.

Data that the app writes outside a listed folder is lost when you update the image. If the
card said "The image declares no data folders", add the folders where the app keeps its
data before you rely on it.

## Update to a new version

Select **Edit** and change the tag, for example from `1.23.16` to `1.23.17`. The button
changes to **Save and update**. It downloads the new image and restarts only this module.
The card goes back to **Up to date** when it is done.

If you change the folders, variables or start command, **Save** restarts only this module.
Other modules keep running. A new name or port alone does not restart it: the card and the
domains that point at the module follow the new values. The app must listen on the new port,
so change the variable that sets its port in the same edit.

Homedroid does not look for newer tags on its own. You decide when to move to a new version.

## Remove and delete

- **Remove** uninstalls the module and its image. Its data folders stay, unless you tick
  **Also delete its settings and database**.
- **Clear data** deletes its data and starts it again like a fresh install.
- **Delete** (on a module that is not installed) erases its settings and its data. This cannot
  be undone.

## What often does not run

Homedroid starts the image's program inside a sandbox without root. These kinds of image
usually fail:

- **Images with nothing but the app** (scratch and distroless images). Homedroid needs
  `/usr/bin/env` in the image. Without it the install stops with "has no /usr/bin/env (a
  scratch or distroless image); Homedroid can't start it yet", and the module stays not
  installed.
- **Images that start with `/init`**, such as those built on s6-overlay, including many
  LinuxServer images. The form warns you. They will probably not start. A start command under
  **Advanced** that runs the app directly sometimes works.
- **Images that need real root, extra capabilities, device access or mounts of their own.**
  Docker options such as `--privileged`, `--cap-add` and `--device` have no equivalent.
  Images that only drop root with `setpriv`, such as Uptime Kuma 1.23, do start without a start
  command. When Homedroid installs or updates an image, it puts a small wrapper in place of the
  image's own `setpriv`. Each time the program calls `setpriv`, the wrapper first tests the
  image's own one. If the test passes, the image's `setpriv` runs as usual. If it fails in the
  sandbox, the wrapper runs the program as the current user. Uptime Kuma, however, also starts
  through `dumb-init`: see the next point.
- **Images that start through `dumb-init` or `tini`**, such as Uptime Kuma 1.23. This is a known
  bug. After a stop or restart of the module, the main process of such an image can keep
  running outside Homedroid's control. It uses memory (about 170 MB for Uptime Kuma) until you
  force-stop Homedroid in Android's settings, and each restart can leave one more. dumb-init
  showed this in a test; tini probably does the same. To avoid it, enter a start command under
  **Advanced** that runs the program itself, without dumb-init or tini: the part of the
  image's entrypoint after `dumb-init --` or `tini --`, followed by the image's command.
- **Two modules that want the same port.** See [Ports](#ports).

If a module installs but does not start, open its log from the **Services** list on the
**Overview** page. The message is usually the app complaining about one of the points above.

## Trust

Homedroid does not review images. A custom module runs as the same Android user as the rest
of Homedroid, so an image you add can read the data of other modules on the phone. Add only
images from authors you trust, and pin a version you have looked at.

## Limits of this version

- One image per module. If the app needs PostgreSQL, MariaDB or Valkey beside it, add its
  compose project instead: see [the compose guide](compose-modules.md).
- A custom module stays on the phone where you added it. It cannot be moved to another phone
  in a cluster or exported, and the dashboard hides those actions.
- No private registries. Only public images work; a registry that asks for a login is refused.
  Docker Hub answers a misspelled image name the same way, so check the name first.
- No ports below 1024.
