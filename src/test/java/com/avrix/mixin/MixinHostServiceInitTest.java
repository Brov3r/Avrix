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

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies initialization retry and idempotence through transformer-factory calls.
 */
@DisplayName("MixinHostService init flag ordering verification")
class MixinHostServiceInitTest {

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

            assertThat(factory.createCalls.get()).isEqualTo(1);

            factory.fail = false;
            service.init();

            assertThat(factory.createCalls.get()).isEqualTo(2);
            assertThat(sink.list)
                    .anyMatch(event -> event.getFormattedMessage().contains("Mixin host service initialized"));
            service.init();
            assertThat(factory.createCalls.get()).as("successful initialization is idempotent").isEqualTo(2);
        } finally {
            hostLogger.detachAppender(sink);
            sink.stop();
            hostLogger.setLevel(previousLevel);
        }
    }

    private static final class FailingFactory implements IMixinTransformerFactory {
        private final AtomicInteger createCalls = new AtomicInteger();
        private volatile boolean fail;

        private FailingFactory(boolean fail) {
            this.fail = fail;
        }

        /**
         * Records initialization attempts and optionally rejects transformer creation.
         *
         * @return {@code null} because this fixture needs no transformer implementation
         * @throws IllegalStateException if failure simulation is enabled
         */
        @Override
        public IMixinTransformer createTransformer() {
            createCalls.incrementAndGet();
            if (fail) {
                throw new IllegalStateException("simulated transformer creation failure");
            }
            return null;
        }
    }
}
