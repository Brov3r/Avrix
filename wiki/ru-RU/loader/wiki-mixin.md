[Главная](../../wiki-language.md) > [Документация](../wiki-main.md) > Миксины

# ⚡ Трансформация байт-кода и Миксины

Avrix использует среду SpongePowered Mixin, поддерживаемую [FabricMC](https://github.com/FabricMC/Mixin), и включает
[MixinExtras](https://github.com/LlamaLad7/MixinExtras). Классы миксинов регистрируются из метаданных плагина; файл
`.mixins.json` не нужен.

---

## 🧰 Поддерживаемые аннотации

Миксины плагинов используют стандартные аннотации SpongePowered Mixin (`@Mixin`, `@Inject`, `@Overwrite`,
`@Redirect`, `@Accessor`, `@Invoker`, `@ModifyArgs` и другие). Аннотации MixinExtras, например `@WrapOperation`,
`@ModifyExpressionValue`, `@Local` и `@Share`, также поддерживаются.

Перечисляйте accessor/invoker-интерфейсы в списках `mixins` как обычные миксины, включая интерфейсы со static-методами.
Зарегистрированные в Mixin синтетические классы, например обёртки аргументов
`@ModifyArgs` и перенесённые анонимные классы, создаются по запросу; сгенерированные имена не нужно добавлять в metadata.

---

## 🧱 Зависимости в `build.gradle`

Зависимость Avrix из [минимального проекта](../wiki-quick-start.md#-быстрый-старт-разработка-плагинов), подключённая
как `compileOnly`, — fat JAR: Mixin и MixinExtras с их аннотациями уже внутри. Для этого примера отдельные
зависимости не нужны. Не включайте эти библиотеки в свой плагин: во время работы их предоставляет Avrix.

---

## 🧪 Рабочий пример без классов игры

Начните с [минимального плагина](../wiki-quick-start.md#-быстрый-старт-разработка-плагинов).
Добавьте в его `metadata.yml` схемы 2:

```yaml
mixins:
  common:
    - "com.example.exampleplugin.mixin.GreetingMixin"
```

Создайте `src/main/java/com/example/exampleplugin/target/Greeting.java`:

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

Создайте `src/main/java/com/example/exampleplugin/mixin/GreetingMixin.java`:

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

В `ExamplePlugin.java` импортируйте `com.example.exampleplugin.target.Greeting`
и добавьте в `onInitialize`:

```java
LOGGER.info("Mixin result: {}", new Greeting().getGreeting("Alex"));
```

Соберите JAR и установите его при остановленной игре, как в быстром старте.
После запуска Avrix ожидайте `Mixin result: Welcome, Alex`. `Hello, Alex` означает, что трансформация не применилась.

Элементы списков `mixins` — полные имена классов, не пути к JSON. `common` применяется на обеих сторонах;
для клиентских/серверных миксинов используйте списки `client` / `server`
([правила сторон](../wiki-quick-start.md#-метаданные-с-учётом-стороны-schema-2)).
Для реальной игры сверяйте целевой класс и **полный дескриптор метода** с вашей сборкой игры:
учебный пример не подтверждает сигнатуры Project Zomboid.

---

## 🔄 Порядок и ограничения

Все JAR-файлы плагинов подключаются, а все активные миксины регистрируются одним пакетом подготовки — до запуска
первого инициализатора плагинов. В этот пакет входят `mixins.common` и подходящий список `client` или `server`.
Поэтому `onInitialize` может загружать целевые классы, не опасаясь гонки с регистрацией миксинов другого плагина.
`loadBefore` / `loadAfter` управляют порядком плагинов и, следовательно, порядком применения нескольких
конфигураций миксинов к одной цели. Инициализаторы плагинов запускаются после готовности всего пакета, а не сразу
после миксинов своего плагина.

Объявления каждого плагина проверяются до регистрации. Объявление отклоняется, если класс отсутствует, не имеет
аннотации `@Mixin`, не объявляет цели или находится в одном пакете с целью. Если ошибка регистрации могла оставить
частичное состояние, запуск прерывается даже без `--strict`. Ошибки entrypoint после регистрации любых миксинов тоже
прерывают запуск: уже зарегистрированные или применённые трансформации нельзя безопасно откатить.

Держите миксины в отдельном именованном пакете без обычных классов.
Не помещайте цели в этот пакет или его подпакеты, включая пакеты миксинов других плагинов, независимо от порядка
регистрации. Проверка читает байткод без загрузки целей, но не гарантирует совпадение инъекции с сигнатурами методов
текущей игры. Все миксины должны быть зарегистрированы до первой загрузки целей; hot reload и повторной трансформации
уже загруженных классов нет.

Сгенерированные конфигурации следуют режиму строгости загрузчика. В strict-режиме неудачный миксин обязателен и
прерывает загрузку классов; без `--strict` класс загружается без неудавшейся трансформации, а ошибка записывается
в лог.

Multi-release JAR поддерживаются для обычных классов, целей миксинов и wildcard-поиска классов.

В ядре загрузчика нет настраиваемой квоты на общее число плагинов или миксинов; практические лимиты задают JVM и
Mixin. Итоговый байткод каждого метода, включая целевой метод после инъекций, должен иметь длину массива инструкций
`code_length` внутри атрибута `Code` не более 65 535 байт; это не размер всего атрибута `Code`. Каждый класс также
ограничен constant pool самой JVM (`constant_pool_count` меньше 65 536); крупный класс миксина или цели может
исчерпать этот лимит даже при подходящем `code_length` методов. Сгенерированный helper-метод `@Inject` имеет
собственный лимит `code_length`, отдельный от инструкций, добавленных в место вызова целевого метода. Приоритет
сгенерированных конфигураций миксинов растёт вместе с порядком регистрации и больше не сбрасывается через каждые
100 000 конфигураций. Технический максимум счётчика синтетических конфигураций на JVM —
`Integer.MAX_VALUE - 1000 = 2 147 482 647`; это не гарантия вместимости (переполнение отклоняется).

Для диагностики включите `-Dconsole.level=DEBUG`: успешная регистрация содержит класс миксина и его цели.
Владелец в сообщениях Mixin — ID плагина из metadata, не Workshop ID.
`CallbackInfo` для `void` и `CallbackInfoReturnable<T>` для возвращаемого значения — стандартные параметры `@Inject`.

---

## 📚 Обучающие материалы

* [Fabric Mixin](https://github.com/FabricMC/Mixin) — поддерживаемая среда Mixin, используемая Avrix.
* [MixinExtras](https://github.com/LlamaLad7/MixinExtras) — дополнительные инъекторы и синтаксический сахар.
* [Введение в Mixin (FabricMC Wiki)](https://fabricmc.net/wiki/tutorial:mixin_introduction) — базовые точки
  внедрения (`HEAD`, `RETURN`, `INVOKE`).
* [Документация SpongePowered Mixin](https://github.com/SpongePowered/Mixin/wiki) — аксессоры полей, работа с
  локальными переменными и продвинутые точки внедрения.
