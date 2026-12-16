package com.avrix.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression tests for identity-based service unregistration.
 */
@DisplayName("ServiceManager Identity Unregister Tests")
class ServiceManagerIdentityUnregisterTest {

    interface EqualService {
        /**
         * Returns the service marker.
         *
         * @return service marker
         */
        String marker();
    }

    static final class EqualServiceImpl implements EqualService {
        private final String marker;

        private EqualServiceImpl(String marker) {
            this.marker = marker;
        }

        /**
         * Returns the marker supplied at construction time.
         *
         * @return service marker
         */
        @Override
        public String marker() {
            return marker;
        }

        /**
         * Treats every {@link EqualService} implementation as equal to this instance.
         *
         * @param other object to compare
         * @return {@code true} when the other object is an {@link EqualService}
         */
        @Override
        public boolean equals(Object other) {
            return other instanceof EqualService;
        }

        /**
         * Returns a constant hash code shared by equal fixture instances.
         *
         * @return constant hash code
         */
        @Override
        public int hashCode() {
            return 1;
        }
    }

    @AfterEach
    void tearDown() {
        ServiceManager.clear();
    }

    @Test
    @DisplayName("Should remove the bound service when the exact instance is supplied")
    void shouldRemoveExactInstance() {
        EqualService instance = new EqualServiceImpl("bound");
        ServiceManager.register(EqualService.class, instance);

        boolean removed = ServiceManager.unregister(EqualService.class, instance);

        assertThat(removed).isTrue();
        assertThat(ServiceManager.contains(EqualService.class)).isFalse();
    }

    @Test
    @DisplayName("Should keep an equal but distinct bound service")
    void shouldKeepEqualButDistinctInstance() {
        EqualService bound = new EqualServiceImpl("bound");
        EqualService distinct = new EqualServiceImpl("distinct");
        ServiceManager.register(EqualService.class, bound);

        boolean removed = ServiceManager.unregister(EqualService.class, distinct);

        assertThat(bound).isEqualTo(distinct);
        assertThat(removed).isFalse();
        assertThat(ServiceManager.get(EqualService.class)).isSameAs(bound);
    }

    @Test
    @DisplayName("Should return false when no service is bound")
    void shouldReturnFalseWhenBindingIsAbsent() {
        boolean removed = ServiceManager.unregister(EqualService.class, new EqualServiceImpl("missing"));

        assertThat(removed).isFalse();
    }

    @Test
    @DisplayName("Should reject null arguments")
    void shouldRejectNullArguments() {
        assertThatThrownBy(() -> ServiceManager.unregister(null, new EqualServiceImpl("instance")))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("serviceType cannot be null");

        assertThatThrownBy(() -> ServiceManager.unregister(EqualService.class, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("instance cannot be null");
    }
}
