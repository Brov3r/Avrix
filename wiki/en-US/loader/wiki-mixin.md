[Home](../../wiki-language.md) > [Documentation](../wiki-main.md) > Mixins

# ⚡ Bytecode Transformation & Mixins

Avrix uses the SpongePowered Mixin runtime maintained by [FabricMC](https://github.com/FabricMC/Mixin) and bundles
[MixinExtras](https://github.com/LlamaLad7/MixinExtras). Mixin classes are registered from plugin metadata; no
`.mixins.json` file is needed.

---

## 🧰 Supported Annotations

Plugin mixins use the standard SpongePowered Mixin annotations (`@Mixin`, `@Inject`, `@Overwrite`, `@Redirect`,
`@Accessor`, `@Invoker`, `@ModifyArgs`, and others). MixinExtras annotations such as `@WrapOperation`,
`@ModifyExpressionValue`, `@Local`, and `@Share` are supported as well.

Declare accessor/invoker interfaces in the `mixins` lists just like other mixins, including interfaces with static methods.
Synthetic helper classes registered by Mixin, such as `@ModifyArgs`
argument wrappers and relocated anonymous classes, are generated on demand; do not list generated names in metadata.

---

## 🧱 Dependencies in `build.gradle`

The [minimal project's](../wiki-quick-start.md#-quick-start-plugin-development) `compileOnly` Avrix dependency is a fat JAR:
it already contains Mixin and MixinExtras, including their annotations. No separate dependencies are needed for this example.
Do not bundle these libraries in your plugin; Avrix supplies the runtime copies.

---

## 🧪 Working example without game classes

Start with the [minimal plugin](../wiki-quick-start.md#-quick-start-plugin-development).
Add this to its schema 2 `metadata.yml`:

```yaml
mixins:
  common:
    - "com.example.exampleplugin.mixin.GreetingMixin"
```

Create `src/main/java/com/example/exampleplugin/target/Greeting.java`:

```java
package com.example.exampleplugin.target;

/**
 * Demonstration target kept outside the mixin package.
 */
public final class Greeting {
    /**
     * Builds the original greeting.
     *
     * @param name player name
     * @return original greeting text
     */
    public String getGreeting(String name) {
        return "Hello, " + name;
    }
}
```

Create `src/main/java/com/example/exampleplugin/mixin/GreetingMixin.java`:

```java
package com.example.exampleplugin.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces the result of the demonstration Greeting target.
 */
@Mixin(targets = "com.example.exampleplugin.target.Greeting")
public class GreetingMixin {
    @Inject(method = "getGreeting(Ljava/lang/String;)Ljava/lang/String;",
            at = @At("HEAD"), cancellable = true)
    private void onGreeting(String name, CallbackInfoReturnable<String> callback) {
        callback.setReturnValue("Welcome, " + name);
    }
}
```

In `ExamplePlugin.java`, import `com.example.exampleplugin.target.Greeting`
and add this inside `onInitialize`:

```java
LOGGER.info("Mixin result: {}", new Greeting().getGreeting("Alex"));
```

Build the JAR and install it while the game is stopped, as in the quick start.
After launching Avrix, expect `Mixin result: Welcome, Alex`. `Hello, Alex` means the transformation did not apply.

Entries in the `mixins` lists are fully qualified class names, not JSON paths. `common` applies on both sides;
use the `client` / `server` lists for side-specific mixins
([side rules](../wiki-quick-start.md#-side-aware-metadata-schema-2)).
For real game targets, verify the class and **full method descriptor** against your game build:
this tutorial does not verify Project Zomboid signatures.

---

## 🔄 Ordering and limitations

All plugin JARs are attached and all active mixins are registered in one preparation batch, before the first plugin
initializer runs. This includes `mixins.common` plus the matching `client` or `server` list. A plugin's
`onInitialize` can therefore load target classes without racing another plugin's mixin registration.
`loadBefore` / `loadAfter` control plugin order and therefore the order in which multiple mixin configurations are
applied to the same target. Plugin initializers run after the whole batch is ready, not immediately after each
plugin's own mixins.

Each plugin's declarations are checked before registration. A declaration is rejected when the class is missing, is
not annotated with `@Mixin`, has no target, or shares its package with a target. If registration may have left
partial state, startup aborts even in lenient mode. Entrypoint failures after any mixins are registered are also fatal
to startup, because already registered or applied transformations cannot be safely rolled back.

Keep mixins in a dedicated named package without ordinary classes.
Keep targets out of that package and its subpackages, including mixin packages declared by other plugins, regardless of
registration order. Checks inspect bytecode without loading targets; they do not prove that an injection matches the
running game's method signatures. All mixins must be registered before their targets are first loaded; there is no
hot reload or retransformation of already loaded classes.

Generated configurations follow the loader's strictness. In strict mode a failed mixin is required and aborts class
loading; without `--strict` the affected class is loaded without the failed transformation and the error is logged.

Multi-release JARs are supported for ordinary classes, mixin targets, and wildcard class discovery.

For diagnostics, enable `-Dconsole.level=DEBUG`: successful registration includes the mixin class and its targets.
The owner in Mixin messages is the metadata plugin ID, not the Workshop ID.
`CallbackInfo` for `void` and `CallbackInfoReturnable<T>` for return values are standard `@Inject` parameters.

---

## 📚 Learning Resources

* [Fabric Mixin](https://github.com/FabricMC/Mixin) — maintained Mixin runtime used by Avrix.
* [MixinExtras](https://github.com/LlamaLad7/MixinExtras) — additional injectors and sugar.
* [Introduction to Mixins (FabricMC Wiki)](https://fabricmc.net/wiki/tutorial:mixin_introduction) — core injection
  points (`HEAD`, `RETURN`, `INVOKE`).
* [SpongePowered Mixin Documentation](https://github.com/SpongePowered/Mixin/wiki) — field accessors, local variable
  manipulation, and advanced injection points.
