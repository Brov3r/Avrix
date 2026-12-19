[Главная](../../wiki-language.md) > [Документация](../wiki-main.md) > Сервисы

# 🔧 Сервисы

`ServiceManager` связывает тип с одним объектом. Плагин-поставщик регистрирует реализацию,
плагин-потребитель получает её по общему интерфейсу. Сам реестр потокобезопасен; ваш сервис — не обязательно.

[Пример](#-регистрация-сервиса) · [Поиск плагинов](#-поиск-плагинов-и-проверка-версий) ·
[Конфликты классов](#-конфликты-classpath) · [Повторная загрузка](#-повторная-загрузка--не-hot-reload)

---

## 🧱 Встроенные сервисы

Загрузчик регистрирует следующие контракты при старте:

| Контракт          | Реализация                                                    |
|-------------------|---------------------------------------------------------------|
| `KnotClassLoader` | Плоский трансформирующий загрузчик классов, содержащий классы игры и плагинов |
| `LoaderProvider`  | Имя, версия, авторы, лицензия и контакты загрузчика           |
| `GameProvider`    | Активный игровой провайдер клиента или выделенного сервера    |
| `PluginManager`   | Активный менеджер плагинов                                    |

Эти сервисы принадлежат загрузчику. Никогда не отменяйте их регистрацию и не заменяйте их. Все четыре сервиса доступны
к моменту вызова `onInitialize` у плагинов. При закрытии runtime загрузчик сам снимает свои регистрации; сервисы,
принадлежащие плагинам, должны сниматься их плагинами в `onShutdown`. Если плагин использует сервис, который
регистрирует другой плагин, объявите зависимость или `loadAfter`, чтобы плагин-поставщик инициализировался первым.
Метаданные `GameProvider` и `LoaderProvider` должны иметь разные plugin ID, и ни один из них не может использовать
зарезервированный ID `java`; иначе инициализация завершается ошибкой.

`KnotClassLoader.hasActiveURL(URL)` проверяет, зарегистрирован ли тот же нормализованный URI, пока загрузчик открыт; после закрытия возвращает `false`, даже если адрес остался в `getURLs()`. Он не проверяет существование, содержимое файла или доступность каждого класса.

---

## 🧩 Регистрация сервиса

Два файла в плагине-поставщике. Общий интерфейс `GreetingService.java`:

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

Точка входа `GreetingPlugin.java` (объявите её в metadata поставщика):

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

Повторная регистрация типа выбрасывает `IllegalStateException`. Флаг нужен, чтобы при неудачной инициализации
`onShutdown()` не удалил чужую регистрацию. Потребитель подключает API поставщика как `compileOnly`,
не копирует интерфейс в свой JAR и объявляет поставщика в `dependencies` (обязательно) или `loadAfter` (опционально).
Проверяемый результат: поставщик инициализируется первым, потребитель получает `"Hello, Alex"`.

## 🛫 Получение сервиса

В `onInitialize` потребителя, с импортами `ServiceManager` и `GreetingService`:

```java
String greeting = ServiceManager.get(GreetingService.class).greet("Alex");
```

| Метод | Результат |
|---|---|
| `get(Type.class)` | Объект; `IllegalStateException`, если отсутствует |
| `find(Type.class)` | `Optional`, пустой при отсутствии |
| `contains(Type.class)` | Есть ли регистрация сейчас; не гарантирует последующий `get` |
| `unregister(Type.class)` | Удаляет привязку, возвращает `true`, если она существовала |

`ServiceManager.unregister(Type.class, instance)` снимает привязку только тогда, когда зарегистрированный объект
является тем же экземпляром (`==`), что и `instance`, поэтому плагин снимает только свой экземпляр.

Для опциональной интеграции используйте `find`, а не `contains` + `get`:

```java
ServiceManager.find(GreetingService.class)
        .ifPresent(service -> LOGGER.info("{}", service.greet("Alex")));
```

`LOGGER` — SLF4J-логгер вашего класса. Регистрация не закрывает ресурсы автоматически:
освобождайте их в `onShutdown()`. Не снимайте чужие регистрации и не вызывайте `ServiceManager.clear()` из плагина.

`find` не загружает отсутствующий API: сам тип контракта должен быть доступен.
Если его поставляет опциональный плагин, сначала проверьте `isLoaded` и вызывайте интеграцию из отдельного класса,
который загружается только при наличии поставщика. Иначе возможен `NoClassDefFoundError` ещё до поиска сервиса.

---

## 🔎 Поиск плагинов и проверка версий

`PluginManager` предоставляет удобные методы для интеграций:

- `findPlugin(String id)` — загруженный плагин или core-компонент; пусто, если ID не загружен.
- `findLoadResult(String id)` — последний записанный результат (`LOADED`, `FAILED` или `SKIPPED`); пусто, если попыток
  не было.
- `isLoaded(String id)` — логическая форма `findPlugin(id)`.
- `isLoaded(String id, String versionConstraint)` — проверяет объявленную версию по SemVer-ограничению того же формата,
  что и у зависимостей. Отсутствующий плагин даёт `false`; некорректное ограничение — `IllegalArgumentException`.
- `getUserPlugins()` — только плагины с физическим JAR, отсортированные по ID.

С Avrix 2.7.0 `findPlugin("java")` возвращает встроенный дескриптор текущей JVM,
а `isLoaded("java", ">=25.0.0")` проверяет её версию
([правила версии](../wiki-quick-start.md#-справочник-metadata)).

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

## 🧭 Конфликты classpath

`PluginManager.getClasspathConflicts()` возвращает неизменяемые записи `ClasspathConflict`, отсортированные по пути
ресурса:

```text
ClasspathConflict(
        String resourcePath,
        List<String> pluginIds,
        String winnerPluginId
)
```

Проверка выполняется при подключении архивов плагинов. Avrix сохраняет порядок first-wins: побеждает самый ранний
подключённый архив, а более поздние копии не объединяются. `pluginIds` идёт в порядке обнаружения. Классы,
делегируемые родительскому загрузчику (`java.*`, `org.slf4j.*`, `com.avrix.*`, ASM/Mixin и другие библиотеки
загрузчика), исключаются, как и служебные записи вроде `module-info.class` и `META-INF/*`.
Для multi-release JAR отчёт учитывает логические имена классов, доступных текущей JVM.

Отчёт носит диагностический характер: конфликты не прерывают загрузку. Загрузчик пишет ограниченную сводку `WARN` —
первые 10 записей и количество остальных. Повторный `loadPlugins()` сохраняет сведения об уже подключённых к classpath
поставщиках; прямые вызовы `loadPlugin(...)` дополняют тот же отчёт. Ошибка инициализации не отключает JAR и не освобождает
его классы.

## 🔄 Повторная загрузка — не hot reload

Уже загруженный ID не инициализируется заново при запросе с тем же архивом (реальный путь, metadata и SHA-256).
Другой путь, metadata или содержимое для уже подключённого ID отклоняются, в том числе после неудачной попытки.
Для замены плагина остановите процесс и запустите его заново; закрытие менеджера не выгружает классы. Зависимости
проверяются по реально работающим версиям, а не по новым JAR на диске. Поздний пакет не может переупорядочить уже
выполненные entrypoint'ы или изменить уже загруженные целевые классы. Не заменяйте архивы во время работы JVM.

Прямой `loadPlugin(...)` обходит подтверждение при обнаружении: передавайте ему только доверенные контейнеры.
От начала сканирования до конца регистрации миксинов пакета конкурирующий прямой вызов завершается с
`IllegalStateException`. Повторите вызов после регистрации. Пока другой поток загружает плагин напрямую,
начать пакетную загрузку также нельзя. В строгом режиме дубликаты из источников одного уровня доверия
приводят к ошибке даже для уже активного ID.
Обычный вызов `loadPlugin(...)` для ID, которым владеет другой поток, ожидает освобождения владельца.
Реентрантный вызов того же ID из потока-владельца записывает `SKIPPED`; внешняя попытка завершается своим
результатом. При вложенных загрузках между потоками вызов, который замкнул бы цикл ожидания владения, завершается
с `IllegalStateException` вместо взаимной блокировки. Если регистрация mixin'ов прервалась частично, часть
mixin'ов могла уже зарегистрироваться, и перед повтором нужен перезапуск. Ошибка preflight до регистрации допускает
повтор. Если при сканировании после прямой загрузки найдена другая версия того же ID, активная версия остаётся
загруженной: в `getLoadResults()` есть отдельный `SKIPPED` с обеими версиями и итоговый `LOADED` для уже
загруженной версии, а зависимости сверяются с активной версией.
