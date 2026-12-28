// Compiled with the published alpha18 renderer, not with the CLI classpath.
import com.android.tools.configurations.Configuration;
import com.android.tools.render.RenderConfiguration;
import com.android.tools.render.Renderer;
import com.android.tools.render.animation.AnimationRenderOptions;
import com.android.tools.render.animation.PreviewAnimationResult;
import com.android.tools.render.animation.RenderedAnimationFrame;
import com.android.tools.render.common.PreviewScreenshot;
import com.android.tools.render.common.PreviewScreenshotResult;
import com.android.tools.render.common.ScreenshotError;
import com.android.tools.render.common.ScreenshotPreviewElement;
import com.android.tools.render.compose.ComposeScreenshot;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class RendererApi {
    static ComposeScreenshot screenshot(String method, List<Map<String, String>> params,
            Map<String, String> preview, String id, String wrapper) {
        // The detector already expanded even bare @Preview siblings and assigned IDs.
        return new ComposeScreenshot(method, params, preview, id, wrapper, false);
    }

    static void refreshProjectClasses(Renderer renderer, JsonObject settings) {
        // Same batch/classpath: isolate static state without rescanning class files.
        renderer.renewProjectClassLoader();
    }

    static Integer resolveDensityDpi(Renderer renderer, ScreenshotPreviewElement element) {
        try {
            Configuration configuration = renderer.getBaseConfiguration().clone();
            element.applyToConfiguration(configuration);
            int dpi = configuration.getDensity().getDpiValue();
            return dpi > 0 ? dpi : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static PreviewScreenshotResult failureResult(PreviewScreenshot screenshot, Throwable failure) {
        return new PreviewScreenshotResult(screenshot.getPreviewId(), screenshot.getMethodFQN(), "",
                new ScreenshotError(failure), null, List.of(), null);
    }

    static List<PreviewScreenshotResult> render(Renderer renderer, PreviewScreenshot screenshot,
            String outputFolder, List<Long> atMillis, List<JsonObject> animations) {
        // Alpha18 can return blank frames without the original composition error.
        // Keep the normal PNG and its diagnostics, even when sampling animations.
        RenderConfiguration config = new RenderConfiguration(false, true, true, false);
        List<PreviewScreenshotResult> rows = renderer.render(screenshot, outputFolder, config);
        if (atMillis.isEmpty() || rows.stream().noneMatch(row -> row.getError() == null)) return rows;

        renderer.renewProjectClassLoader();
        AnimationRenderOptions options = new AnimationRenderOptions(atMillis.size(), null, null, null, null, atMillis);
        List<PreviewAnimationResult> samples = renderer.renderAnimations(screenshot, outputFolder, options);
        if (samples.size() != rows.size()) throw new IllegalStateException("Animation instance count changed");
        List<PreviewScreenshotResult> combined = new ArrayList<>(rows);
        for (int i = 0; i < samples.size(); i++) {
            PreviewScreenshotResult row = rows.get(i);
            PreviewAnimationResult result = samples.get(i);
            if (row.getError() != null) {
                animations.add(null);
                continue;
            }
            if (!row.getPreviewId().equals(result.getPreviewId()) || !row.getMethodFQN().equals(result.getMethodFQN())
                    || !Objects.equals(row.getDisplayName(), result.getDisplayName())) {
                throw new IllegalStateException("Animation instance identity changed");
            }
            if (result.getError() != null) {
                combined.set(i, new PreviewScreenshotResult(row.getPreviewId(), row.getMethodFQN(), row.getImagePath(),
                        result.getError(), row.getDisplayName(), row.getViewInfos(), row.getComponentTreePath(),
                        row.getWarnings(), row.getRenderMetrics()));
                animations.add(null);
                continue;
            }
            JsonObject animation = new JsonObject();
            animation.addProperty("manifestPath", result.getManifestPath());
            JsonArray frames = new JsonArray();
            if (result.getManifest() != null) {
                for (RenderedAnimationFrame frame : result.getManifest().getFrames()) {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("timeMillis", frame.getTimeMillis());
                    entry.addProperty("imagePath", frame.getImagePath());
                    frames.add(entry);
                }
            }
            animation.add("frames", frames);
            animations.add(animation);
        }
        return combined;
    }
}
