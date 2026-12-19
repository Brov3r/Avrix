package com.avrix.plugins;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.avrix.core.KnotClassLoader;
import com.avrix.core.MixinRegistrar;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.net.URL;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static com.avrix.plugins.PluginManagerRegressionFixtures.failingEntrypoint;
import static com.avrix.plugins.PluginManagerRegressionFixtures.jar;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that phase errors identify plugins by canonical ID even when display names are identical.
 */
class DefaultPluginManagerFailureLoggingTest {
    @TempDir
    private Path root;

    @ParameterizedTest
    @ValueSource(strings = {"attach", "prepare", "initialize"})
    void shouldIncludeIdCauseAndThrowableInEveryPhaseFailure(String phase) throws Exception {
        KnotClassLoader loader = new KnotClassLoader(new URL[0], getClass().getClassLoader()) {
            /**
             * Simulates an attachment failure without registering an unusable URL.
             *
             * @param url archive requested by the manager
             * @param indexClassResources whether class resources should be indexed
             * @param classEntries parsed class resources belonging to this archive
             * @param multiRelease whether the archive declares multi-release lookup
             * @throws NullPointerException if {@code url} is null
             * @throws IllegalArgumentException if the URL cannot be represented as a valid URI
             * @throws IllegalStateException when the test selects the attachment phase
             */
            @Override
            public synchronized void addURL(URL url, boolean indexClassResources,
                                           Collection<String> classEntries, boolean multiRelease) {
                if ("attach".equals(phase)) {
                    throw new IllegalStateException("Regression attachment failed");
                }
                super.addURL(url, indexClassResources, classEntries, multiRelease);
            }

            /**
             * Simulates failure for class-free archives, which use the shorter attachment overload.
             *
             * @param url archive requested by the manager
             * @param indexClassResources whether class resources should be indexed
             * @throws NullPointerException if {@code url} is null
             * @throws IllegalArgumentException if the URL cannot be represented as a valid URI
             * @throws IllegalStateException when the test selects the attachment phase
             */
            @Override
            public synchronized void addURL(URL url, boolean indexClassResources) {
                if ("attach".equals(phase)) {
                    throw new IllegalStateException("Regression attachment failed");
                }
                super.addURL(url, indexClassResources);
            }
        };
        MixinRegistrar registrar = new MixinRegistrar() {
            /**
             * Accepts registrations after a successful fixture preflight.
             *
             * @param mixinClass declaration accepted by this fixture registrar
             */
            @Override
            public void addMixin(String mixinClass) {
            }

            /**
             * Simulates a preflight failure before any irreversible registration.
             *
             * @param mixinClasses declarations from the plugin being prepared
             * @throws IllegalArgumentException when the test selects the preparation phase
             */
            @Override
            public void validateMixins(Collection<String> mixinClasses) {
                if ("prepare".equals(phase)) {
                    throw new IllegalArgumentException("Regression preflight failed");
                }
            }
        };
        Logger logger = (Logger) LoggerFactory.getLogger(DefaultPluginManager.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (var state = new PluginManagerRegressionFixtures.Session(root, false, loader, registrar)) {
            for (String id : List.of("alpha", "beta")) {
                String declarations = "prepare".equals(phase) ? "mixins: [regression.Mixin]\n"
                        : "initialize".equals(phase) ? "entrypoint: regression.Failure\n" : "";
                jar(state.directory().resolve(id + ".jar"), id, "1.0.0", declarations,
                        "initialize".equals(phase)
                                ? Map.of("regression/Failure.class", failingEntrypoint()) : Map.of());
            }

            state.manager().loadPlugins();

            String reason = switch (phase) {
                case "attach" -> "Regression attachment failed";
                case "prepare" -> "Regression preflight failed";
                default -> "Regression initialization failed";
            };
            for (String id : List.of("alpha", "beta")) {
                assertThat(appender.list).anySatisfy(event -> {
                    assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                    assertThat(event.getFormattedMessage()).contains("plugin [" + id + "]", reason);
                    assertThat(event.getThrowableProxy()).isNotNull();
                });
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
