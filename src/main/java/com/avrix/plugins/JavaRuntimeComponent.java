package com.avrix.plugins;

import com.avrix.core.Environment;
import com.avrix.core.Metadata;

/**
 * Describes the running Java runtime as a synthetic core dependency.
 */
final class JavaRuntimeComponent {
    static final String ID = "java";

    private JavaRuntimeComponent() {
    }

    static Metadata metadata(Runtime.Version version) {
        return new Metadata.Builder()
                .id(ID)
                .name("Java")
                .version(version.feature() + "." + version.interim() + "." + version.update())
                .environment(Environment.BOTH)
                .build();
    }
}
