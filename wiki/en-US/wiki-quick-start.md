[Home](../wiki-language.md) > [Documentation](wiki-main.md) > Quick Start

# 🏃 Quick Start (Launching Avrix)

[Steam player](#-steam-users-recommended) ·
[Manual launch and server](#-manual-launch-java--jar--dedicated-server) ·
[First plugin](#-quick-start-plugin-development)

## 🎮 Steam Users (Recommended)

The recommended installation for Steam users is the Avrix Workshop item.

1. Subscribe to the [Avrix Workshop item](https://steamcommunity.com/sharedfiles/filedetails/?id=3833849848).
2. Open **Steam → Project Zomboid → Properties → Launch Options** and add the profile for your platform:

   **Windows (Normal Launch):**

   ```text
   -pzexeconfig ..\..\workshop\content\108600\3833849848\mods\Avrix\libs\Avrix-windows.json
   ```

   **Linux:**

   ```text
   -pzexeconfig ../../../workshop/content/108600/3833849848/mods/Avrix/libs/Avrix-linux.json
   ```

3. Launch Project Zomboid using **Normal Launch**.
4. Enable Avrix and any Workshop mods that contain its plugins in the in-game **Mods** menu. Avrix loads `jarPlugins` only
   from active mods. The classic `plugins/` directory still works independently.
5. Fully exit the game and use **Normal Launch** again. Changes to active Java mods take effect only after a restart.

6. In the approval window, allow only Java plugins you trust and press **Apply**.
   Unchecked rows are denied; **Remember for future launches** saves your decisions.
   Approved plugins load in this launch — no further restart is needed.
7. Check `logs/avrix-<timestamp>.log` for `Starting Avrix Launcher` and `Loaded plugin` lines
   containing the expected plugin IDs. The in-game `Avrix mod v...` label alone does not prove the Java loader is running.

> [!IMPORTANT]
> The Workshop profile works with the normal native launcher. It does not work with Alternate Launch
> (`ProjectZomboid64.bat` / `start-server.sh`). macOS support is experimental and unverified, including manual
> `java -jar` launches. The examples do not guarantee that the game will run on macOS.

If a plugin is missing, see [troubleshooting](loader/wiki-workshop.md#-troubleshooting).
`-pzexeconfig` is a native launcher argument; additional JVM arguments go before the game's `--` separator.

## 🖥️ Manual Launch (java -jar / Dedicated Server)

Use this model for dedicated servers, non-Steam installations, and development. It does not require the Workshop item.

1. Check `java -version`: Java 25 is required. Download `Avrix-Loader-<version>.jar` from the GitHub
   [Releases](https://github.com/Brov3r/Avrix/releases) page.
2. Place the JAR in the root directory of your Project Zomboid client or dedicated server (for
   example, `C:\Program Files (x86)\Steam\steamapps\common\ProjectZomboid`).
3. Change to that directory and start Avrix. In PowerShell, replace `<version>` with the downloaded file's version:

```powershell
Set-Location "C:\Path\To\ProjectZomboid"
java -jar .\Avrix-Loader-<version>.jar
```

4. To install a trusted plugin manually, place its JAR in `<game-root>/plugins/` and restart the process.
   This directory loads **without approval**, independently of active game mods.
5. Check startup and plugin IDs in `logs/avrix-<timestamp>.log`.

The installation determines client/server mode, not `-nosteam`. That argument only disables Steam.
On Linux, use `./Avrix-Loader-<version>.jar`. For `Mods=`, the server name, and first-time approval,
see the [server section](loader/wiki-workshop.md#-dedicated-server).

### ⚙️ Launch Options

JVM options must be placed before `-jar`, while loader and game arguments go after the JAR name:

```powershell
java -Dconsole.level=DEBUG -jar .\Avrix-Loader-<version>.jar --strict
```

| Option | Use |
|---|---|
| `-Dconsole.level=DEBUG` | Detailed output; levels: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR` |
| `-Davrix.log.dir=...` | Change the log directory |
| `-Davrix.game.dir="C:\Path\To\ProjectZomboid"` | Select an installation explicitly |
| `-Davrix.environment=client` or `server` | Override incorrect side detection |
| `--no-redirect-log` | Keep original game output instead of redirecting it to the Avrix log |
| `--strict` | Abort on plugin, dependency, conflict, and transformation errors |

The process working directory **must be the selected game root**. `avrix.game.dir` and `user.dir` do not change it;
set the working directory separately in an IDE. Relative plugin directories resolve against the game root.
Path alternatives: `-Dzomboid.dir`, `AVRIX_GAME_DIR`, `ZOMBOID_DIR`; side alternative: `AVRIX_ENVIRONMENT`.
Side detection is normally automatic: `mainClass` in `ProjectZomboid64.json` takes priority, then installation files.

### 🧯 Errors and Logs

Without `--strict`, ordinary plugin errors are logged and loading continues where possible.
A registration failure that leaves unsafe Mixin state, or an entrypoint failure after any mixins were registered,
aborts startup **in either mode**. Fatal JVM errors are not ordinary plugin failures.

An unknown metadata `environment` warns and falls back to `both`; with `--strict` it fails.
Invalid metadata structure, unknown sides in `entrypoints`/`mixins`, and duplicate YAML keys are always rejected.
Unknown top-level keys, duplicate `loadBefore`/`loadAfter` items, and blank list entries produce warnings.

- Each launch writes `logs/avrix-<timestamp>.log`: 10 MB rotation, 7-day retention, 1 GB total cap.
  Logs from older launches are cleaned by the same limits on startup.
- Files keep `DEBUG` and above; `-Dconsole.level=TRACE` adds TRACE to the console only.
- `[stack]` marks an exception continuation, not a separate failure. Redirected messages receive no other added prefixes.
- Redirected text uses the producer's encoding. Very long lines may be split into parts without dropping text.
- `[Avrix logging ERROR]` means logging itself failed: check disk space and write permissions; the file may be incomplete.
  Use `--no-redirect-log` to compare with original output.

---

## 🚫 Disabling Plugins

To disable a plugin without deleting it from the plugins directory, create `plugins/disabled.txt`.

Each non-blank line contains either the plugin `id` or the plugin archive name. Matching is case-insensitive. Lines
starting with `#` and inline comments are ignored. The file is read as UTF-8; a UTF-8 BOM at the beginning is ignored.

```text
# plugins/disabled.txt
my-plugin
old-mod.jar
```

The list applies to `plugins/` and active mods' `jarPlugins`. Restart the process after editing it:
disabled plugins receive `SKIPPED` in the load report.

---

## 💻 Quick Start (Plugin Development)

Install **JDK 25** and a Gradle version that supports Java 25. This example does not need game classes,
Shadow, or test libraries.

### 📁 1. Create the project

```text
ExamplePlugin/
├── build.gradle
├── settings.gradle
└── src/
    └── main/
        ├── java/com/example/exampleplugin/ExamplePlugin.java
        └── resources/
            ├── metadata.yml
            └── icon.png
```

`settings.gradle`:

```groovy
rootProject.name = 'ExamplePlugin'
```

### 🧱 2. Configure `build.gradle`

Replace `vX.Y.Z` with a real, compatible Avrix tag available through JitPack, including its leading `v`.

```groovy
plugins {
    id 'java'
}

group = 'com.example'
version = '1.0.0'

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
    maven { url = uri('https://jitpack.io') }
}

dependencies {
    // Supplied by Avrix at runtime; do not bundle it.
    compileOnly 'com.github.Brov3r:Avrix:vX.Y.Z'
}
```

If you reference game classes, add only the required game JARs as `compileOnly files(...)`.
Do not bundle Avrix, the game, SLF4J, Mixin, or MixinExtras in your JAR.

### 📝 3. Add `metadata.yml`

**Schema 2 is the primary, recommended format for new plugins.** Schema 1 is supported only for backward compatibility;
existing manifests can remain unchanged.

Create `src/main/resources/metadata.yml`; Gradle will put it at the JAR root:

```yaml
schema: 2
id: "example-plugin"
name: "Example Plugin"
version: "1.0.0"
environment: "*"
entrypoints:
  main:
    - "com.example.exampleplugin.ExamplePlugin"
```

**🖼️ Icon (optional).** Add `src/main/resources/icon.png`: Gradle places it at the JAR root
alongside `metadata.yml`. The default Avrix configuration recognizes it by name; do not add an `icon:` YAML field.

`PluginData.getPluginIconURI()` returns the icon URI, while `openIconStream()` opens it for reading.
Without an icon, both methods return `Optional.empty()`. Close the returned stream, for example with
try-with-resources; `openIconStream()` throws `IOException` if opening fails.

### ☕ 4. Add the entrypoint

File `src/main/java/com/example/exampleplugin/ExamplePlugin.java`:

```java
package com.example.exampleplugin;

import com.avrix.plugins.Plugin;
import com.avrix.plugins.PluginData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main entrypoint for the example Avrix plugin.
 */
public class ExamplePlugin implements Plugin {

    private static final Logger LOGGER = LoggerFactory.getLogger(ExamplePlugin.class);

    /**
     * Invoked after the plugin JAR is attached and its mixins are registered,
     * but before the game starts.
     *
     * @param pluginData plugin metadata, archive access, and the handler snapshot
     */
    @Override
    public void onInitialize(PluginData pluginData) {
        LOGGER.info("Example Plugin [{}] v{} initialized successfully!",
                pluginData.id(),
                pluginData.metadata().version());
    }
}
```

### 📦 5. Build and verify

Run `gradle wrapper` at the project root, then:

```powershell
.\gradlew.bat build
```

The result is `build/libs/ExamplePlugin-1.0.0.jar`. With the game stopped, copy it into
`<game-root>/plugins/`, then launch the game through Avrix.
Look for `Example Plugin [example-plugin] v1.0.0 initialized successfully!`
and a `Loaded plugin` line containing `example-plugin@1.0.0` in the log.

To update, stop the process, replace the JAR, and restart: there is no hot reload.
Next: [mixins](loader/wiki-mixin.md), [services](loader/wiki-services.md),
[Workshop distribution](loader/wiki-workshop.md#-plugin-mod-structure).

Reference below: [metadata](#-metadata-reference) · [lifecycle](#-plugin-lifecycle) ·
[sides and schema 2](#-side-aware-metadata-schema-2).

## 📝 Metadata reference

Both schemas require `schema`, `id`, `name`, and a SemVer `version` string.
Quote versions and constraints. When changing the Gradle version, update `metadata.yml` too;
the minimal example does not substitute it automatically.

| Field | Rule |
|---|---|
| `schema` | `2` is primary and recommended; `1` is supported only for backward compatibility |
| `id` and ID references | `[a-z0-9][a-z0-9._-]{0,63}`, no uppercase or spaces |
| `environment` | `"*"` / `"both"` (default), `"client"`, or `"server"`; filters the entire plugin |
| `entrypoints` | Lists of `Plugin` classes under `main` / `client` / `server`; an accessible no-arg constructor is required. Omit the section for a library/mixin pack |
| `mixins` | Lists of class names (FQCNs) under `common` / `client` / `server`, not `.mixins.json` paths; see the [example](loader/wiki-mixin.md) |
| `description`, `license`, `authors`, `contacts` | Optional description, license, and author/contact lists |

`avrix-loader`, `project-zomboid`, and `java` are reserved IDs; do not use them for your own plugin.
Use ordinary dependencies to require a loader, game, or current JVM version:

```yaml
dependencies:
  avrix-loader: ">=2.7.0"
  project-zomboid: ">=42.21.0"
  java: ">=25.0.0"
  core-api: ">=1.2.0"
loadAfter: ["optional-plugin"]
conflicts: ["legacy-plugin"]
```

`java` is available since Avrix 2.7.0 and means **the JVM running the loader**, not a JDK found on `PATH`.
Its version is `Runtime.version()` expressed as `feature.interim.update`:
`25.0.4.1+...` → `25.0.4`, `25` → `25.0.0`. The dependency format is the same in both metadata schemas.

For Java 25 up to, but excluding, Java 27, use `java: ">=25.0.0 & <27.0.0"`:
`&` combines both bounds.

### 🔗 Dependencies and ordering

- `dependencies` is an “ID → SemVer constraint” map, not a list. A dependency is required and initializes before its consumer.
  In both schemas, an empty value, `null`, and `~` mean **required, any version**, like `"*"`.
  An empty string `""` is invalid.
- `loadBefore` / `loadAfter` order plugins but do not require the referenced plugin to be installed.
  An unknown ID produces a warning.
- `"*"` in ordering is a best-effort request to load before/after everyone. It yields to dependencies, including transitive
  ones, and explicit ordering. Explicit cycles fail; declaring `"*"` in both directions is invalid.
- `conflicts` lists incompatible IDs; one side's declaration is enough.
  Missing IDs are ignored; an installed conflict warns, or aborts order resolution with `--strict`.
  This is separate from [duplicate classes](loader/wiki-services.md#-classpath-conflicts).

### 🧼 Display text

Names, authors, contacts, and license display on one line; descriptions keep line breaks and tabs.
Control characters, ESC, and bidi formatting are removed or replaced with spaces; CR/CRLF become LF.
This also applies to displayed `mod.info` values, without changing Mod ID identity.
Plugin IDs, versions, classes, hashes, and paths are validated separately, not “fixed” for display.
Sanitizing text does not make Java code safe.

<a id="plugin-lifecycle"></a>

## 🔄 Plugin Lifecycle

`Plugin` exposes two lifecycle callbacks:

- `onInitialize(PluginData)` is invoked once for each active entrypoint instance, after all plugin JARs are attached
  and all active mixins are registered, but before the game starts. The callback receives a `PluginData` snapshot
  of the plugin's handlers (see below). Acquire resources and register services here.
- `onShutdown()` is invoked when the loader shuts down, in the exact reverse of initialization order. The default
  implementation does nothing. It is also called if `onInitialize()` fails after construction; cleanup must tolerate
  partially initialized fields and release any resources already acquired.

For a batch of plugins, initialization follows this order:

1. All active mixins are registered first: `mixins.common` plus the matching `client` or `server` list, or the flat
   schema 1 list.
2. Plugins are initialized in the resolved topological order (`dependencies`, `loadAfter`, `loadBefore`).
3. Within one plugin, `entrypoints.main` classes run in declaration order, followed by the active side list
   (`client` on a client, `server` on a server).

Shutdown reverses that sequence exactly: for each plugin in reverse topological order, active-side entrypoints run
in reverse declaration order, then `main` in reverse declaration order.

If an entrypoint fails, handlers already constructed for that plugin receive `onShutdown()` in reverse order;
the plugin is not considered loaded.

`PluginData` is an immutable snapshot, not a live handler list:

| Method | Result |
|---|---|
| `instances()` in a callback | Handlers created so far, including the current one; later handlers will not appear in this snapshot |
| `instances()` on the final descriptor | All active plugin handlers |
| `instance()` / `getPluginInstance()` | First created handler (`null` / empty `Optional` when absent); not necessarily the current one |

A library or mixin pack with no entrypoints has an empty list.

See [services](loader/wiki-services.md) for registration ownership.
Loader integrations can inspect the most recent attempt through `PluginManager.getLoadResults()`, which
returns immutable `PluginLoadResult` entries with `LOADED`, `FAILED`, or `SKIPPED` status. `PluginManager.close()` shuts
down loaded plugins in reverse order and is called automatically by the loader on JVM shutdown.

### 💾 Plugin Data Directory

`PluginData.getDataDirectory()` returns the writable directory reserved for the plugin, normally `<pluginsDir>/<plugin-id>`.
The path is absolute and normalized. The directory is created lazily on the first call, not when the archive is attached, so
a plugin that never requests it creates nothing. Every entrypoint of one plugin receives the same path. Synthetic and
core descriptors return `Optional.empty()`. If creation fails, the method throws `UncheckedIOException`.

Use the API instead of constructing the path:

- Conflicting IDs use `<pluginsDir>/.avrix-data/id-<hex>` (UTF-8 ID in hex).
  This includes IDs ending in `.`, Windows device names with or without extensions, `disabled.txt`,
  and IDs ending in `.jar` or the configured archive extension. The mapping is the same on every OS.
- Old data is not migrated automatically. Back it up, check its owner, and move it with the game stopped.
- Managed data directories cannot be symlinks or junctions.

```java
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

@Override
public void onInitialize(PluginData pluginData) {
    Path stateFile = pluginData.getDataDirectory()
            .orElseThrow(() -> new IllegalStateException("Plugin data directory is unavailable"))
            .resolve("state.txt");

    try {
        Files.writeString(stateFile, "enabled=true");
    } catch (IOException e) {
        throw new UncheckedIOException("Failed to write " + stateFile, e);
    }
}
```

`<pluginsDir>` is the configured plugins directory, not the game root.

---

## 🌓 Side-Aware Metadata (schema 2)

In schema 2, one JAR can declare shared and separate client/server entrypoints and mixins:

```yaml
schema: 2
id: "example-dual-side"
name: "Example Dual-Side Plugin"
version: "1.0.0"
description: "Shared, client-only, and server-only code in one plugin"
environment: "*" # Filters the entire plugin: "*"/"both", "client", or "server"

entrypoints:
  main:
    - "com.example.exampleplugin.ExamplePlugin"
  client:
    - "com.example.exampleplugin.client.ExampleClientPlugin"
  server:
    - "com.example.exampleplugin.server.ExampleServerPlugin"

mixins:
  common:
    - "com.example.exampleplugin.mixin.ExampleCommonMixin"
  client:
    - "com.example.exampleplugin.mixin.client.ExampleClientMixin"
  server:
    - "com.example.exampleplugin.mixin.server.ExampleServerMixin"
```

- Each list may contain multiple `Plugin` implementations; they initialize in declaration order.
- `entrypoints.main` and `mixins.common` are active on both sides. The `client` and `server` lists are active only
  in the matching runtime.
- Top-level `environment` still filters the whole plugin. For example, `environment: "server"` prevents the plugin
  from loading on a client, so its `entrypoints.client` and `mixins.client` never run.
- When the active runtime environment is `both` or `auto`, only the common/main declarations are active; client and
  server lists are skipped.
- For backward compatibility, schema 1 keeps a singular `entrypoint` string (omit it or use `""` for none)
  and a flat `mixins` list; it rejects an `entrypoints` section or a `mixins` map.
  Schema 2 also accepts these legacy forms as shorthand for `entrypoints.main` and `mixins.common`.
- Declaring both `entrypoint` and `entrypoints` in the same manifest is invalid.
- Unknown side names inside `entrypoints` or `mixins` are rejected: only `main`/`client`/`server` are accepted for
  entrypoints and `common`/`client`/`server` for mixins.
- Duplicate class names are skipped; the first occurrence wins. Each entrypoint must implement `Plugin` and have an
  accessible no-arg constructor. Mixin entries remain FQCNs, not resource paths.

At runtime, `Metadata.entrypointsFor(Environment)` and `Metadata.mixinsFor(Environment)` resolve the effective
lists: main/common plus the active side. The legacy `entrypoint()` and `mixins()` accessors keep the schema 1 view:
`entrypoint()` returns the first main entrypoint and `mixins()` returns the common (`mixins.common`) list. For
schema 1 they are the original singular entrypoint and flat list.

This is a template: create every declared class or remove unused lists.
All entrypoints use the same `Plugin.onInitialize(PluginData)` as the minimal example.
Do not reference client classes from shared or server code.

With `loadAfter: ["core"]`, `entrypoints.main: [A, B]`, and `entrypoints.client: [C]`, a client launch initializes
`core`, then A, B, and C; shutdown calls C, B, A in reverse. The full batch rules are in
[Plugin Lifecycle](#-plugin-lifecycle).

These buckets route code for one initialization batch. They are not Fabric-style `preLaunch` entrypoint phases:
Avrix does not add a `preLaunch` or custom entrypoint type, and client declarations do not run in a separate later
phase. Only one side is active in a process.

> [!NOTE]
> Schema 2 is supported starting with Avrix 2.6.0.

---

## 🧪 Running from an IDE

In the **Avrix repository**, not the minimal plugin project:

```powershell
.\gradlew.bat runClient -PpzClientDir="C:\Path\To\ProjectZomboid"
.\gradlew.bat runServer -PpzServerDir="C:\Path\To\Project Zomboid Dedicated Server"
```

Without these properties, tasks search common Windows/Linux Steam paths. Alternatively, use `PZ_CLIENT_DIR` /
`PZ_SERVER_DIR`. `runServer` keeps input attached for server commands. macOS path detection and launches are unverified;
`runClient` adds `-XstartOnFirstThread`.
