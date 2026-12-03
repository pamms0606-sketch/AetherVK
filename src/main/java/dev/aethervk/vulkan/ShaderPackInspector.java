package dev.aethervk.vulkan;

import net.minecraft.client.Minecraft;
import org.slf4j.Logger;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Read-only, bounded inspection of a selected shader pack. Does not compile or run its shaders. */
public final class ShaderPackInspector {
    private static final String PACK_PROPERTY = "aethervk.inspectShaderPack";
    private static final int MAX_ZIP_ENTRIES = 20_000;
    private static final int MAX_DIRECTORY_ENTRIES = 20_000;
    private static final int MAX_PROPERTIES_BYTES = 256 * 1024;
    private static final Set<String> SHADER_EXTENSIONS = Set.of(".vsh", ".fsh", ".csh", ".gsh", ".tcs", ".tes", ".glsl");

    private ShaderPackInspector() {}

    public static void inspectIfRequested(Logger logger) {
        String requested = System.getProperty(PACK_PROPERTY, "").trim();
        if (requested.isEmpty()) {
            return;
        }

        try {
            Path gameDirectory = Minecraft.getInstance().gameDirectory.toPath().toRealPath();
            Path shaderpacksDirectory = gameDirectory.resolve("shaderpacks").normalize();
            Files.createDirectories(shaderpacksDirectory);
            Path realShaderpacksDirectory = shaderpacksDirectory.toRealPath();
            Path candidate = realShaderpacksDirectory.resolve(requested).normalize();
            if (!candidate.startsWith(realShaderpacksDirectory)) {
                throw new IOException("Selected pack path must stay inside the game's shaderpacks directory.");
            }
            Path pack = candidate.toRealPath();
            if (!pack.startsWith(realShaderpacksDirectory)) {
                throw new IOException("Selected pack resolves outside the game's shaderpacks directory.");
            }

            if (Files.isDirectory(pack)) {
                inspectDirectory(pack, logger);
            } else if (Files.isRegularFile(pack) && pack.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                inspectZip(pack, logger);
            } else {
                throw new IOException("Selected entry is neither a shader-pack folder nor a .zip file.");
            }
        } catch (IOException | RuntimeException error) {
            logger.warn("[AetherVK] Could not inspect shader pack '{}': {}", requested, error.getMessage());
        }
    }

    private static void inspectDirectory(Path pack, Logger logger) throws IOException {
        Path shaderRoot = findShaderDirectory(pack);
        List<String> programs = new ArrayList<>();
        int visited = 0;
        try (var paths = Files.walk(shaderRoot)) {
            var iterator = paths.filter(Files::isRegularFile).iterator();
            while (iterator.hasNext()) {
                Path file = iterator.next();
                if (++visited > MAX_DIRECTORY_ENTRIES) {
                    throw new IOException("Shader directory contains too many files to inspect safely.");
                }
                String relative = shaderRoot.relativize(file).toString().replace('\\', '/');
                if (isShaderFile(relative)) {
                    programs.add(relative);
                }
            }
        }
        programs.sort(Comparator.naturalOrder());
        Properties properties = null;
        Path propertiesPath = shaderRoot.resolve("shaders.properties");
        if (Files.isRegularFile(propertiesPath)) {
            long size = Files.size(propertiesPath);
            if (size > MAX_PROPERTIES_BYTES) {
                throw new IOException("shaders.properties exceeds 256 KiB.");
            }
            try (InputStream input = Files.newInputStream(propertiesPath)) {
                properties = loadProperties(input);
            }
        }
        logSummary(pack, shaderRoot, programs, properties, logger);
    }

    private static Path findShaderDirectory(Path pack) throws IOException {
        Path found = null;
        int visited = 0;
        try (var paths = Files.walk(pack, 6)) {
            var iterator = paths.filter(Files::isDirectory).iterator();
            while (iterator.hasNext()) {
                Path directory = iterator.next();
                if (++visited > MAX_DIRECTORY_ENTRIES) {
                    throw new IOException("Pack folder contains too many directories to inspect safely.");
                }
                Path name = directory.getFileName();
                if (name != null && name.toString().equals("shaders")
                        && (found == null || directory.getNameCount() < found.getNameCount())) {
                    found = directory;
                }
            }
        }
        if (found == null) {
            throw new IOException("Pack does not contain a shaders directory within six folder levels.");
        }
        return found;
    }

