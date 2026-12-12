[Home](../wiki-language.md) > Documentation

# 📄 Avrix: start here

Avrix loads Java plugins into Project Zomboid Build 42 without replacing game files.
This Wiki describes **Avrix 2.7.0**, Project Zomboid **42.21.0+**, and **Java 25**.
See [Releases](https://github.com/Brov3r/Avrix/releases) for available builds.

## 🧭 Choose your task

| Who you are | Where to go |
|---|---|
| Steam player | [Install Avrix and enable plugins](wiki-quick-start.md#-steam-users-recommended) |
| Server administrator | [Manual launch](wiki-quick-start.md#-manual-launch-java--jar--dedicated-server), then [server mod setup](loader/wiki-workshop.md#-dedicated-server) |
| Plugin developer | [Your first working plugin](wiki-quick-start.md#-quick-start-plugin-development) |

> [!IMPORTANT]
> Install **JDK 25** for development. For manual launches, `java` must use Java 25.
> Normal Steam Workshop launches use the game's Java runtime; no separate JDK is needed.
> Plugins run arbitrary Java code with system access, not in a sandbox. Trust the JAR's source,
> including when installing it in `plugins/`: that directory bypasses approval.

---

## 🤓 Short glossary

- **Plugin** — a JAR containing `metadata.yml`, code, resources, or mixins.
- **Workshop mod** — a Project Zomboid package; it can contain several Java plugins declared with `jarPlugins`.
- **Mixin** — a change applied when a class first loads, without editing the game JAR.
- **Service** — an object registered by one plugin under a type and retrieved by another through `ServiceManager`.
- **KnotClassLoader** — the shared game/plugin classloader. The Avrix API and loader libraries use the parent
  classloader; plugins do not get isolated library copies.

---

## 📁 More detail

- [🏃 Quick Start (Launching & Development)](wiki-quick-start.md)
- [🛠️ Workshop Mods & Java Plugins](./loader/wiki-workshop.md)
- [⚡ Bytecode Transformation & Mixins](./loader/wiki-mixin.md)
- [🔧 Service Architecture & ServiceManager](./loader/wiki-services.md)
