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

Change how Project Zomboid works even when Lua has no hook for it.
Avrix patches Java classes in memory as they load, leaving the game files untouched.

* Change a return value or intercept a single call with [Mixin](https://github.com/FabricMC/Mixin) and [MixinExtras](https://github.com/LlamaLad7/MixinExtras).
* Ship client and server code in one JAR. Each side runs only the entrypoints you choose.
* Distribute Java plugins through Steam Workshop or drop a JAR into `plugins/` to test it locally.
* Choose which Workshop plugins can run. If a JAR changes, its previous approval no longer applies.
* Declare dependencies in `metadata.yml` and let Avrix check versions and sort the load order.
* Build on another plugin's API through shared Java services.
* When plugins ship the same class, the conflict report tells you which copy wins.

Avrix requires Java 25 and Project Zomboid Build 42. It supports Windows and Linux. macOS support is experimental and unverified.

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

Use **JDK 25** and add Avrix to `build.gradle`. Replace `vX.Y.Z` with a release tag available on JitPack, including the `v`.

```groovy
repositories {
    mavenCentral()
    maven { url = uri('https://jitpack.io') }
}

dependencies {
    compileOnly 'com.github.Brov3r:Avrix:vX.Y.Z'
}
```

Follow the [first plugin tutorial](./wiki/en-US/wiki-quick-start.md#-quick-start-plugin-development) to create
`metadata.yml` and your entrypoint. See also [Mixins](./wiki/en-US/loader/wiki-mixin.md) and
[Services](./wiki/en-US/loader/wiki-services.md).

If a class transformer fails in lenient mode, Avrix logs the failure and loads the original bytecode,
discarding any in-place edits. In strict mode, the failure stops class loading.

## 🧪 Building

From the repository root, using JDK 25:

```powershell
.\gradlew.bat shadowJar
.\gradlew.bat check
```

`shadowJar` builds the loader JAR; `check` runs tests, Javadoc validation, and packaged smoke checks, not the game.
Startup requires the packaged `avrix.properties` with `version` and `projectName` populated by Gradle.
The `avrix.*` overrides are optional.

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
