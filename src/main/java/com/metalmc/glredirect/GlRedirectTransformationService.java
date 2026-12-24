package com.metalmc.glredirect;

import com.metalmc.glredirect.earlydisplay.EarlyLoadingAnimation;
import cpw.mods.jarhandling.SecureJar;
import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.ITransformationService;
import cpw.mods.modlauncher.api.ITransformer;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.loading.LoadingModList;
import net.minecraftforge.fml.loading.moddiscovery.ModFile;
import net.minecraftforge.fml.loading.moddiscovery.ModFileInfo;
import net.minecraftforge.forgespi.language.IModInfo;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public final class GlRedirectTransformationService implements ITransformationService {
    public static final String DISABLED_FLAG = "metalmc.glRedirect.disabled";
    public static final String SCAN_CACHE_FLAG = "metalmc.glRedirect.scanCache";
    public static final String MIXIN_COMPAT_FLAG = "metalmc.mixinCompat.auto";

    private static final Logger LOGGER = LogManager.getLogger("MetalMCGLRedirect");
    private static final Set<String> SKIPPED_MODS = Set.of("minecraft", "forge");
    private static final String OWN_MOD = "metalmc";

    private record Scanned(
            int position,
            List<String> modIds,
            Path root,
            Path plainJar,
            BiPredicate<String, String> filter,
            GlCandidateScanner.Result result,
            Exception error
    ) {
    }

    public GlRedirectTransformationService() {
    }

    @Override
    public String name() {
        return "metalmc_gl_redirect";
    }

    @Override
    public void initialize(IEnvironment environment) {
    }

    @Override
    public void onLoad(IEnvironment environment, Set<String> otherServices) {
        armDefaultFlags();
        try {
            EarlyLoadingAnimation.start();
        } catch (Throwable t) {
            LOGGER.warn("Early loading animation unavailable", t);
        }
    }

    @Override
    @SuppressWarnings("rawtypes")
    public List<ITransformer> transformers() {
        armDefaultFlags();
        if (Boolean.getBoolean(DISABLED_FLAG)) {
            LOGGER.info("METALMC_GL_REDIRECT_SCAN disabled");
            return List.of();
        }

        long startNanos = System.nanoTime();
        GlRedirectRules rules;
        try {
            rules = GlRedirectRules.loadBundled();
        } catch (RuntimeException e) {
            LOGGER.error("METALMC_GL_REDIRECT_SCAN configuration rejected", e);
            return List.of();
        }

        LoadingModList modList = LoadingModList.get();
        if (modList == null) {
            LOGGER.error("METALMC_GL_REDIRECT_SCAN no mod list available; nothing will be redirected");
            return List.of();
        }

        List<ModFileInfo> modFiles = modList.getModFiles();
        MigrationRules migrationRules = null;
        if (Boolean.parseBoolean(System.getProperty(MIXIN_COMPAT_FLAG, "true"))) {
            try {
                List<Path> roots = modFiles.stream()
                        .map(info -> info.getFile().getSecureJar().getRootPath())
                        .toList();
                migrationRules = MigrationRules.bundled(roots);
            } catch (RuntimeException e) {
                LOGGER.error("METALMC_TYPE_MIGRATION configuration rejected", e);
            }
        }

        GlCandidateScanner scanner = migrationRules == null
                ? new GlCandidateScanner(rules)
                : new GlCandidateScanner(rules, migrationRules.markers());

        GlScanCache cache = null;
        if (Boolean.parseBoolean(System.getProperty(SCAN_CACHE_FLAG, "true"))) {
            Path cachePath = FMLPaths.GAMEDIR.get().resolve(".cache").resolve("metalmc").resolve("glredirect-scan.bin");
            try {
                Collection<String> markers = migrationRules == null ? List.of() : migrationRules.markers();
                cache = GlScanCache.open(cachePath, markers);
            } catch (RuntimeException e) {
                LOGGER.warn("METALMC_GL_REDIRECT_SCAN cache disabled", e);
            }
        }

        GlScanCache activeCache = cache;
        List<Scanned> scannedList = IntStream.range(0, modFiles.size())
                .parallel()
                .mapToObj(i -> scanFile(scanner, rules, activeCache, modFiles.get(i), i))
                .toList();

        Set<String> redirectTargets = new LinkedHashSet<>();
        Set<String> typeTargets = new LinkedHashSet<>();
        Map<String, String> mixinExcluded = new LinkedHashMap<>();
        Map<String, String> excluded = new LinkedHashMap<>();
        Map<String, GlCandidateScanner.Incomplete> incompleteByClass = new LinkedHashMap<>();
        Map<String, Integer> excludedReasons = new LinkedHashMap<>();
        int totalClasses = 0;

        for (Scanned scanned : scannedList) {
            if (scanned == null) {
                continue;
            }
            if (scanned.error() != null) {
                LOGGER.warn("METALMC_GL_REDIRECT_SCAN failed for {}: {}", scanned.modIds(), scanned.error().toString());
                continue;
            }
            GlCandidateScanner.Result result = scanned.result();
            totalClasses += result.classes();
            mixinExcluded.putAll(result.mixinExcluded());
            excluded.putAll(result.excluded());

            boolean skipOwn = scanned.modIds().contains(OWN_MOD);
            GlRedirectRules.Exclusion modExclusion = rules.exclusionForMods(scanned.modIds());
            if (skipOwn || modExclusion != null) {
                if (modExclusion != null) {
                    for (String c : result.candidates()) {
                        excluded.putIfAbsent(c, modExclusion.id());
                    }
                }
                continue;
            }

            redirectTargets.addAll(result.candidates());
            typeTargets.addAll(result.typeCandidates());
            for (GlCandidateScanner.Incomplete item : result.incomplete()) {
                incompleteByClass.putIfAbsent(item.className(), item);
            }
        }

        for (String mixinClass : mixinExcluded.keySet()) {
            incompleteByClass.remove(mixinClass);
        }
        for (String reason : excluded.values()) {
            excludedReasons.merge(reason, 1, Integer::sum);
        }

        if (cache != null) {
            try {
                cache.save();
            } catch (IOException e) {
                LOGGER.warn("METALMC_GL_REDIRECT_SCAN unable to save scan cache", e);
            }
        }

        Set<String> migrationTargets = migrationRules == null || migrationRules.isEmpty()
                ? Set.of()
                : computeMigrationTargets(scannedList, typeTargets);

        GlRedirectStats.scanned(redirectTargets.size());
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        LOGGER.info(
                "METALMC_GL_REDIRECT_SCAN classes={} candidates={} typeCandidates={} mixinExcluded={} excluded={} ({}) incomplete={} mappings={} elapsedMs={}",
                totalClasses,
                redirectTargets.size(),
                migrationTargets.size(),
                mixinExcluded.size(),
                excluded.size(),
                excludedReasons,
                incompleteByClass.size(),
                rules.mappingCount(),
                elapsedMs
        );
        for (GlCandidateScanner.Incomplete item : incompleteByClass.values()) {
            LOGGER.warn(
                    "METALMC_GL_REDIRECT_MISSING {} unmapped={} unsupported={} missing={}",
                    item.className(),
                    item.unmapped(),
                    item.unsupported(),
                    item.missing()
            );
        }

        if (redirectTargets.isEmpty() && migrationTargets.isEmpty()) {
            return List.of();
        }
        return List.of(new GlRedirectTransformer(rules, redirectTargets, migrationRules, migrationTargets));
    }

    private static void armDefaultFlags() {
        boolean isMac = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
        boolean disabled = Boolean.getBoolean("metalmc.disabled");
        boolean active = isMac && !disabled;
        setIfAbsent(GlRedirectTransformer.RESOLVED_FLAG, Boolean.toString(active));
        setIfAbsent(GlRedirectTransformer.CLIENT_FLAG, Boolean.toString(active));
        setIfAbsent(GlRedirectTransformer.BACKEND_FLAG, Boolean.toString(active));
    }

    private static void setIfAbsent(String key, String value) {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
        }
    }

    private static Scanned scanFile(
            GlCandidateScanner scanner,
            GlRedirectRules rules,
            GlScanCache cache,
            ModFileInfo info,
            int position
    ) {
        List<String> modIds = new ArrayList<>();
        for (IModInfo modInfo : info.getMods()) {
            modIds.add(modInfo.getModId());
        }
        for (String id : modIds) {
            if (SKIPPED_MODS.contains(id)) {
                return null;
            }
        }

        ModFile modFile = info.getFile();
        SecureJar secureJar = modFile.getSecureJar();
        Path root = secureJar.getRootPath();
        Path plainJar = plainJarFile(modFile.getFilePath());
        Path nestedJar = plainJar == null ? nestedJarFile(modFile.getFilePath()) : null;
        BiPredicate<String, String> filter = filesystemFilter(root.getFileSystem());

        GlScanCache.Key cacheKey = cache == null ? null : cacheKey(modFile.getFilePath(), plainJar, nestedJar);
        if (cache != null && cacheKey != null) {
            GlCandidateScanner.Result hit = cache.get(cacheKey);
            if (hit != null) {
                return new Scanned(position, modIds, root, plainJar, filter, hit, null);
            }
        }

        try {
            GlCandidateScanner.Result result;
            if (plainJar != null) {
                result = scanner.scanJar(plainJar, filter);
            } else if (nestedJar != null) {
                GlCandidateScanner.Result nested = scanner.scanNestedJar(nestedJar, filter);
                result = nested != null ? nested : scanner.scan(root);
            } else {
                result = scanner.scan(root);
            }
            if (cache != null && cacheKey != null) {
                cache.put(cacheKey, result);
            }
            return new Scanned(position, modIds, root, plainJar, filter, result, null);
        } catch (IOException | RuntimeException e) {
            return new Scanned(position, modIds, root, plainJar, filter, GlCandidateScanner.Result.empty(), e);
        }
    }

    private static Set<String> computeMigrationTargets(List<Scanned> scannedList, Set<String> typeTargets) {
        if (typeTargets.isEmpty()) {
            return Set.of();
        }
        Map<Integer, List<String>> classesByMod = new ConcurrentHashMap<>();
        scannedList.parallelStream()
                .filter(s -> s != null && s.error() == null)
                .forEach(s -> {
                    try {
                        List<String> list = s.plainJar() != null
                                ? GlCandidateScanner.listJarClasses(s.plainJar(), s.filter())
                                : walkClasses(s.root());
                        classesByMod.put(s.position(), list);
                    } catch (IOException | RuntimeException ignored) {
                    }
                });
        return typeTargets;
    }

    private static List<String> walkClasses(Path root) throws IOException {
        try (Stream<Path> stream = Files.walk(root)) {
            return stream
                    .filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(name -> name.endsWith(".class"))
                    .map(name -> name.substring(0, name.length() - 6))
                    .toList();
        }
    }

    private static Path plainJarFile(Path filePath) {
        if (filePath == null) {
            return null;
        }
        if ("file".equals(filePath.toUri().getScheme())
                && Files.isRegularFile(filePath)
                && filePath.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return filePath;
        }
        return null;
    }

    private static Path nestedJarFile(Path filePath) {
        if (filePath == null) {
            return null;
        }
        String scheme = filePath.toUri().getScheme();
        if (scheme != null && !"file".equals(scheme) && Files.isRegularFile(filePath)) {
            return filePath;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static BiPredicate<String, String> filesystemFilter(FileSystem fs) {
        if (fs == null) {
            return null;
        }
        try {
            Method method = fs.getClass().getMethod("getFilesystemFilter");
            Object result = method.invoke(fs);
            if (result instanceof BiPredicate<?, ?> predicate) {
                return (BiPredicate<String, String>) predicate;
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return null;
    }

    private static GlScanCache.Key cacheKey(Path filePath, Path plainJar, Path nestedJar) {
        try {
            Path target = plainJar != null ? plainJar : nestedJar;
            if (target == null) {
                return null;
            }
            long size = Files.size(target);
            long stamp;
            if (nestedJar != null) {
                Object crc = Files.getAttribute(nestedJar, "zip:crc");
                stamp = crc instanceof Number n ? n.longValue() : Files.getLastModifiedTime(nestedJar).toMillis();
            } else {
                stamp = Files.getLastModifiedTime(target).toMillis();
            }
            return new GlScanCache.Key(filePath.toString(), size, stamp);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return null;
        }
    }
}