    private static void inspectZip(Path pack, Logger logger) throws IOException {
        try (ZipFile zip = new ZipFile(pack.toFile())) {
            List<ZipEntry> entries = new ArrayList<>();
            String shaderPrefix = null;
            Enumeration<? extends ZipEntry> enumeration = zip.entries();
            while (enumeration.hasMoreElements()) {
                if (entries.size() >= MAX_ZIP_ENTRIES) {
                    throw new IOException("ZIP contains more than 20,000 entries.");
                }
                ZipEntry entry = enumeration.nextElement();
                String name = entry.getName();
                if (isSafeEntryName(name)) {
                    entries.add(entry);
                    String[] parts = name.split("/");
                    for (int i = 0; i < parts.length; i++) {
                        if (parts[i].equals("shaders")) {
                            String prefix = String.join("/", java.util.Arrays.copyOfRange(parts, 0, i + 1)) + "/";
                            if (shaderPrefix == null || prefix.length() < shaderPrefix.length()) {
                                shaderPrefix = prefix;
                            }
                            break;
                        }
                    }
                }
            }
            if (shaderPrefix == null) {
                throw new IOException("ZIP does not contain a shaders directory.");
            }

            List<String> programs = new ArrayList<>();
            ZipEntry propertiesEntry = null;
            String propertiesName = shaderPrefix + "shaders.properties";
            for (ZipEntry entry : entries) {
                String name = entry.getName();
                if (!name.startsWith(shaderPrefix) || entry.isDirectory()) {
                    continue;
                }
                String relative = name.substring(shaderPrefix.length());
                if (relative.equals("shaders.properties")) {
                    propertiesEntry = entry;
                }
                if (isShaderFile(relative)) {
                    programs.add(relative);
                }
            }
            programs.sort(Comparator.naturalOrder());
            Properties properties = null;
            if (propertiesEntry != null) {
                if (propertiesEntry.getSize() > MAX_PROPERTIES_BYTES) {
                    throw new IOException("shaders.properties exceeds 256 KiB.");
                }
                try (InputStream input = zip.getInputStream(propertiesEntry)) {
                    properties = loadProperties(input);
                }
            }
            logSummary(pack, pack.resolve(shaderPrefix).normalize(), programs, properties, logger);
        }
    }

    private static Properties loadProperties(InputStream input) throws IOException {
        try (InputStream limited = new LimitedInputStream(new BufferedInputStream(input), MAX_PROPERTIES_BYTES);
             InputStreamReader reader = new InputStreamReader(limited, StandardCharsets.UTF_8)) {
            Properties properties = new Properties();
            properties.load(reader);
            return properties;
        }
    }

    private static boolean isSafeEntryName(String name) {
        if (name.isEmpty() || name.startsWith("/") || name.startsWith("\\") || name.contains("\\")) {
            return false;
        }
        for (String part : name.split("/")) {
            if (part.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private static boolean isShaderFile(String relativePath) {
        String lower = relativePath.toLowerCase(Locale.ROOT);
        for (String extension : SHADER_EXTENSIONS) {
            if (lower.endsWith(extension)) {
                return true;
            }
        }
        return false;
    }

    private static void logSummary(Path pack, Path shaderRoot, List<String> programs,
                                   Properties properties, Logger logger) {
        logger.info("[AetherVK] Inspected shader pack '{}' (shaders directory: {}).",
                pack.getFileName(), shaderRoot);
        logger.info("[AetherVK] Found {} shader source files; sample programs: {}.",
                programs.size(), programs.stream().limit(20).toList());
        if (properties == null) {
            logger.info("[AetherVK] Pack has no shaders.properties file.");
        } else {
            TreeSet<String> keys = new TreeSet<>();
            for (Object key : properties.keySet()) {
                keys.add(String.valueOf(key));
            }
            logger.info("[AetherVK] Read {} shaders.properties entries; keys: {}.",
                    keys.size(), keys.stream().limit(40).toList());
            String requiredFeatures = properties.getProperty("iris.features.required");
            if (requiredFeatures != null) {
                logger.info("[AetherVK] Pack declares required Iris features: {}.", requiredFeatures);
            }
        }
        logger.info("[AetherVK] Inspection only: discovered shader sources are not compiled or used by the renderer.");
    }

    private static final class LimitedInputStream extends java.io.FilterInputStream {
        private long remaining;

        private LimitedInputStream(InputStream input, long limit) {
            super(input);
            remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining == 0) {
                if (super.read() == -1) {
                    return -1;
                }
                throw new IOException("shaders.properties exceeds 256 KiB.");
            }
            int value = super.read();
            if (value >= 0) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (remaining == 0) {
                return read() == -1 ? -1 : throwTooLarge();
            }
            int count = super.read(bytes, offset, (int) Math.min(length, remaining));
            if (count > 0) {
                remaining -= count;
            }
            return count;
        }

        private int throwTooLarge() throws IOException {
            throw new IOException("shaders.properties exceeds 256 KiB.");
        }
    }
}
