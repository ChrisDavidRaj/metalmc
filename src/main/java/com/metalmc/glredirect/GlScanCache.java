package com.metalmc.glredirect;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public final class GlScanCache {
    private static final int MAGIC = 0x4D4D4353; // "MMCS"
    private static final int FORMAT = 1;
    private static final int HASH_BYTES = 32;

    private static final List<Class<?>> DECIDING_CLASSES = List.of(
            GlCandidateScanner.class,
            GlCallRewriter.class,
            GlRedirectRules.class,
            MigrationRules.class,
            GlScanCache.class
    );

    private static final List<String> DECIDING_RESOURCES = List.of(
            GlRedirectRules.MAPPINGS_RESOURCE,
            GlRedirectRules.EXCLUSIONS_RESOURCE,
            MigrationRules.RESOURCE
    );

    private final Path file;
    private final byte[] fingerprint;
    private final Map<Key, GlCandidateScanner.Result> entries;
    private boolean dirty;

    public record Key(String file, long size, long stamp) {
    }

    private GlScanCache(Path file, byte[] fingerprint, Map<Key, GlCandidateScanner.Result> entries) {
        this.file = file;
        this.fingerprint = fingerprint;
        this.entries = entries;
    }

    public static GlScanCache open(Path file, Collection<String> markers) {
        byte[] fingerprint = computeFingerprint(markers);
        Map<Key, GlCandidateScanner.Result> loaded = read(file, fingerprint);
        return new GlScanCache(file, fingerprint, loaded);
    }

    public synchronized GlCandidateScanner.Result get(Key key) {
        return entries.get(key);
    }

    public synchronized void put(Key key, GlCandidateScanner.Result result) {
        entries.put(key, result);
        dirty = true;
    }

    public synchronized void save() throws IOException {
        if (!dirty) {
            return;
        }
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
            out.writeInt(MAGIC);
            out.writeInt(FORMAT);
            out.write(fingerprint);
            out.writeInt(entries.size());
            for (Map.Entry<Key, GlCandidateScanner.Result> entry : entries.entrySet()) {
                Key key = entry.getKey();
                GlCandidateScanner.Result value = entry.getValue();
                out.writeUTF(key.file());
                out.writeLong(key.size());
                out.writeLong(key.stamp());
                writeResult(out, value);
            }
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        dirty = false;
    }

    private static Map<Key, GlCandidateScanner.Result> read(Path file, byte[] expectedFingerprint) {
        Map<Key, GlCandidateScanner.Result> map = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) {
            return map;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC || in.readInt() != FORMAT) {
                return map;
            }
            byte[] stored = new byte[HASH_BYTES];
            in.readFully(stored);
            if (!Arrays.equals(expectedFingerprint, stored)) {
                return map;
            }
            int count = in.readInt();
            if (count < 0 || count > 100_000) {
                return map;
            }
            for (int i = 0; i < count; i++) {
                String path = in.readUTF();
                long size = in.readLong();
                long stamp = in.readLong();
                GlCandidateScanner.Result result = readResult(in);
                map.put(new Key(path, size, stamp), result);
            }
        } catch (IOException | RuntimeException e) {
            map.clear();
        }
        return map;
    }

    private static void writeResult(DataOutputStream out, GlCandidateScanner.Result result) throws IOException {
        writeStringCollection(out, result.candidates());
        writeStringMap(out, result.mixinExcluded());
        writeStringMap(out, result.excluded());
        out.writeInt(result.classes());
        writeStringCollection(out, result.typeCandidates());
        List<GlCandidateScanner.Incomplete> incomplete = result.incomplete();
        out.writeInt(incomplete.size());
        for (GlCandidateScanner.Incomplete item : incomplete) {
            out.writeUTF(item.className());
            out.writeInt(item.unmapped());
            out.writeInt(item.unsupported());
            writeStringCollection(out, item.missing());
        }
    }

    private static GlCandidateScanner.Result readResult(DataInputStream in) throws IOException {
        Set<String> candidates = readStringSet(in);
        Map<String, String> mixinExcluded = readStringMap(in);
        Map<String, String> excluded = readStringMap(in);
        int classes = in.readInt();
        Set<String> typeCandidates = readStringSet(in);
        int incompleteCount = in.readInt();
        List<GlCandidateScanner.Incomplete> incomplete = new ArrayList<>(Math.max(0, incompleteCount));
        for (int i = 0; i < incompleteCount; i++) {
            String className = in.readUTF();
            int unmapped = in.readInt();
            int unsupported = in.readInt();
            List<String> missing = new ArrayList<>(readStringSet(in));
            incomplete.add(new GlCandidateScanner.Incomplete(className, unmapped, unsupported, missing));
        }
        return new GlCandidateScanner.Result(candidates, mixinExcluded, excluded, classes, typeCandidates, incomplete);
    }

    private static void writeStringCollection(DataOutputStream out, Collection<String> values) throws IOException {
        out.writeInt(values.size());
        for (String value : values) {
            out.writeUTF(value);
        }
    }

    private static Set<String> readStringSet(DataInputStream in) throws IOException {
        int count = in.readInt();
        Set<String> set = new LinkedHashSet<>(Math.max(0, count));
        for (int i = 0; i < count; i++) {
            set.add(in.readUTF());
        }
        return set;
    }

    private static void writeStringMap(DataOutputStream out, Map<String, String> map) throws IOException {
        out.writeInt(map.size());
        for (Map.Entry<String, String> entry : map.entrySet()) {
            out.writeUTF(entry.getKey());
            out.writeUTF(entry.getValue());
        }
    }

    private static Map<String, String> readStringMap(DataInputStream in) throws IOException {
        int count = in.readInt();
        Map<String, String> map = new LinkedHashMap<>(Math.max(0, count));
        for (int i = 0; i < count; i++) {
            map.put(in.readUTF(), in.readUTF());
        }
        return map;
    }

    private static byte[] computeFingerprint(Collection<String> markers) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Class<?> cls : DECIDING_CLASSES) {
                String path = "/" + cls.getName().replace('.', '/') + ".class";
                feedResource(digest, cls.getResourceAsStream(path));
            }
            for (String resource : DECIDING_RESOURCES) {
                feedResource(digest, GlScanCache.class.getResourceAsStream(resource));
            }
            TreeSet<String> sortedMarkers = new TreeSet<>();
            if (markers != null) {
                sortedMarkers.addAll(markers);
            }
            for (String marker : sortedMarkers) {
                digest.update(marker.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException | IOException e) {
            throw new IllegalStateException("Unable to compute glredirect scan cache fingerprint", e);
        }
    }

    private static void feedResource(MessageDigest digest, InputStream in) throws IOException {
        if (in == null) {
            digest.update((byte) 0);
            return;
        }
        digest.update((byte) 1);
        try (InputStream stream = in) {
            byte[] bytes = stream.readAllBytes();
            digest.update(bytes);
        }
    }
}
