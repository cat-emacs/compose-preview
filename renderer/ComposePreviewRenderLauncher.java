// Renders Compose previews through Android Studio's own standalone renderer.
//
// The adapter explicitly forwards rClassJars/resourceDirs, isolates top-level
// screenshots and preserves parameter metadata with bounded owned cleanup.
// Alpha16's bundled entry point omitted R jars; newer official entry points
// require separate resource/identity/failure/cleanup validation before adoption.
// Rendering and serialization use the published renderer, not private patches.

import com.android.tools.render.RenderEnvironmentBootstrapper;
import com.android.tools.render.Renderer;
import com.android.tools.render.common.PreviewRenderingResult;
import com.android.tools.render.common.PreviewScreenshot;
import com.android.tools.render.common.PreviewScreenshotResult;
import com.android.tools.render.common.ScreenshotPreviewElement;
import com.android.tools.render.compose.ComposeScreenshot;
import com.android.tools.render.framework.IJFramework;
import com.android.tools.preview.ComposePreviewElement;
import com.android.tools.preview.ComposePreviewElementInstance;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.util.Disposer;

import java.io.BufferedReader;
import java.io.File;
import java.io.StringWriter;
import java.io.Writer;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ComposePreviewRenderLauncher {

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: ComposePreviewRenderLauncher <path-to-rendering-settings-json>");
            halt(2);
        }
        int exitCode = 0;
        try {
            exitCode = render(new File(args[0]));
        } catch (Throwable failure) {
            failure.printStackTrace();
            exitCode = 1;
        }
        halt(exitCode);
    }

    private static int render(File settingsFile) throws Exception {
        JsonObject settings;
        try (BufferedReader reader = Files.newBufferedReader(settingsFile.toPath(), StandardCharsets.UTF_8)) {
            settings = JsonParser.parseReader(reader).getAsJsonObject();
        }

        String outputFolder = requireString(settings, "outputFolder");
        String resultsFilePath = requireString(settings, "resultsFilePath");
        new File(outputFolder).mkdirs();

        List<PreviewScreenshot> screenshots = readScreenshots(settings.getAsJsonArray("screenshots"));
        List<Long> atMillis = readStrings(settings, "atMillis").stream().map(Long::valueOf).toList();
        PreviewRenderingResult result;
        List<JsonObject> metadata = new ArrayList<>();
        Renderer rendererToClose = null;
        try {
            RenderEnvironmentBootstrapper bootstrapper = new RenderEnvironmentBootstrapper(
                    optionalString(settings, "fontsPath"),
                    optionalString(settings, "resourceApkPath"),
                    requireString(settings, "namespace"),
                    readStrings(settings, "classPath"),
                    readStrings(settings, "projectClassPath"),
                    requireString(settings, "layoutlibPath"),
                    readStrings(settings, "resourceDirs"),
                    readStrings(settings, "rClassJars"));
            List<PreviewScreenshotResult> results = new ArrayList<>();
            Renderer renderer = bootstrapper.bootstrap();
            rendererToClose = renderer;
            for (PreviewScreenshot screenshot : screenshots) {
                // Keep failed compositions/dispatcher state out of the next card.
                RendererApi.refreshProjectClasses(renderer, settings);
                ScreenshotPreviewElement element = null;
                try {
                    element = screenshot.toPreviewElement(renderer.getModule());
                } catch (Exception | LinkageError ignored) {
                    // Metadata is optional; rendering still uses the screenshot itself.
                }
                Integer dpi = element == null ? null : RendererApi.resolveDensityDpi(renderer, element);
                List<PreviewInstanceMetadata> instances = element == null ? List.of() : resolvePreviewMetadata(element);
                List<JsonObject> animations = new ArrayList<>();
                List<PreviewScreenshotResult> rows;
                try {
                    rows = RendererApi.render(renderer, screenshot, outputFolder, atMillis, animations);
                    if (rows.isEmpty()) {
                        throw new IllegalStateException("Renderer returned no instances for " + screenshot.getPreviewId());
                    }
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable failure) {
                    // Class loading/element failures belong to this card, not the batch.
                    rows = List.of(RendererApi.failureResult(screenshot, failure));
                    animations.clear();
                }
                results.addAll(rows);
                boolean parameterized = screenshot instanceof ComposeScreenshot compose && !compose.getMethodParams().isEmpty();
                for (int index = 0; index < rows.size(); index++) {
                    JsonObject extra = new JsonObject();
                    if (dpi != null) extra.addProperty("densityDpi", dpi);
                    if (parameterized) {
                        extra.addProperty("parameterIndex", index);
                        extra.addProperty("parameterCount", rows.size());
                    }
                    if (index < instances.size()) {
                        PreviewInstanceMetadata instance = instances.get(index);
                        if (instance.instanceId != null) extra.addProperty("instanceId", instance.instanceId);
                        if (instance.displayName != null) extra.addProperty("displayName", instance.displayName);
                        if (instance.parameterName != null) extra.addProperty("parameterName", instance.parameterName);
                    }
                    if (!animations.isEmpty() && animations.get(index) != null) extra.add("animation", animations.get(index));
                    metadata.add(extra);
                }
            }
            result = new PreviewRenderingResult(null, results);
        } catch (Throwable failure) {
            result = new PreviewRenderingResult(stackTraceOf(failure), new ArrayList<>());
            metadata.clear();
        }

        try {
            writeResult(resultsFilePath, result, metadata);
        } finally {
            if (rendererToClose != null) {
                Renderer renderer = rendererToClose;
                runCleanup(() -> {
                    try {
                        renderer.close();
                    } catch (Exception failure) {
                        throw new RuntimeException(failure);
                    }
                }, 5000, "renderer");
            }
        }

        int failures = 0;
        if (result.getGlobalError() != null) {
            System.err.println(result.getGlobalError());
            failures++;
        }
        for (PreviewScreenshotResult single : result.getScreenshotResults()) {
            if (single.getImagePath() != null && !single.getImagePath().isEmpty()) {
                System.out.println(new File(outputFolder, single.getImagePath()).getAbsolutePath());
            }
            if (single.getError() != null) {
                failures++;
            }
        }
        return failures == 0 ? 0 : 1;
    }

    private static List<PreviewInstanceMetadata> resolvePreviewMetadata(
            ScreenshotPreviewElement previewElement) {
        List<PreviewInstanceMetadata> metadata = new ArrayList<>();
        try {
            Field delegate = previewElement.getClass().getDeclaredField("composePreviewElement");
            delegate.setAccessible(true);
            ComposePreviewElement<?> element = (ComposePreviewElement<?>) delegate.get(previewElement);
            Iterator<? extends ComposePreviewElementInstance<?>> instances =
                    element.resolve().iterator();
            while (instances.hasNext()) {
                ComposePreviewElementInstance<?> instance = instances.next();
                metadata.add(new PreviewInstanceMetadata(
                        instance.getInstanceId(),
                        instance.getDisplaySettings().getName(),
                        instance.getDisplaySettings().getParameterName()));
            }
        } catch (Exception | LinkageError ignored) {
            metadata.clear();
        }
        return metadata;
    }

    private record PreviewInstanceMetadata(String instanceId, String displayName, String parameterName) {}

    private static void writeResult(String resultsFilePath, PreviewRenderingResult result,
            List<JsonObject> metadata) throws Exception {
        StringWriter serialized = new StringWriter();
        com.android.tools.render.common.JsonSerializationKt.writePreviewRenderingResult(serialized, result);
        JsonObject json = JsonParser.parseString(serialized.toString()).getAsJsonObject();
        JsonArray rows = json.getAsJsonArray("screenshotResults");
        if (rows.size() != metadata.size()) throw new IllegalStateException("Renderer result count changed");
        for (int index = 0; index < rows.size(); index++) {
            JsonObject row = rows.get(index).getAsJsonObject();
            metadata.get(index).entrySet().forEach(entry -> row.add(entry.getKey(), entry.getValue()));
        }

        File resultsFile = new File(resultsFilePath);
        if (resultsFile.getParentFile() != null) {
            resultsFile.getParentFile().mkdirs();
        }
        try (Writer writer = Files.newBufferedWriter(resultsFile.toPath(), StandardCharsets.UTF_8)) {
            writer.write(json.toString());
        }
    }

    private static List<PreviewScreenshot> readScreenshots(JsonArray array) {
        List<PreviewScreenshot> screenshots = new ArrayList<>();
        if (array == null) {
            return screenshots;
        }
        for (JsonElement element : array) {
            JsonObject entry = element.getAsJsonObject();
            List<Map<String, String>> methodParams = new ArrayList<>();
            JsonArray rawMethodParams = entry.getAsJsonArray("methodParams");
            if (rawMethodParams != null) {
                for (JsonElement rawMethodParam : rawMethodParams) {
                    methodParams.add(readStringMap(rawMethodParam.getAsJsonObject()));
                }
            }
            Map<String, String> previewParams = entry.has("previewParams")
                    ? readStringMap(entry.getAsJsonObject("previewParams"))
                    : new LinkedHashMap<>();
            screenshots.add(RendererApi.screenshot(
                    requireString(entry, "methodFQN"),
                    methodParams,
                    previewParams,
                    requireString(entry, "previewId"),
                    optionalString(entry, "previewWrapperFqn")));
        }
        return screenshots;
    }

    private static Map<String, String> readStringMap(JsonObject object) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            values.put(entry.getKey(), entry.getValue().getAsString());
        }
        return values;
    }

    static List<String> readStrings(JsonObject settings, String name) {
        List<String> values = new ArrayList<>();
        JsonArray array = settings.getAsJsonArray(name);
        if (array != null) {
            for (JsonElement element : array) {
                values.add(element.getAsString());
            }
        }
        return values;
    }

    private static String requireString(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            throw new IllegalArgumentException("Missing required field: " + name);
        }
        return element.getAsString();
    }

    private static String optionalString(JsonObject object, String name) {
        JsonElement element = object.get(name);
        return element == null || element.isJsonNull() ? null : element.getAsString();
    }

    private static String stackTraceOf(Throwable failure) {
        java.io.StringWriter writer = new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(writer));
        return writer.toString();
    }

    static void runCleanup(Runnable cleanup, long timeoutMillis, String label) {
        Thread thread = new Thread(() -> {
            try {
                cleanup.run();
            } catch (Throwable failure) {
                System.err.println("compose-preview: " + label + " cleanup failed: " + failure);
            }
        }, "compose-preview-cleanup-" + label);
        thread.setDaemon(true);
        thread.start();
        try {
            thread.join(timeoutMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            System.err.println("compose-preview: " + label + " cleanup timed out; terminating renderer JVM");
            thread.interrupt();
        }
    }

    // Layoutlib leaves non-daemon threads behind; disposal must not prevent exit.
    private static void halt(int exitCode) {
        runCleanup(() -> Disposer.dispose(IJFramework.INSTANCE), 5000, "framework");
        System.out.flush();
        System.err.flush();
        Runtime.getRuntime().halt(exitCode);
    }

    private ComposePreviewRenderLauncher() {}
}
