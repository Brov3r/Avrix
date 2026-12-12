package com.avrix.plugins;

import com.avrix.utils.Constants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/**
 * Maps filesystem-conflicting plugin identifiers to an isolated internal namespace.
 */
final class PluginDataDirectories {
    private static final String ISOLATED_ROOT = ".avrix-data";
    private static final Set<String> WINDOWS_DEVICES = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    );

    private PluginDataDirectories() {
    }

    /**
     * Derives a stable path without creating directories or depending on existing files.
     *
     * @param pluginsRoot configured directory containing plugin archives
     * @param pluginId canonical plugin identifier
     * @param archiveExtension configured archive suffix, including its leading dot
     * @return absolute normalized path preserving the legacy layout for ordinary identifiers
     */
    static Path resolve(Path pluginsRoot, String pluginId, String archiveExtension) {
        Path root = pluginsRoot.toAbsolutePath().normalize();
        int dot = pluginId.indexOf('.');
        String baseName = dot < 0 ? pluginId : pluginId.substring(0, dot);
        if (pluginId.endsWith(".")
                || WINDOWS_DEVICES.contains(baseName)
                || pluginId.equals(Constants.DISABLED_PLUGINS_FILE_NAME)
                || pluginId.endsWith(Constants.PLUGIN_EXTENSION)
                || pluginId.endsWith(archiveExtension.toLowerCase(Locale.ROOT))) {
            String encodedId = HexFormat.of().formatHex(pluginId.getBytes(StandardCharsets.UTF_8));
            // A leading dot cannot start a valid plugin ID, so no plugin can claim this namespace.
            return root.resolve(ISOLATED_ROOT).resolve("id-" + encodedId);
        }
        return root.resolve(pluginId);
    }

    /**
     * Creates a directory lazily without following links below its storage root.
     * <p>
     * The caller-selected root may itself resolve through a link. Managed child directories, including the isolated
     * namespace, must resolve to their own paths rather than to another plugin's directory. Callers must not replace
     * directories concurrently; returning a writable path is not a filesystem sandbox.
     *
     * @param directory absolute normalized data directory
     * @throws IOException if creation fails or a managed directory is a link or junction
     */
    static void create(Path directory) throws IOException {
        Path root = directory.getParent();
        if (root == null) {
            Files.createDirectories(directory);
            return;
        }
        if (root.endsWith(ISOLATED_ROOT)) {
            root = root.getParent();
        }
        Files.createDirectories(root);
        Path current = root.toRealPath();
        for (Path part : root.relativize(directory)) {
            Path candidate = current.resolve(part);
            try {
                Files.createDirectory(candidate);
            } catch (FileAlreadyExistsException ignored) {
                // Existing paths still need real-path validation, including Windows junctions.
            }
            if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(candidate)
                    || !candidate.toRealPath().equals(candidate)) {
                throw new IOException("Data directory is not an isolated directory (links are not allowed): "
                        + candidate);
            }
            current = candidate;
        }
    }
}
