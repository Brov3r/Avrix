[Главная](../wiki-language.md) > [Документация](wiki-main.md) > Быстрый старт

# 🏃 Быстрый старт (Запуск Avrix)

[Игрок Steam](#-пользователи-steam-рекомендуется) ·
[Ручной запуск и сервер](#-ручной-запуск-java--jar--выделенный-сервер) ·
[Первый плагин](#-быстрый-старт-разработка-плагинов)

## 🎮 Пользователи Steam (рекомендуется)

Рекомендуемый способ установки для Steam — Workshop-мод Avrix.

1. Подпишитесь на [Workshop-мод Avrix](https://steamcommunity.com/sharedfiles/filedetails/?id=3833849848).
2. Откройте **Steam → Project Zomboid → Свойства → Параметры запуска** и добавьте профиль для вашей платформы:

   **Windows (Normal Launch):**

   ```text
   -pzexeconfig ..\..\workshop\content\108600\3833849848\mods\Avrix\libs\Avrix-windows.json
   ```

   **Linux:**

   ```text
   -pzexeconfig ../../../workshop/content/108600/3833849848/mods/Avrix/libs/Avrix-linux.json
   ```

3. Запустите Project Zomboid через **Normal Launch**.
4. Включите Avrix и Workshop-моды с его плагинами в игровом меню **Mods**. Avrix загружает `jarPlugins` только из
   активных модов. Классическая папка `plugins/` при этом продолжает работать независимо.
5. Полностью закройте игру и снова используйте **Normal Launch**. Изменения списка активных Java-модов действуют
   только после перезапуска.

6. В окне подтверждения разрешите только доверенные Java-плагины и нажмите **Apply**.
   Снятая галочка означает запрет; **Remember for future launches** сохраняет решения.
   Одобренные плагины загружаются в этом запуске — ещё один перезапуск не нужен.
7. Проверьте `logs/avrix-<timestamp>.log`: есть `Starting Avrix Launcher` и строки `Loaded plugin`
   с ID нужных плагинов. Одна надпись `Avrix mod v...` в игре не подтверждает работу Java-загрузчика.

> [!IMPORTANT]
> Workshop-профиль работает через обычный нативный лаунчер. Он не работает с Alternate Launch
> (`ProjectZomboid64.bat` / `start-server.sh`). Поддержка macOS экспериментальная и не проверена, в том числе при
> ручном запуске через `java -jar`. Примеры не гарантируют работу игры на macOS.

Если плагин не появился, см. [диагностику](loader/wiki-workshop.md#-диагностика).
`-pzexeconfig` — аргумент нативного лаунчера; дополнительные JVM-аргументы идут до разделителя `--` игры.

## 🖥️ Ручной запуск (java -jar / выделенный сервер)

Этот способ предназначен для выделенных серверов, не-Steam установок и разработки. Workshop-мод для него не нужен.

1. Проверьте `java -version`: нужна Java 25. Скачайте `Avrix-Loader-<version>.jar` со
   страницы [Releases](https://github.com/Brov3r/Avrix/releases) на GitHub.
2. Поместите JAR в корневую папку клиента или сервера Project Zomboid (например,
   `C:\Program Files (x86)\Steam\steamapps\common\ProjectZomboid`).
3. Перейдите в эту папку и запустите Avrix. В PowerShell замените `<version>` версией скачанного файла:

```powershell
Set-Location "C:\Path\To\ProjectZomboid"
java -jar .\Avrix-Loader-<version>.jar
```

4. Для ручной установки доверенного плагина поместите его JAR в `<game-root>/plugins/` и перезапустите процесс.
   Эта папка загружается **без подтверждения**, независимо от активных игровых модов.
5. Проверьте старт и ID плагинов в `logs/avrix-<timestamp>.log`.

Клиент или сервер определяется по установке, а не по `-nosteam`. Этот аргумент только отключает Steam.
На Linux используйте `./Avrix-Loader-<version>.jar`. Настройка `Mods=`, имя сервера и первая выдача разрешений —
в [разделе сервера](loader/wiki-workshop.md#-выделенный-сервер).

### ⚙️ Параметры запуска

JVM-параметры указываются до `-jar`, а аргументы загрузчика и игры — после имени JAR:

```powershell
java -Dconsole.level=DEBUG -jar .\Avrix-Loader-<version>.jar --strict
```

| Параметр | Когда нужен |
|---|---|
| `-Dconsole.level=DEBUG` | Подробный вывод; уровни: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR` |
| `-Davrix.log.dir=...` | Другой каталог логов |
| `-Davrix.game.dir="C:\Path\To\ProjectZomboid"` | Явный выбор установки |
| `-Davrix.environment=client` или `server` | Исправить неверное определение стороны |
| `--no-redirect-log` | Оставить исходный вывод игры, не перенаправляя его в лог Avrix |
| `--strict` | Останавливать запуск при ошибках плагинов, зависимостей, конфликтов и трансформаций |

Рабочий каталог процесса **должен быть корнем выбранной игры**. `avrix.game.dir` и `user.dir` его не меняют;
в IDE задайте working directory отдельно. Относительный каталог плагинов разрешается от корня игры.
Альтернативы для пути: `-Dzomboid.dir`, `AVRIX_GAME_DIR`, `ZOMBOID_DIR`; для стороны — `AVRIX_ENVIRONMENT`.
Обычно сторона определяется автоматически: сначала по `mainClass` в `ProjectZomboid64.json`, затем по файлам установки.

### 🧯 Ошибки и логи

Без `--strict` обычные ошибки плагинов логируются, и загрузчик по возможности продолжает работу.
Ошибка регистрации, оставившая небезопасное состояние Mixin, или ошибка entrypoint после регистрации любых
миксинов останавливает запуск **в любом режиме**. Фатальные ошибки JVM не считаются обычными ошибками плагина.

Неизвестный `environment` в metadata даёт предупреждение и `both`, а при `--strict` — ошибку.
Ошибочная структура metadata, неизвестные стороны в `entrypoints`/`mixins` и повторные YAML-ключи всегда отклоняются.
Неизвестные ключи верхнего уровня, повторные `loadBefore`/`loadAfter` и пустые элементы списков дают предупреждения.

- Каждый запуск пишет `logs/avrix-<timestamp>.log`: ротация по 10 MB, хранение 7 дней, общий лимит 1 GB.
  Старые запуски очищаются по тем же лимитам при старте.
- Файл сохраняет `DEBUG` и выше; `-Dconsole.level=TRACE` добавляет TRACE только в консоль.
- `[stack]` — продолжение исключения, а не отдельный сбой. Другие префиксы к перенаправленным сообщениям не добавляются.
- Перенаправленный текст читается в кодировке источника. Очень длинная строка может выводиться частями, без потери текста.
- `[Avrix logging ERROR]` означает сбой самого логирования: проверьте место и права записи, файл может быть неполным.
  Для сравнения с исходным выводом используйте `--no-redirect-log`.

---

## 🚫 Отключение плагинов

Чтобы отключить плагин, не удаляя его из папки `plugins/`, создайте `plugins/disabled.txt`.

В каждой непустой строке указывается `id` плагина или имя JAR-файла. Регистр не важен. Строки, начинающиеся с `#`, и
inline-комментарии игнорируются. Файл читается как UTF-8; BOM в начале файла игнорируется.

```text
# plugins/disabled.txt
my-plugin
old-mod.jar
```

Список действует для `plugins/` и для `jarPlugins` активных модов. После изменения перезапустите процесс:
отключённые плагины получат статус `SKIPPED` в отчёте загрузки.

---

## 💻 Быстрый старт (Разработка плагинов)

Установите **JDK 25** и Gradle с поддержкой Java 25. Для этого примера не нужны классы игры,
Shadow или тестовые библиотеки.

### 📁 1. Создайте проект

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

### 🧱 2. Настройте `build.gradle`

Замените `vX.Y.Z` реальным совместимым тегом Avrix, доступным в JitPack, сохранив ведущую `v`.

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

Если обращаетесь к классам игры, добавьте только нужные игровые JAR как `compileOnly files(...)`.
Не включайте Avrix, игру, SLF4J, Mixin или MixinExtras в свой JAR.

### 📝 3. Добавьте `metadata.yml`

**Схема 2 — основная и рекомендуемая для новых плагинов.** Схема 1 поддерживается только для обратной совместимости;
существующие манифесты можно оставить без изменений.

Создайте `src/main/resources/metadata.yml`; Gradle поместит его в корень JAR:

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

**🖼️ Иконка (необязательно).** Добавьте `src/main/resources/icon.png`: Gradle поместит её в корень JAR
рядом с `metadata.yml`. Стандартная конфигурация Avrix распознаёт её по имени; поле `icon:` в YAML не добавляют.

`PluginData.getPluginIconURI()` возвращает URI иконки, а `openIconStream()` открывает её для чтения.
Если иконки нет, оба метода возвращают `Optional.empty()`. Полученный поток нужно закрыть, например через
try-with-resources; при ошибке открытия `openIconStream()` выбрасывает `IOException`.

### ☕ 4. Добавьте точку входа

Файл `src/main/java/com/example/exampleplugin/ExamplePlugin.java`:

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

### 📦 5. Соберите и проверьте

В корне проекта выполните `gradle wrapper`, затем:

```powershell
.\gradlew.bat build
```

Результат — `build/libs/ExamplePlugin-1.0.0.jar`. При остановленной игре скопируйте его в
`<game-root>/plugins/`, затем запустите игру через Avrix.
В логе должны появиться `Example Plugin [example-plugin] v1.0.0 initialized successfully!`
и `Loaded plugin` с `example-plugin@1.0.0`.

Для обновления остановите процесс, замените JAR и запустите снова: hot reload нет.
Дальше: [миксины](loader/wiki-mixin.md), [сервисы](loader/wiki-services.md),
[публикация в Workshop](loader/wiki-workshop.md#-структура-мода-с-плагином).

Справочник ниже: [metadata](#-справочник-metadata) · [lifecycle](#-жизненный-цикл-плагина) ·
[стороны и схема 2](#-метаданные-с-учётом-стороны-schema-2).

## 📝 Справочник metadata

Обе схемы требуют `schema`, `id`, `name` и SemVer-строку `version`.
Версии и ограничения заключайте в кавычки. При изменении версии в Gradle обновляйте и `metadata.yml`;
в минимальном примере автоматической подстановки нет.

| Поле | Правило |
|---|---|
| `schema` | `2` — основная и рекомендуемая; `1` — только для обратной совместимости |
| `id` и ссылки на ID | `[a-z0-9][a-z0-9._-]{0,63}`, без заглавных букв и пробелов |
| `environment` | `"*"` / `"both"` (по умолчанию), `"client"` или `"server"`; фильтрует весь плагин |
| `entrypoints` | Списки классов `Plugin` в `main` / `client` / `server`; нужен доступный конструктор без аргументов. Для библиотеки/набора миксинов секцию можно опустить |
| `mixins` | Списки имён классов (FQCN) в `common` / `client` / `server`, не пути к `.mixins.json`; см. [пример](loader/wiki-mixin.md) |
| `description`, `license`, `authors`, `contacts` | Необязательные описание, лицензия и списки авторов/контактов |

`avrix-loader`, `project-zomboid` и `java` — зарезервированные ID, их нельзя присвоить своему плагину.
Для требований к загрузчику, игре или текущей JVM задайте обычные зависимости:

```yaml
dependencies:
  avrix-loader: ">=2.7.0"
  project-zomboid: ">=42.21.0"
  java: ">=25.0.0"
  core-api: ">=1.2.0"
loadAfter: ["optional-plugin"]
conflicts: ["legacy-plugin"]
```

`java` доступен с Avrix 2.7.0 и означает **JVM, выполняющую загрузчик**, а не JDK из `PATH`.
Версия берётся из `Runtime.version()` как `feature.interim.update`:
`25.0.4.1+...` → `25.0.4`, `25` → `25.0.0`. Формат зависимости одинаков в обеих схемах metadata.

Для диапазона от Java 25 до Java 27 (не включая 27) используйте `java: ">=25.0.0 & <27.0.0"`:
`&` объединяет обе границы.

### 🔗 Зависимости и порядок

- `dependencies` — map «ID → ограничение SemVer», не список. Зависимость обязательна и запускается перед потребителем.
  В обеих схемах пустое значение, `null` и `~` означают **обязательную любую версию**, как `"*"`.
  Пустая строка `""` недопустима.
- `loadBefore` / `loadAfter` задают порядок, но не требуют установки указанного плагина.
  Неизвестный ID даёт предупреждение.
- `"*"` в порядке — пожелание загрузиться раньше/позже всех. Оно уступает зависимостям, в том числе транзитивным,
  и явному порядку. Явные циклы — ошибка; два направления `"*"` одновременно недопустимы.
- `conflicts` — список несовместимых ID; достаточно объявления с одной стороны.
  Отсутствующий ID игнорируется, установленный конфликт даёт предупреждение, а с `--strict` останавливает разрешение порядка.
  Это не [дубликаты классов](loader/wiki-services.md#-конфликты-classpath).

### 🧼 Отображаемый текст

Имена, авторы, контакты и лицензия выводятся одной строкой; описание сохраняет переводы строк и табуляцию.
Управляющие символы, ESC и bidi-форматирование удаляются или заменяются пробелами; CR/CRLF приводятся к LF.
Это касается и отображаемых значений `mod.info`, но не меняет identity Mod ID.
ID плагинов, версии, классы, хэши и пути проверяются отдельно, а не «исправляются» для отображения.
Такая очистка не делает Java-код безопасным.

<a id="жизненный-цикл-плагина"></a>

## 🔄 Жизненный цикл плагина

`Plugin` предоставляет два callback'а жизненного цикла:

- `onInitialize(PluginData)` вызывается один раз для каждого активного экземпляра entrypoint'а — после подключения
  всех JAR-файлов плагинов и регистрации всех активных миксинов, но до запуска игры. Callback получает снапшот
  `PluginData` с обработчиками плагина (см. ниже). Здесь следует захватывать ресурсы и регистрировать сервисы.
- `onShutdown()` вызывается при завершении загрузчика в порядке, строго обратном инициализации. Реализация по
  умолчанию ничего не делает. Он также вызывается, если `onInitialize()` завершился ошибкой после создания
  экземпляра: очистка должна учитывать частично инициализированные поля и освобождать уже захваченные ресурсы.

Для пакета плагинов инициализация идёт так:

1. Сначала регистрируются все активные миксины: `mixins.common` вместе с подходящим списком `client` или `server`
   либо плоский список схемы 1.
2. Плагины инициализируются в разрешённом топологическом порядке (`dependencies`, `loadAfter`, `loadBefore`).
3. Внутри одного плагина классы `entrypoints.main` идут в порядке объявления, затем активный список стороны
   (`client` на клиенте, `server` на сервере).

Завершение идёт строго в обратном порядке: для каждого плагина в обратном топологическом порядке сначала
entrypoint'ы активной стороны в обратном порядке объявления, затем `main` в обратном порядке объявления.

Если один entrypoint завершается ошибкой, уже созданные обработчики этого плагина получают `onShutdown()`
в обратном порядке; плагин не считается загруженным.

`PluginData` — неизменяемый снапшот, а не обновляемый список обработчиков:

| Метод | Что возвращает |
|---|---|
| `instances()` в callback | Уже созданные обработчики, включая текущий; более поздние не добавятся в этот снапшот |
| `instances()` у итогового дескриптора | Все активные обработчики плагина |
| `instance()` / `getPluginInstance()` | Первый созданный обработчик (`null` / пустой `Optional`, если нет); не обязательно текущий |

У библиотеки или набора миксинов без entrypoint'ов список пуст.

Правила владения сервисами — в [разделе сервисов](loader/wiki-services.md).
Интеграции могут получить результаты последней попытки через `PluginManager.getLoadResults()` —
неизменяемый список `PluginLoadResult` со статусами `LOADED`, `FAILED` и `SKIPPED`. `PluginManager.close()` завершает
загруженные плагины в обратном порядке и вызывается загрузчиком автоматически при остановке JVM.

### 💾 Каталог данных плагина

`PluginData.getDataDirectory()` возвращает записываемый каталог плагина, обычно `<pluginsDir>/<plugin-id>`.
Путь абсолютный и нормализованный. Каталог создаётся лениво при первом вызове, а не при подключении архива, поэтому
плагин, который его не запрашивает, ничего не создаёт. Все entrypoint'ы одного плагина получают один и тот же путь.
Для synthetic- и core-дескрипторов возвращается `Optional.empty()`. Если создать каталог не удалось, метод выбрасывает
`UncheckedIOException`.

Получайте путь через API, а не составляйте самостоятельно:

- Конфликтующие ID используют `<pluginsDir>/.avrix-data/id-<hex>` (UTF-8 ID в hex).
  Это ID с завершающей точкой, имена устройств Windows с расширениями или без, `disabled.txt`,
  ID с окончанием `.jar` или настроенным расширением архивов. Правило одинаково на всех ОС.
- Старые данные не переносятся автоматически. Сохраните копию, проверьте владельца данных и перенесите их
  при остановленной игре.
- Управляемые каталоги данных не могут быть симлинками или junction.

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

`<pluginsDir>` — это настроенный каталог плагинов, а не корень игры.

---

## 🌓 Метаданные с учётом стороны (schema 2)

В схеме 2 один JAR может объявлять общие и отдельные клиентские/серверные entrypoint'ы и миксины:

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

- Каждый список может содержать несколько реализаций `Plugin`; они инициализируются в порядке объявления.
- `entrypoints.main` и `mixins.common` активны на обеих сторонах. Списки `client` и `server` активны только в
  соответствующем окружении.
- Верхнеуровневый `environment` по-прежнему фильтрует плагин целиком. Например, `environment: "server"` не даёт
  плагину загрузиться на клиенте, поэтому его `entrypoints.client` и `mixins.client` никогда не выполняются.
- Если активное окружение — `both` или `auto`, активны только объявления `main`/`common`; списки `client` и
  `server` пропускаются.
- Для обратной совместимости схема 1 сохраняет одиночный `entrypoint` (строка; можно опустить или задать `""`)
  и плоский список `mixins`; секция `entrypoints` и map `mixins` в ней не допускаются.
  Схема 2 также принимает эти старые формы как сокращения для `entrypoints.main` и `mixins.common`.
- Одновременное объявление `entrypoint` и `entrypoints` недопустимо.
- Неизвестные имена сторон внутри `entrypoints` или `mixins` отклоняются: для entrypoints допустимы только
  `main`/`client`/`server`, для mixins — `common`/`client`/`server`.
- Повторяющиеся имена классов пропускаются; используется первое вхождение. Каждый entrypoint должен реализовывать
  `Plugin` и иметь доступный конструктор без аргументов. Элементы `mixins` остаются FQCN, а не путями к ресурсам.

Во время выполнения `Metadata.entrypointsFor(Environment)` и `Metadata.mixinsFor(Environment)` вычисляют
эффективные списки: main/common плюс активную сторону. Legacy-аксессоры `entrypoint()` и `mixins()` сохраняют
представление схемы 1: `entrypoint()` возвращает первый основной entrypoint, а `mixins()` — общий список
(`mixins.common`); для схемы 1 это исходные одиночный entrypoint и плоский список.

Это шаблон: создайте каждый объявленный класс или уберите ненужный список.
Все entrypoint'ы используют тот же `Plugin.onInitialize(PluginData)`, что и минимальный пример.
Не обращайтесь к клиентским классам из общего или серверного кода.

С `loadAfter: ["core"]`, `entrypoints.main: [A, B]` и `entrypoints.client: [C]` клиентский запуск инициализирует
`core`, затем A, B и C; при завершении вызываются C, B и A в обратном порядке. Полные правила пакетной
инициализации — в разделе [Жизненный цикл плагина](#-жизненный-цикл-плагина).

Эти списки лишь распределяют код по сторонам в рамках одного пакета инициализации. Это не фазы entrypoint'ов
`preLaunch` из Fabric: Avrix не добавляет `preLaunch` или пользовательские типы entrypoint'ов, а клиентские
объявления не выполняются в отдельной более поздней фазе. В одном процессе активна только одна сторона.

> [!NOTE]
> Схема 2 поддерживается начиная с Avrix 2.6.0.

---

## 🧪 Запуск из IDE

В репозитории **самого Avrix**, не в минимальном проекте плагина:

```powershell
.\gradlew.bat runClient -PpzClientDir="C:\Path\To\ProjectZomboid"
.\gradlew.bat runServer -PpzServerDir="C:\Path\To\Project Zomboid Dedicated Server"
```

Без свойств задачи ищут типовые Steam-пути Windows/Linux. Альтернатива — переменные `PZ_CLIENT_DIR` /
`PZ_SERVER_DIR`. `runServer` оставляет ввод для команд сервера. Поиск путей macOS и запуск на ней не проверены;
`runClient` добавляет `-XstartOnFirstThread`.
