package com.metalmc.glredirect;

import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.loading.moddiscovery.AbstractJarFileModLocator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.stream.Stream;

public final class EmbeddedModLocator extends AbstractJarFileModLocator {
    private static final Logger LOGGER = LogManager.getLogger("MetalMCGLRedirect");
    private static final String EMBEDDED_JAR = "META-INF/metalmc/metalmc-mod.jar";
    private static final String TEMP_PREFIX = "metalmc-mod-";
    private static final String TEMP_SUFFIX = ".tmp";

    public EmbeddedModLocator() {
    }

    @Override
    public String name() {
        return "metalmc_embedded";
    }

    @Override
    public void initArguments(Map<String, ?> arguments) {
    }

    @Override
    public Stream<Path> scanCandidates() {
        try {
            Path extracted = extractEmbeddedMod();
            return extracted == null ? Stream.empty() : Stream.of(extracted);
        } catch (IOException e) {
            LOGGER.error("Failed to extract embedded MetalMC mod jar", e);
            return Stream.empty();
        }
    }

    private static Path extractEmbeddedMod() throws IOException {
        try (InputStream resource = EmbeddedModLocator.class.getClassLoader().getResourceAsStream(EMBEDDED_JAR)) {
            if (resource == null) {
                return null;
            }
            Path cacheDir = FMLPaths.GAMEDIR.get().resolve(".cache").resolve("metalmc");
            Files.createDirectories(cacheDir);
            cleanupStaleTemps(cacheDir);

            Path tempFile = Files.createTempFile(cacheDir, TEMP_PREFIX, TEMP_SUFFIX);
            String shortHash;
            try {
                MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
                try (DigestInputStream digestIn = new DigestInputStream(resource, sha256)) {
                    Files.copy(digestIn, tempFile, StandardCopyOption.REPLACE_EXISTING);
                }
                shortHash = HexFormat.of().formatHex(sha256.digest()).substring(0, 8);
            } catch (NoSuchAlgorithmException e) {
                Files.deleteIfExists(tempFile);
                throw new IllegalStateException("SHA-256 unavailable", e);
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(tempFile);
                throw e;
            }

            Path target = cacheDir.resolve(shortHash + ".jar");
            if (Files.isRegularFile(target)) {
                Files.deleteIfExists(tempFile);
                return target;
            }

            try {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        }
    }

    private static void cleanupStaleTemps(Path cacheDir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(cacheDir, TEMP_PREFIX + "*" + TEMP_SUFFIX)) {
            for (Path stale : stream) {
                try {
                    Files.deleteIfExists(stale);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }
}
