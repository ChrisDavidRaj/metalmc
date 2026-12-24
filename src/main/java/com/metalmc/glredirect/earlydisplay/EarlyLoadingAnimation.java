package com.metalmc.glredirect.earlydisplay;

import com.metalmc.glredirect.MiniJson;
import net.minecraftforge.fml.earlydisplay.DisplayWindow;
import net.minecraftforge.fml.earlydisplay.ElementShader;
import net.minecraftforge.fml.earlydisplay.QuadHelper;
import net.minecraftforge.fml.earlydisplay.RenderElement;
import net.minecraftforge.fml.earlydisplay.SimpleBufferBuilder;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.loading.ImmediateWindowHandler;
import net.minecraftforge.fml.loading.ImmediateWindowProvider;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class EarlyLoadingAnimation {
    public static final String CONFIG_DIRECTORY = "metalmc";
    public static final String CONFIG_FILE = "early_loading.json";
    public static final String LEGACY_CONFIG_FILE = "metalmc_early_loading.json";

    private static final Logger LOGGER = LogManager.getLogger("MetalMCEarlyLoading");
    private static final Pattern RESOURCE_LOCATION = Pattern.compile("[a-z0-9_.-]{2,}:[a-z0-9_./-]+");

    private static volatile Active active;
    private static volatile RenderElement activeElement;
    private static volatile int activeSlot = -1;
    private static volatile RenderElement replacedAnvil;
    private static volatile String activeSource;

    @FunctionalInterface
    private interface Call {
        Object call(Object[] args) throws Throwable;
    }

    @FunctionalInterface
    private interface Painter {
        void paint(SimpleBufferBuilder builder, RenderElement.DisplayContext context);
    }

    public record Spec(
            String image,
            int frameWidth,
            int frameHeight,
            int frames,
            int columns,
            int frametimeMs,
            float scale
    ) {
        public int rows() {
            return (frames + columns - 1) / columns;
        }
    }

    private static final class Active {
        private final Spec spec;
        private final int texture;
        private final int textureWidth;
        private final int textureHeight;
        private final long startNanos;
        private final float[] rect = new float[4];

        Active(Spec spec, int texture, int textureWidth, int textureHeight, long startNanos) {
            this.spec = spec;
            this.texture = texture;
            this.textureWidth = textureWidth;
            this.textureHeight = textureHeight;
            this.startNanos = startNanos;
        }

        Spec spec() {
            return spec;
        }

        int texture() {
            return texture;
        }

        int textureWidth() {
            return textureWidth;
        }

        int textureHeight() {
            return textureHeight;
        }

        float[] rect() {
            return rect;
        }

        int frameAt(long nowNanos) {
            if (spec.frames() <= 1 || spec.frametimeMs() <= 0) {
                return 0;
            }
            long elapsedMs = Math.max(0L, (nowNanos - startNanos) / 1_000_000L);
            return (int) ((elapsedMs / spec.frametimeMs()) % spec.frames());
        }
    }

    private EarlyLoadingAnimation() {
    }

    public static void start() {
        Spec spec = loadConfig();
        if (spec == null || spec.image() == null || RESOURCE_LOCATION.matcher(spec.image()).matches()) {
            return;
        }
        Path imagePath = resolveImagePath(spec.image());
        if (imagePath == null || !Files.isRegularFile(imagePath)) {
            LOGGER.warn("Early loading animation image not found: {}", spec.image());
            return;
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(imagePath);
        } catch (IOException e) {
            LOGGER.warn("Unable to read early loading animation image {}", imagePath, e);
            return;
        }
        DisplayWindow window = displayWindow();
        if (window == null) {
            return;
        }
        Thread installer = new Thread(() -> {
            try {
                Future<?> initFuture = (Future<?>) field(DisplayWindow.class, "initializationFuture").get(window);
                initFuture.get(30_000L, TimeUnit.MILLISECONDS);
                renderScheduler(window).execute(() -> installOnRenderThread(window, bytes, imagePath.toString()));
            } catch (Throwable t) {
                LOGGER.warn("Unable to install the early loading animation", t);
            }
        }, "MetalMC-EarlyLoading");
        installer.setDaemon(true);
        installer.start();
    }

    public static String resourcePackImage() {
        Spec spec = loadConfig();
        if (spec == null || spec.image() == null) {
            return null;
        }
        return RESOURCE_LOCATION.matcher(spec.image()).matches() ? spec.image() : null;
    }

    public static void installResourcePackImage(Object windowObj, byte[] imageBytes) {
        if (!(windowObj instanceof DisplayWindow window) || imageBytes == null || imageBytes.length == 0) {
            return;
        }
        String source = resourcePackImage();
        if (source == null) {
            source = "resourcepack";
        }
        String label = source;
        try {
            renderScheduler(window).execute(() -> installOnRenderThread(window, imageBytes, label));
        } catch (Throwable t) {
            LOGGER.warn("Unable to schedule early loading animation from {}", label, t);
        }
    }

    public static void detach(Object windowObj) {
        if (!(windowObj instanceof DisplayWindow window)) {
            return;
        }
        RenderElement element = activeElement;
        if (element == null) {
            return;
        }
        try {
            List<RenderElement> list = elements(window);
            synchronized (list) {
                int idx = list.indexOf(element);
                if (idx >= 0) {
                    if (replacedAnvil != null) {
                        list.set(idx, replacedAnvil);
                    } else {
                        list.remove(idx);
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("Unable to detach early loading animation", t);
        }
    }

    public static void reattach(Object windowObj) {
        if (!(windowObj instanceof DisplayWindow window)) {
            return;
        }
        RenderElement element = activeElement;
        if (element == null) {
            return;
        }
        try {
            List<RenderElement> list = elements(window);
            synchronized (list) {
                if (!list.contains(element)) {
                    int slot = activeSlot;
                    if (slot >= 0 && slot < list.size()) {
                        if (replacedAnvil != null && list.get(slot) == replacedAnvil) {
                            list.set(slot, element);
                        } else {
                            list.add(slot, element);
                        }
                    } else {
                        list.add(element);
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("Unable to reattach early loading animation", t);
        }
    }

    public static String activeInfo() {
        Active current = active;
        if (current == null) {
            return null;
        }
        Spec s = current.spec();
        return activeSource + " (" + s.frames() + "x " + s.frameWidth() + "x" + s.frameHeight() + " @ " + s.frametimeMs() + "ms)";
    }

    private static void installOnRenderThread(DisplayWindow window, byte[] imageBytes, String source) {
        long windowHandle = 0L;
        try {
            Spec configured = loadConfig();
            if (configured == null) {
                return;
            }
            long currentContext = GLFW.glfwGetCurrentContext();
            if (currentContext == 0L) {
                windowHandle = (long) field(DisplayWindow.class, "window").get(window);
                GLFW.glfwMakeContextCurrent(windowHandle);
            }

            ByteBuffer encoded = ByteBuffer.allocateDirect(imageBytes.length);
            encoded.put(imageBytes).flip();

            int texId;
            int width;
            int height;
            Spec resolved;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer wBuf = stack.mallocInt(1);
                IntBuffer hBuf = stack.mallocInt(1);
                IntBuffer compBuf = stack.mallocInt(1);
                STBImage.stbi_set_flip_vertically_on_load(false);
                ByteBuffer pixels = STBImage.stbi_load_from_memory(encoded, wBuf, hBuf, compBuf, 4);
                if (pixels == null) {
                    throw new IllegalStateException("STBImage failed to decode " + source + ": " + STBImage.stbi_failure_reason());
                }
                try {
                    width = wBuf.get(0);
                    height = hBuf.get(0);
                    resolved = resolveFrameSize(configured, width, height);
                    texId = GL11C.glGenTextures();
                    GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
                    GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texId);
                    GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
                    GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
                    GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
                    GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
                    GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA, width, height, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, pixels);
                    GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
                } finally {
                    STBImage.stbi_image_free(pixels);
                }
            }

            Active previous = active;
            Active next = new Active(resolved, texId, width, height, System.nanoTime());
            Active[] holder = new Active[]{next};
            Field alphaField = field(RenderElement.class, "alpha");
            int marginX = 0;
            int marginY = 0;
            RenderElement element = newElement((builder, ctx) -> draw(holder[0], builder, ctx, marginX, marginY, alphaField));

            List<RenderElement> list = elements(window);
            int anvilIndex;
            synchronized (list) {
                anvilIndex = findAnvil(list);
                if (anvilIndex >= 0) {
                    replacedAnvil = list.get(anvilIndex);
                    list.set(anvilIndex, element);
                    activeSlot = anvilIndex;
                } else {
                    int slot = anvilSlot(list);
                    list.add(slot, element);
                    activeSlot = slot;
                }
            }

            if (previous != null && previous.texture() != 0) {
                GL11C.glDeleteTextures(previous.texture());
            }
            active = next;
            activeElement = element;
            activeSource = source;

            LOGGER.info(
                    "Installed early loading animation from {} ({} frames, {} cols, {}x{}, {}ms){}",
                    source,
                    resolved.frames(),
                    resolved.columns(),
                    resolved.frameWidth(),
                    resolved.frameHeight(),
                    resolved.frametimeMs(),
                    anvilIndex >= 0 ? "" : "; anvil not found, added alongside"
            );
        } catch (Throwable t) {
            LOGGER.warn("Unable to install early loading animation from {}; keeping Forge's anvil", source, t);
        } finally {
            if (windowHandle != 0L) {
                GLFW.glfwMakeContextCurrent(0L);
            }
        }
    }

    private static Spec loadConfig() {
        Path configDir = FMLPaths.CONFIGDIR.get().resolve(CONFIG_DIRECTORY);
        Path configFile = configDir.resolve(CONFIG_FILE);
        Path legacyFile = FMLPaths.CONFIGDIR.get().resolve(LEGACY_CONFIG_FILE);
        if (!Files.isRegularFile(configFile) && Files.isRegularFile(legacyFile)) {
            try {
                Files.createDirectories(configDir);
                Files.move(legacyFile, configFile);
            } catch (IOException e) {
                configFile = legacyFile;
            }
        }
        if (!Files.isRegularFile(configFile)) {
            return null;
        }
        try {
            String raw = Files.readString(configFile, StandardCharsets.UTF_8);
            Object parsed = MiniJson.parse(raw);
            if (!(parsed instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("early_loading.json must be a JSON object");
            }
            Object imageObj = map.get("image");
            if (!(imageObj instanceof String image) || image.isBlank()) {
                return null;
            }
            int frameWidth = intField(map, "frame_width", 0);
            int frameHeight = intField(map, "frame_height", 0);
            int frames = Math.max(1, intField(map, "frames", 1));
            int columns = Math.max(1, intField(map, "columns", frames));
            int frametimeMs = Math.max(1, intField(map, "frametime_ms", 100));
            float scale = floatField(map, "scale", 1.0f);
            if (scale <= 0.0f) {
                scale = 1.0f;
            }
            return new Spec(image.trim(), frameWidth, frameHeight, frames, columns, frametimeMs, scale);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Unable to read early loading animation config {}", configFile, e);
            return null;
        }
    }

    private static Path resolveImagePath(String image) {
        Path path = Path.of(image);
        if (path.isAbsolute()) {
            return path;
        }
        return FMLPaths.CONFIGDIR.get().resolve(CONFIG_DIRECTORY).resolve(image).normalize();
    }

    private static int intField(Map<?, ?> map, String key, int fallback) {
        Object val = map.get(key);
        return val instanceof Number num ? num.intValue() : fallback;
    }

    private static float floatField(Map<?, ?> map, String key, float fallback) {
        Object val = map.get(key);
        return val instanceof Number num ? num.floatValue() : fallback;
    }

    private static Spec resolveFrameSize(Spec spec, int texWidth, int texHeight) {
        int fw = spec.frameWidth() > 0 ? spec.frameWidth() : texWidth / spec.columns();
        int fh = spec.frameHeight() > 0 ? spec.frameHeight() : texHeight / spec.rows();
        if (fw < 1 || fh < 1 || fw * spec.columns() > texWidth || fh * spec.rows() > texHeight) {
            throw new IllegalArgumentException(
                    "Invalid spritesheet dimensions: frames=" + spec.frames()
                            + ", columns=" + spec.columns()
                            + ", frame=" + fw + "x" + fh
                            + ", texture=" + texWidth + "x" + texHeight
            );
        }
        return new Spec(spec.image(), fw, fh, spec.frames(), spec.columns(), spec.frametimeMs(), spec.scale());
    }

    private static void draw(
            Active current,
            SimpleBufferBuilder builder,
            RenderElement.DisplayContext ctx,
            int offsetX,
            int offsetY,
            Field alphaField
    ) {
        if (current == null) {
            return;
        }
        Spec spec = current.spec();
        float drawW = spec.frameWidth() * spec.scale() * ctx.scale();
        float drawH = spec.frameHeight() * spec.scale() * ctx.scale();
        float x1 = ctx.scaledWidth() - offsetX;
        float x0 = x1 - drawW;
        float y1 = ctx.scaledHeight() - offsetY;
        float y0 = y1 - drawH;

        float[] rect = current.rect();
        rect[0] = x0;
        rect[1] = y0;
        rect[2] = x1;
        rect[3] = y1;

        int frame = current.frameAt(System.nanoTime());
        int col = frame % spec.columns();
        int row = frame / spec.columns();
        float u0 = (col * spec.frameWidth() + 0.5f) / current.textureWidth();
        float u1 = ((col + 1) * spec.frameWidth() - 0.5f) / current.textureWidth();
        float v0 = (row * spec.frameHeight() + 0.5f) / current.textureHeight();
        float v1 = ((row + 1) * spec.frameHeight() - 0.5f) / current.textureHeight();

        int alpha = 255;
        try {
            alpha = alphaField.getInt(null) & 0xFF;
        } catch (IllegalAccessException ignored) {
        }

        ctx.elementShader().updateTextureUniform(0);
        ctx.elementShader().updateRenderTypeUniform(ElementShader.RenderType.TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, current.texture());
        builder.begin(SimpleBufferBuilder.Format.POS_TEX_COLOR, SimpleBufferBuilder.Mode.QUADS);
        QuadHelper.loadQuad(builder, x0, x1, y0, y1, u0, u1, v0, v1, (alpha << 24) | 0x00FFFFFF);
        builder.draw();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
    }

    private static RenderElement newElement(Painter painter) throws ReflectiveOperationException {
        ClassLoader loader = RenderElement.class.getClassLoader();
        Class<?> rendererIface = Class.forName(RenderElement.class.getName() + "$Renderer", false, loader);
        Class<?> supplierIface = Class.forName(RenderElement.class.getName() + "$RendererSupplier", false, loader);

        Object renderer = Proxy.newProxyInstance(
                loader,
                new Class<?>[]{rendererIface},
                handler(args -> {
                    painter.paint((SimpleBufferBuilder) args[0], (RenderElement.DisplayContext) args[1]);
                    return null;
                }, "accept")
        );
        Object supplier = Proxy.newProxyInstance(
                loader,
                new Class<?>[]{supplierIface},
                handler(args -> renderer, "get")
        );
        Constructor<?> ctor = RenderElement.class.getConstructor(supplierIface);
        return (RenderElement) ctor.newInstance(supplier);
    }

    private static InvocationHandler handler(Call call, String methodName) {
        return (proxy, method, args) -> {
            String name = method.getName();
            if (name.equals(methodName)) {
                return call.call(args);
            }
            return switch (name) {
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "MetalMC early loading animation";
                default -> throw new UnsupportedOperationException(name);
            };
        };
    }

    private static int findAnvil(List<RenderElement> list) {
        try {
            Field rendererField = field(RenderElement.class, "renderer");
            for (int i = 0; i < list.size(); i++) {
                Object renderer = rendererField.get(list.get(i));
                if (renderer == null || Proxy.isProxyClass(renderer.getClass())) {
                    continue;
                }
                boolean hasIntTwo = false;
                boolean hasIntArray = false;
                for (Field f : renderer.getClass().getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    f.setAccessible(true);
                    if (f.getType() == int.class && f.getInt(renderer) == 2) {
                        hasIntTwo = true;
                    }
                    if (f.getType() == int[].class) {
                        hasIntArray = true;
                    }
                }
                if (hasIntTwo && hasIntArray) {
                    return i;
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("Unable to inspect early window elements", t);
        }
        return -1;
    }

    private static int anvilSlot(List<RenderElement> list) {
        return Math.max(0, list.size() - 5);
    }

    @SuppressWarnings("unchecked")
    private static List<RenderElement> elements(DisplayWindow window) throws ReflectiveOperationException {
        return (List<RenderElement>) field(DisplayWindow.class, "elements").get(window);
    }

    private static ScheduledExecutorService renderScheduler(DisplayWindow window) throws ReflectiveOperationException {
        return (ScheduledExecutorService) field(DisplayWindow.class, "renderScheduler").get(window);
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static DisplayWindow displayWindow() {
        try {
            Object provider = field(ImmediateWindowHandler.class, "provider").get(null);
            for (int depth = 0; depth < 4 && provider != null; depth++) {
                if (provider instanceof DisplayWindow dw) {
                    return dw;
                }
                Object next = null;
                for (Field f : provider.getClass().getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && ImmediateWindowProvider.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        next = f.get(provider);
                        break;
                    }
                }
                provider = next;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.debug("Unable to find Forge's early loading window", e);
        }
        return null;
    }
}
