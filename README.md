<div align="center">
    <img alt="Header" width="100%" src="./assets/readme_header.svg" />
</div>

<p align="center">
    <a href="https://github.com/Brov3r/Avrix/actions/workflows/gradle.yml"><img alt="Build" src="https://img.shields.io/github/actions/workflow/status/Brov3r/Avrix/gradle.yml?branch=main&label=build"></a>
    <a href="https://github.com/Brov3r/Avrix/actions/workflows/codeql.yml"><img alt="CodeQL" src="https://img.shields.io/github/actions/workflow/status/Brov3r/Avrix/codeql.yml?branch=main&label=CodeQL"></a>
    <img alt="PZ Version" src="https://img.shields.io/badge/Project_Zomboid-b42+-blue">
    <img alt="Java Version" src="https://img.shields.io/badge/Java-25-orange">
    <img alt="Environment" src="https://img.shields.io/badge/Environment-Client%20%7C%20Server-green">
    <a href="https://discord.gg/PdYtyJMTZN"><img alt="Discord" src="https://img.shields.io/discord/1248698287997976656?logo=discord&logoColor=%23ffffff&label=Discord&color=%235865F2"></a>
    <img alt="GitHub License" src="https://img.shields.io/github/license/Brov3r/Avrix">
</p>

**Avrix** loads Java plugins and applies mixins for Project Zomboid clients and dedicated servers.

<sub>Note: AI tools were used during the development of Avrix.</sub>

## ✨ Features

