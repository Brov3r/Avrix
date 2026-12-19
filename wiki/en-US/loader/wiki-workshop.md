[Home](../../wiki-language.md) > [Documentation](../wiki-main.md) > Workshop

# 🛠️ Workshop Mods & Java Plugins

For loader installation and `-pzexeconfig` commands, use the [quick start](../wiki-quick-start.md).
This page covers packaging plugins as mods, servers, approvals, and troubleshooting.

[Package a mod](#-plugin-mod-structure) · [Set up a server](#-dedicated-server) ·
[Approval](#-plugin-approval) · [Troubleshooting](#-troubleshooting)

> [!WARNING]
> Java plugins have system access without a sandbox. Workshop subscriptions and SHA-256 do not verify authorship
> or safety. `plugins/` is trusted: JARs placed there bypass approval.

---

## 🧩 Plugin Mod Structure

A Java plugin is distributed as a normal Project Zomboid mod. Put the Avrix plugin JAR inside the mod's version
directory and declare it in `mod.info`.

```text
MyJavaPluginMod/
├── 42/
│   ├── mod.info
│   └── media/java/MyPlugin.jar
└── common/                  # optional
```

The JAR is a regular Avrix plugin and must contain `metadata.yml`:

```text
MyPlugin.jar
├── metadata.yml
├── com/example/myplugin/MyPlugin.class
└── com/example/myplugin/MyMixin.class
```

The plugin format is the same as in `plugins/`: use the recommended
[schema 2](../wiki-quick-start.md#-side-aware-metadata-schema-2) for `entrypoints`, `mixins`, and side rules.
Dependencies, environment, and version constraints work the same for both sources.

---

## 📝 `mod.info` and `jarPlugins`

Declare one or more plugin archives with the `jarPlugins` key:

```ini
name=My Java Plugin
id=MyJavaPluginMod
require=\Avrix
author=YourName
versionMin=42.21.0
jarPlugins=media/java/MyPlugin.jar, media/java/MyPlugin-extra.jar
```

`require=\Avrix` declares the Avrix Workshop mod as a Project Zomboid dependency. It does not start Java by itself —
the loader still needs the `-pzexeconfig` launch profile — but it makes the Mods menu enforce the dependency and
allows the Avrix status/warning Lua to load. Plugin mods should include it.

Rules:

- The key is case-insensitive.
- Multiple paths can be separated by a comma or a semicolon.
- Multiple `jarPlugins=` lines are accumulated.
- Paths are relative to the directory containing `mod.info`.
- If `mod.info` is in `common` and the JAR is in a version directory (`42`, `42.21`, ...), Avrix also checks that
  version directory.
- A version-specific `mod.info` with `jarPlugins` overrides `common` jar declarations. `common` remains the fallback
  when the selected version does not declare any `jarPlugins` entries.
- Avrix selects the highest version directory at or below the running game version. If every directory is newer, it
  uses the nearest newer directory. When the game version cannot be resolved, the provider falls back to `0.0.0`, so the
  nearest newer directory is selected instead of the newest one.
- Absolute paths, drive/UNC paths, root-relative paths, and **any** `..` segment are rejected. Every `jarPlugins`
  path must stay inside the mod directory.
- Symlinks or junctions that resolve outside the mod directory are rejected.
- Every JAR must exist and be a valid Avrix plugin. Non-Avrix JARs are reported as failed plugins.
- The mod must be **active** in Project Zomboid. Java from disabled/inactive mods is not loaded.
- Enable or disable a mod with `jarPlugins` and restart the game. The active mod list is read when the JVM starts, so
  changes made in the current session apply on the next launch.
- With `--strict`, a missing or invalid `jarPlugins` entry aborts startup. Without `--strict`, it is logged and
  skipped.

---

## ✅ Active Mods Only

Avrix loads `jarPlugins` archives only from mods that the game or server actually enabled.

The paths below are defaults. With `-cachedir=...`, use that cache instead of `%USERPROFILE%\Zomboid`
(`~/Zomboid` on Linux); local mods are discovered there too.

**Client** — `%USERPROFILE%\Zomboid\mods\default.txt`, inside the `mods` block:

```text
mods
{
    mod = MyJavaPluginMod,
}
```

**Dedicated server** — `%USERPROFILE%\Zomboid\Server\<servername>.ini`:

```ini
Mods=MyJavaPluginMod;OtherMod
```

The server name is read from `-servername`. If the argument is absent, Avrix uses `servertest`.

On a dedicated server, the same `<servername>.ini` can list `WorkshopItems`. When one active mod ID has multiple
active Workshop copies, Avrix keeps only copies whose Workshop item IDs match `WorkshopItems` if any match; if none
match, selection falls back to `Mods`. The filter never removes local mods and is not applied on clients. Ignored
Workshop copies are logged at `WARN`; remaining duplicate mod copies follow normal duplicate handling (`--strict`
aborts).

If no active mod list is found, Avrix does not load any `jarPlugins` archives. The manual `plugins/` directory is
independent and is still scanned.

---

## 🔌 `plugins/` Compatibility

The classic directory remains fully supported:

```text
plugins/
├── MyPlugin.jar
└── disabled.txt
```

Both sources are merged, deduplicated by canonical path, and sorted by file name, ignoring case. Archives with equal
names are ordered by canonical path regardless of source order; this does not change the manual-vs-mod priority
below. `plugins/disabled.txt` can disable a plugin by its `id` or archive name, regardless of whether it came from
`plugins/` or a mod.
See the [quick start](../wiki-quick-start.md#-disabling-plugins) for the list format.

During startup selection, if the same plugin ID exists in `plugins/` and in an active mod, the **mod archive wins**.
The archive from `plugins/` is ignored; replacing it with the mod archive is logged at `INFO`. If the mod archive is
denied by the approval policy, it is not loaded and the trusted copy from `plugins/` remains active. This source
priority also applies with `--strict`.

Among archives of the same type (manual or mod), normal mode keeps the **first accepted candidate**, warns, and reports
later duplicates as `SKIPPED`; it does not select the newest version. Candidates already approved are accepted during
the initial scan; candidates needing a prompt are considered afterwards, in scan order. With `--strict`, same-type
duplicate IDs abort resolution. Remove obsolete copies rather than using filenames to select a version. This is
plugin-ID selection, separate from [duplicate classes in the classpath](wiki-services.md#-classpath-conflicts).

---

## 🖥️ Dedicated Server

1. Follow [manual installation](../wiki-quick-start.md#-manual-launch-java--jar--dedicated-server)
   in the **dedicated server** root.
2. Enable mods in `<cachedir>/Server/MyServer.ini` (`Mods=...`, including Avrix and the required mods).
   Make sure Workshop content for app `108600` is downloaded and available in the server's Steam library.
3. Launch with `-servername MyServer`; the name must match the INI. Without this argument, the default is `servertest`.

For the first console approval, use **both** properties before `-jar`:

```powershell
java -Davrix.plugin.policy=prompt -Davrix.approval.frontend=console -jar .\Avrix-Loader-<version>.jar -servername MyServer
```

4. Save decisions and check for `Loaded plugin` with the expected IDs in the log. Later launches can use the default
   `deny-new` policy; new or changed JARs need approval again.

`frontend=console` alone does not enable prompts: **both** properties are required. Append `-nosteam` only to
intentionally disable Steam. After approval, the console accepts normal server commands.

---

## 🔐 Plugin Approval

Archives from the trusted `plugins/` directory load without approval. Archives discovered through `jarPlugins` from
active Workshop or local mods are subject to the approval policy.

Manual plugins do not require the approval UI or reading saved approvals. Avrix checks an archive's SHA-256 during
scanning and again before attachment; replacing an archive after its metadata has been read, even a local archive,
requires a restart. These checks are not an atomicity guarantee.

Set `-Davrix.plugin.policy=<value>` (before `-jar` for manual launches).

| Policy | Behavior |
|---|---|
| `prompt` | Ask about unknown/changed JARs before loading them. Client default. |
| `deny-new` | Skip unknown/changed JARs with an `INFO` entry, no window. Server default. |
| `allow-all` | Load every active mod JAR, even without approval. Development only. |

Saved approvals **and denials** apply with `prompt` and `deny-new`; `allow-all` bypasses them.
On servers, `prompt` falls back to `deny-new` if the chosen frontend cannot prompt interactively.

1. Avrix collects unknown SHA-256 hashes from active `jarPlugins` into one batch before loading.
2. In Swing, check the allowed JARs. Unchecked means denied; **Apply** applies every row,
   **Cancel** skips the whole batch. Select a row and press **Space** to toggle it or **Enter** to expand/collapse
   its details. In the console, answer for each archive.
3. **Remember for future launches** saves decisions; otherwise they apply only now.
4. Approved plugins load in this launch. A new hash needs a new decision.

Do not replace JARs during approval: an archive changed while the prompt was open is skipped for this launch.

The window shows source, author, size, date, full path, SHA-256, previous approved hash,
active mixins, their targets, and inspection notes. The console shows plugin/mod IDs, author, source, size, and hashes,
but not paths, mixins, targets, date, or notes.

One approval file is created per installation, inside the game or dedicated-server root:

```text
<game-root>/.avrix/plugin-approvals.txt
```

Decisions match exact SHA-256 hashes. Saving waits up to about 5 seconds for the approval-store lock; if the lock
times out or the file cannot be written, Avrix logs a warning and unsaved decisions remain in the current session
only. They are not promised to persist after exit; check warnings and `.avrix` permissions. Stock Project Zomboid Lua
file APIs cannot write here.

Approval limits are metadata and protocol bounds, not loader limits. For one archive that needs a new decision, the
approval entry allows at most `1024` active mixin declarations, at most `512` characters per declaration name, and at
most `32768` characters total across declaration names plus one per declaration; larger entries are denied. The
separate Swing protocol allows at most `4096` entries per request or response, at most `8 Mi` characters
(`8 * 1024 * 1024`) for the whole request, at most `256 Ki` characters (`256 * 1024`) per line, and at most `1 Mi`
characters (`1 * 1024 * 1024`) for the whole response.

To ask again, delete `<game-root>/.avrix/plugin-approvals.txt` (or the corresponding line) and restart.

Optional frontend settings:

```text
-Davrix.approval.frontend=auto|swing|console|none
-Davrix.approval.timeout=600
```

`auto` uses the Swing window on a client. On a dedicated server it prefers the interactive console, falls back to the
Swing window when AWT is available, and otherwise denies unknown archives. `console` prompts on standard input and
supports piped input; `none` disables prompting and does not approve pending requests, but it does not override
saved approvals or `allow-all`. The timeout is in seconds, defaults to `600`, and is clamped to `30`–`3600`.

Piped approval also requires `policy=prompt` and `frontend=console`. Supply one answer per question, including whether
to remember decisions. EOF accepts a final answer without a newline; with no answer it ends approval instead of waiting
for the timeout. Approval leaves standard input open and hands subsequent input to the server. Enter server commands
only after approval has finished; while a prompt is active they are interpreted as answers. Integrations must read the
current `System.in` after approval, not keep a previously captured stream.

## 🔎 In-Game Status and Shared Caches

The `Avrix mod v...` label is the installed Workshop mod version, not the Java loader version or proof that it is
running. Use the loader startup log to identify the Java build and loaded plugins.

Lua status reads markers from `<cachedir>/Lua`; it does not identify the Java process running the current game.
Even one signal may belong to another client or server; no warning does not prove that plugins loaded.
Multiple owners or unavailable diagnostics suppress the warning.
Use separate `-cachedir=` directories for concurrent clients/servers and check each process's log.

A CO-OP server starts separately without Avrix and may see its client's cache signal. For server-side Java plugins,
run a dedicated server through Avrix; client approval does not start or approve plugins in the CO-OP server.

## ⚠️ Security

Approval is collected outside the Lua sandbox: a Lua mod cannot silently approve its own Java plugin.
SHA-256 identifies approved bytes, not an author; names and source details are unverified.
Swing runs in a separate JVM, the console in the loader process. Neither frontend restricts code after approval.

Do not run Avrix and ZombieBuddy on the same game launch. Both frameworks transform game classes, and combining them
can produce conflicts that are difficult to diagnose.

---

## 🔍 Troubleshooting

- **The game starts without Avrix** — check that the `-pzexeconfig` line points to `libs/Avrix-windows.json` or
  `libs/Avrix-linux.json`, and that you use Normal Launch.
- **A plugin does not load** — verify that its mod is enabled in the Mods menu (client) or `Mods=` (server), that
  `jarPlugins` points to an existing JAR, and that the JAR contains `metadata.yml`. Fully restart after changing active mods.
- **The server never asks for approval** — its default is `deny-new`; use both properties in the first-approval command above.
- **A mod was disabled but its Java still feels active** — remove it from `default.txt` / `Mods=`, or add its plugin
  ID or JAR name to `plugins/disabled.txt`, then fully restart.
- **The in-game warning reports no marker** — check the `-pzexeconfig` profile, selected cache directory, and loader log.
  The warning is guidance about a missing cache signal, not proof of this process's launch mode.
