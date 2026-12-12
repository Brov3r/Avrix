package com.avrix.utils;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies UTF-8 properties and the documented checked parsing failure.
 */
class LoaderPropertiesTest {
    @Test
    void shouldReadUtf8Properties() throws IOException {
        ByteArrayInputStream stream = new ByteArrayInputStream("name=Загрузчик\n".getBytes(StandardCharsets.UTF_8));

        Properties properties = LoaderProperties.load(stream);

        assertThat(properties.getProperty("name")).isEqualTo("Загрузчик");
    }

    @Test
    void shouldWrapMalformedUnicodeEscapeAsIOException() {
        assertThatThrownBy(() -> LoaderProperties.load(malformedProperties()))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("parse loader properties")
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldExposeCheckedParsingFailureThroughClasspathReader() {
        ClassLoader loader = new ClassLoader(null) {
            /**
             * Supplies malformed packaged properties to verify the reader's error contract.
             *
             * @param name requested classpath resource name
             * @return properties stream for the loader resource, or null for other resources
             */
            @Override
            public InputStream getResourceAsStream(String name) {
                return LoaderProperties.RESOURCE_NAME.equals(name) ? malformedProperties() : null;
            }
        };

        assertThatThrownBy(() -> LoaderProperties.read(loader))
                .isInstanceOf(IOException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    private static InputStream malformedProperties() {
        return new ByteArrayInputStream("version=\\uZZZZ\n".getBytes(StandardCharsets.UTF_8));
    }
}