* **Client and Server:** Load Java plugins in Project Zomboid clients and dedicated servers.
* **Mixins:** Transform game classes with [SpongePowered Mixin](https://github.com/FabricMC/Mixin) and
  [MixinExtras](https://github.com/LlamaLad7/MixinExtras).
* **Shared Classloader:** Game and plugin classes share a classloader, making plugin classes visible to one another.
* **Dependencies:** Avrix checks SemVer constraints and resolves plugin load order from dependencies and ordering rules.
  Reserved built-ins: `avrix-loader`, `project-zomboid`, and `java` (active JVM, since 2.7.0; e.g. `java: ">=25.0.0"`).
* **Plugin Sources:** Load local JARs or Java plugins from active Workshop mods, with approval for mod JARs.
* **Lifecycle and Sides:** Plugins can declare shared or side-specific entrypoints, with initialization and shutdown callbacks.
* **Services and Lookup:** Register typed services and look up loaded plugins and their versions through the plugin API.
* **Persistent Data:** Each plugin can request a writable data directory shared by all its entrypoints.
* **Diagnostics:** Reports identify overlapping plugin classes; redirected stack continuations use `[stack]`.

Requires **Java 25** and **Project Zomboid Build 42**. Windows and Linux are supported;
macOS launches are experimental and unverified.

[📚 Documentation](./wiki/wiki-language.md)

## 🚀 Quick Start

### 🎮 Steam Workshop

1. Subscribe to the [Steam Workshop item](https://steamcommunity.com/sharedfiles/filedetails/?id=3833849848).
2. In **Steam → Project Zomboid → Properties → Launch Options**, add your platform's profile:

   **Windows:**
   ```text
   -pzexeconfig ..\..\workshop\content\108600\3833849848\mods\Avrix\libs\Avrix-windows.json
   ```
   **Linux:**
   ```text
   -pzexeconfig ../../../workshop/content/108600/3833849848/mods/Avrix/libs/Avrix-linux.json
   ```
3. Use **Normal Launch**, enable Avrix and your plugin mods in **Mods**, then fully exit and relaunch.
4. Approve the JARs you trust when prompted. Approved plugins load in that launch.

Subscription alone does not start Avrix; these profiles do not work with Alternate Launch.
See the [Workshop guide](./wiki/en-US/loader/wiki-workshop.md) for details.

### 🖥️ Manual Launch

1. Download `Avrix-Loader-<version>.jar` from [Releases](https://github.com/Brov3r/Avrix/releases).
2. Place it in the game or dedicated-server installation root.
3. Open a terminal in that directory and run it (replace `x.x.x` with the downloaded version):

```powershell
Set-Location "C:\path\to\ProjectZomboid"
java -jar .\Avrix-Loader-x.x.x.jar
```

Put local plugin JARs in `plugins/`. They are trusted and bypass approval.
**Plugins run arbitrary Java code, without a sandbox.** Install only plugins you trust, and restart after changing them.

For [dedicated server setup and approval](./wiki/en-US/loader/wiki-workshop.md), follow the server guide:
servers deny new mod JARs by default. Launch options and logging are covered in the [quick start](./wiki/en-US/wiki-quick-start.md).

## 🔌 Plugin Development

Use **Java 25** and add Avrix as a compile-only dependency in `build.gradle`.
Replace `vX.Y.Z` with a release tag that supports JitPack, keeping the leading `v`; older tags may not work.

```groovy
repositories {
    mavenCentral()
    maven { url = uri('https://jitpack.io') }
}

dependencies {
    compileOnly 'com.github.Brov3r:Avrix:vX.Y.Z'
}
```

Kotlin DSL uses `maven { url = uri("https://jitpack.io") }` and `compileOnly("com.github.Brov3r:Avrix:vX.Y.Z")`.
The first JitPack request may take longer. Avrix is supplied at runtime; do not bundle or shade it into your plugin.

Both `metadata.yml` formats (schema 1 and schema 2) are supported; metadata must be valid UTF-8, and duplicate
dependency IDs after normalization are rejected both in YAML and in the Java `Metadata` API.

See the [plugin tutorial](./wiki/en-US/wiki-quick-start.md),
[Mixin guide](./wiki/en-US/loader/wiki-mixin.md), and [services API guide](./wiki/en-US/loader/wiki-services.md).

Third-party games can integrate Avrix by implementing `GameProvider` and registering
`META-INF/services/com.avrix.api.GameProvider` on the startup classpath. If several providers are registered,
select one with `-Davrix.provider=<id>`. The provider supplies additional plugin sources and the approval policy
through `getPluginSources` and `createApprovalGate`: `GameProvider.createApprovalGate` defaults to `allowAll`, the
Project Zomboid provider implements its own approval policy, and a manually constructed `DefaultPluginManager`
without a gate uses `trustedOnly`.

During plugin startup, a reentrant `loadPlugin` call for the same ID records `SKIPPED` for that attempt, while the
outer attempt completes with its own result. Partial mixin registration requires a restart; a preflight error before
registration allows a retry. If a scan finds another version of an already directly loaded ID, the active version
stays loaded: `getLoadResults()` contains a separate `SKIPPED` entry with both versions and a final `LOADED` entry
for the active version, and dependencies are checked against the active version.

UI helpers under `com.avrix.provider.zomboid.approval.ui` are now internal; the public `ApprovalDialog.show(...)`
entry point, approval frontend, and approval protocol/settings remain supported. Manual `plugins/` archives do not
require the approval UI or reading saved approvals. Archive SHA-256 is checked during scanning and again before
attachment; replacing an archive after its metadata has been read, even a local one, requires a restart. These checks
are not an atomicity guarantee.

## 🧪 Building

From the repository root, using JDK 25:

```powershell
.\gradlew.bat shadowJar
.\gradlew.bat check
```

`shadowJar` builds the loader JAR; `check` runs tests, Javadoc validation, and packaged smoke checks, not the game.
See the [quick start](./wiki/en-US/wiki-quick-start.md) for IDE setup; run `.\gradlew.bat benchmark` for benchmarks.

## 🤝 Contributing

- 🧪 **Testing:** Report bugs in [GitHub Issues](https://github.com/Brov3r/Avrix/issues), with steps to reproduce,
  your Avrix, game, and Java versions, and relevant log excerpts. Remove personal data before sharing logs.
- 🔌 **Build Plugins:** Use the [plugin tutorial](./wiki/en-US/wiki-quick-start.md) to create your own plugins,
  then share what you build with the community.
- 💻 **Code Contributions:** Fork the repository, make your changes on a branch, and run `.\gradlew.bat check` before
  opening a [pull request](https://github.com/Brov3r/Avrix/pulls). Describe what changed, why, and how you checked it.
- 💬 **Join Discord:** Join [Discord](https://discord.gg/PdYtyJMTZN) to ask questions, share feedback, or discuss ideas
  for Avrix and plugins.

## ⚖️ License

This project is licensed under the [MIT License](./LICENSE).
