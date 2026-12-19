[Home](../../wiki-language.md) > [Documentation](../wiki-main.md) > Services

# 🔧 Services

`ServiceManager` binds a type to one object. A provider plugin registers an implementation;
a consumer retrieves it through a shared interface. The registry is thread-safe; your service is not necessarily so.

[Example](#-registering-a-service) · [Plugin lookup](#-plugin-lookup-and-version-checks) ·
[Class conflicts](#-classpath-conflicts) · [Repeated loading](#-repeated-loading-is-not-hot-reload)

---

## 🧱 Built-in Services

The loader registers these contracts during bootstrap:

| Contract          | Implementation                                        |
|-------------------|-------------------------------------------------------|
| `KnotClassLoader` | Flat transforming classloader hosting game and plugin classes |
| `LoaderProvider`  | Loader name, version, authors, license, and contacts  |
| `GameProvider`    | Active client or dedicated server game provider       |
| `PluginManager`   | Active plugin manager                                 |

These services are loader-owned. Never unregister or replace them. All four are available by the time plugin
`onInitialize` callbacks run. The loader removes its own service registrations when the runtime closes; plugin-owned
services should be unregistered by their plugins in `onShutdown`. A plugin that consumes a service registered by another
plugin should declare a dependency or a `loadAfter` entry so the provider plugin is initialized first.
`GameProvider` and `LoaderProvider` metadata must use distinct plugin IDs, and neither may use the reserved `java`
ID; initialization fails otherwise.

`KnotClassLoader.hasActiveURL(URL)` checks whether the same normalized URI is registered while the loader is open; after close it returns `false` even if the address remains in `getURLs()`. It does not check file existence, contents, or accessibility of individual classes.

---

## 🧩 Registering a Service

Two files in the provider plugin. Shared interface `GreetingService.java`:

```java
package com.example.api;

/**
 * Provides a greeting to other plugins.
 */
public interface GreetingService {
    /**
     * Builds a greeting for a player.
     *
     * @param name player name
     * @return greeting text
     */
    String greet(String name);
}
```

Entrypoint `GreetingPlugin.java` (declare it in the provider's metadata):

```java
package com.example.provider;

import com.avrix.core.ServiceManager;
import com.avrix.plugins.Plugin;
import com.avrix.plugins.PluginData;
import com.example.api.GreetingService;

/**
 * Registers the greeting service for this plugin's lifetime.
 */
public final class GreetingPlugin implements Plugin {
    private boolean registered;

    /**
     * Publishes the service before consumers initialize.
     *
     * @param pluginData metadata and archive access
     */
    @Override
    public void onInitialize(PluginData pluginData) {
        ServiceManager.register(GreetingService.class, name -> "Hello, " + name);
        registered = true;
    }

    /**
     * Removes only the registration successfully created by this plugin.
     */
    @Override
    public void onShutdown() {
        if (registered) {
            ServiceManager.unregister(GreetingService.class);
            registered = false;
        }
    }
}
```

Registering the same type twice throws `IllegalStateException`. The flag prevents `onShutdown()` from removing someone
else's registration after failed initialization. A consumer depends on the provider API as `compileOnly`,
does not copy the interface into its own JAR, and declares the provider in `dependencies` (required) or `loadAfter` (optional).
Expected result: the provider initializes first and the consumer receives `"Hello, Alex"`.

## 🛫 Resolving a Service

In the consumer's `onInitialize`, with `ServiceManager` and `GreetingService` imported:

```java
String greeting = ServiceManager.get(GreetingService.class).greet("Alex");
```

| Method | Result |
|---|---|
| `get(Type.class)` | The object; `IllegalStateException` when absent |
| `find(Type.class)` | `Optional`, empty when absent |
| `contains(Type.class)` | Whether registered now; does not guarantee a later `get` |
| `unregister(Type.class)` | Removes the binding; `true` if it existed |

Use `ServiceManager.unregister(Type.class, instance)` to remove the binding only when the registered object is
the same reference (`==`) as `instance`, so a plugin removes only its own instance.

For optional integration, use `find`, not `contains` + `get`:

```java
ServiceManager.find(GreetingService.class)
        .ifPresent(service -> LOGGER.info("{}", service.greet("Alex")));
```

`LOGGER` is your class's SLF4J logger. Registration does not close resources automatically:
release them in `onShutdown()`. Do not remove others' registrations or call `ServiceManager.clear()` from a plugin.

`find` cannot supply a missing API: the contract type itself must be available.
If an optional plugin supplies it, check `isLoaded` first and call the integration through a separate class
loaded only when the provider is present. Otherwise, `NoClassDefFoundError` may occur before service lookup.

---

## 🔎 Plugin Lookup and Version Checks

`PluginManager` exposes convenience lookups for integrations:

- `findPlugin(String id)` returns the loaded plugin or core component; empty when the ID is not loaded.
- `findLoadResult(String id)` returns the most recent recorded result (`LOADED`, `FAILED`, or `SKIPPED`); empty when no
  attempt was recorded.
- `isLoaded(String id)` is the boolean form of `findPlugin(id)`.
- `isLoaded(String id, String versionConstraint)` checks the declared version against a dependency-style SemVer
  constraint. A missing plugin returns `false`; an invalid constraint throws `IllegalArgumentException`.
- `getUserPlugins()` returns only plugins backed by a physical JAR, sorted by plugin ID.

Since Avrix 2.7.0, `findPlugin("java")` returns the built-in descriptor of the current JVM,
and `isLoaded("java", ">=25.0.0")` checks its version
([version rules](../wiki-quick-start.md#-metadata-reference)).

```java
import com.avrix.core.ServiceManager;
import com.avrix.plugins.PluginData;
import com.avrix.plugins.PluginManager;

PluginManager plugins = ServiceManager.get(PluginManager.class);

if (plugins.isLoaded("core-api", ">=2.1.0")) {
    // A compatible provider is loaded.
}

plugins.findPlugin("optional-plugin").ifPresent(plugin ->
        LOGGER.debug("Using optional plugin {}", plugin.metadata().version()));

for (PluginData plugin : plugins.getUserPlugins()) {
    LOGGER.debug("User plugin: {} {}", plugin.id(), plugin.metadata().version());
}
```

---

## 🧭 Classpath Conflicts

`PluginManager.getClasspathConflicts()` returns immutable `ClasspathConflict` entries sorted by resource path:

```text
ClasspathConflict(
        String resourcePath,
        List<String> pluginIds,
        String winnerPluginId
)
```

Detection runs while plugin archives are attached. Avrix keeps first-wins classpath behavior: the earliest attached
archive wins, and later copies are never merged. `pluginIds` is in discovery order. Classes delegated to the parent class
loader (`java.*`, `org.slf4j.*`, `com.avrix.*`, ASM/Mixin, and other loader libraries) are excluded, as are
infrastructure entries such as `module-info.class` and `META-INF/*`.
For multi-release archives, the report uses the logical class names visible to the running JVM.

The report is diagnostic only: conflicts do not fail loading. The loader writes a bounded `WARN` summary with the first
10 entries plus the remaining count. Repeated `loadPlugins()` calls retain providers already attached to the classpath;
direct `loadPlugin(...)` calls add to the same report. A failed initialization does not detach its JAR or free its classes.

## 🔄 Repeated Loading Is Not Hot Reload

An already loaded ID is not initialized again when requested with the same archive identity (real path, metadata, and
SHA-256). Reusing an attached ID with a different path, metadata, or bytes is rejected, including after a failed attempt.
Stop the process and restart to replace a plugin; closing the manager does not unload classes. Dependencies are checked
against versions actually running, not replacement JARs on disk. A later batch cannot reorder entrypoints already run
or transform target classes already loaded. Avoid replacing archives while the JVM is running.

Direct `loadPlugin(...)` bypasses discovery-time approval: pass only trusted containers.
During batch discovery, approval, attachment and mixin registration, competing direct loads throw
`IllegalStateException`. Retry after registration. A direct load on another thread also prevents starting a batch.
Strict mode rejects duplicate candidates of the same trust level even for an already active ID.
A regular `loadPlugin(...)` call for an ID whose lifecycle is owned by another thread waits for that owner. A
reentrant call for the same ID from the owning thread records `SKIPPED`, and the outer attempt completes with its own
result. For nested loads across threads, a call that would close an ownership wait cycle fails with
`IllegalStateException` instead of deadlocking. If mixin registration fails partway through, some mixins may already
be registered and a restart is required before retrying. A preflight validation error before registration allows a
retry. If a scan finds another version of an already directly loaded ID, the active version stays loaded:
`getLoadResults()` contains a separate `SKIPPED` entry with both versions and a final `LOADED` entry for the active
version, and dependencies are checked against the active version.
