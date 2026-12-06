package com.avrix.mixin;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.IMixinTransformerFactory;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies the initialization flag ordering in {@link MixinHostService}.
 * <p>
 * The class currently sets {@code initialized} before the transformer factory and platform agents run, so a failed
 * first initialization makes every later {@code init()} call a silent no-op. These checks characterize that behavior.
 */
@DisplayName("MixinHostService init flag ordering verification")
class MixinHostServiceInitTest {

    private static final AtomicInteger CREATE_CALLS = new AtomicInteger();

    @Test
    @DisplayName("A failed first init is retried by the next init")
    void failedInitIsRetried() throws Exception {
        MixinHostService service = new MixinHostService();
        FailingFactory factory = new FailingFactory(true);
        service.offer(factory);

        Logger hostLogger = (Logger) LoggerFactory.getLogger(MixinHostService.class);
        Level previousLevel = hostLogger.getLevel();
        hostLogger.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> sink = new ListAppender<>();
        sink.start();
        hostLogger.addAppender(sink);
        try {
            assertThatThrownBy(service::init)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("simulated transformer creation failure");

            assertThat(readInitialized(service)).isFalse();
            assertThat(CREATE_CALLS.get()).isEqualTo(1);

            factory.fail = false;
            service.init();

            assertThat(readInitialized(service)).isTrue();
            assertThat(CREATE_CALLS.get()).isEqualTo(2);
            assertThat(sink.list)
                    .anyMatch(event -> event.getFormattedMessage().contains("Mixin host service initialized"));
        } finally {
            hostLogger.detachAppender(sink);
            sink.stop();
            hostLogger.setLevel(previousLevel);
        }
    }

    private static boolean readInitialized(MixinHostService service) throws Exception {
        Field field = MixinHostService.class.getDeclaredField("initialized");
        field.setAccessible(true);
        return field.getBoolean(service);
    }

    private static final class FailingFactory implements IMixinTransformerFactory {
        private volatile boolean fail;

        private FailingFactory(boolean fail) {
            this.fail = fail;
        }

        @Override
        public IMixinTransformer createTransformer() {
            CREATE_CALLS.incrementAndGet();
            if (fail) {
                throw new IllegalStateException("simulated transformer creation failure");
            }
            return null;
        }
    }
}
