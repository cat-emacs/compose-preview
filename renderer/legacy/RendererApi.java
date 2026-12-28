// Static rendering overrides for alpha16/17, compiled only against the requested JAR.
import com.android.tools.configurations.Configuration;
import com.android.tools.preview.PreviewConfigurationKt;
import com.android.tools.render.Renderer;
import com.android.tools.render.common.PreviewScreenshot;
import com.android.tools.render.common.PreviewScreenshotResult;
import com.android.tools.render.common.ScreenshotError;
import com.android.tools.render.common.ScreenshotPreviewElement;
import com.android.tools.render.compose.ComposeScreenshot;
import com.google.gson.JsonObject;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

final class RendererApi {
    static ComposeScreenshot screenshot(String method, List<Map<String, String>> params,
            Map<String, String> preview, String id, String wrapper) {
        return new ComposeScreenshot(method, params, preview, id, wrapper);
    }

    static List<PreviewScreenshotResult> render(Renderer renderer, PreviewScreenshot screenshot,
            String outputFolder, List<Long> atMillis, List<JsonObject> animations) {
        if (!atMillis.isEmpty()) throw new IllegalArgumentException("Animation requires renderer alpha18");
        return renderer.render(screenshot, outputFolder);
    }

    static void refreshProjectClasses(Renderer renderer, JsonObject settings)
            throws ReflectiveOperationException {
        try {
            Renderer.class.getMethod("refreshClassPath", List.class, List.class)
                    .invoke(renderer, ComposePreviewRenderLauncher.readStrings(settings, "classPath"),
                            ComposePreviewRenderLauncher.readStrings(settings, "projectClassPath"));
        } catch (NoSuchMethodException olderRenderer) {
            // Alpha16 has no public classpath refresh API.
        }
    }

    static PreviewScreenshotResult failureResult(PreviewScreenshot screenshot, Throwable failure)
            throws ReflectiveOperationException {
        ScreenshotError error = new ScreenshotError(failure);
        try {
            // Alpha17 adds display/tree fields and requires a non-null image path.
            return PreviewScreenshotResult.class
                    .getConstructor(String.class, String.class, String.class, ScreenshotError.class,
                            String.class, List.class, String.class)
                    .newInstance(screenshot.getPreviewId(), screenshot.getMethodFQN(), "", error,
                            null, java.util.Collections.emptyList(), null);
        } catch (NoSuchMethodException olderRenderer) {
            return PreviewScreenshotResult.class
                    .getConstructor(String.class, String.class, String.class, ScreenshotError.class)
                    .newInstance(screenshot.getPreviewId(), screenshot.getMethodFQN(), "", error);
        }
    }

    static Integer resolveDensityDpi(
            Renderer renderer, ScreenshotPreviewElement previewElement) {
        try {
            Field baseConfiguration = Renderer.class.getDeclaredField("baseConfiguration");
            baseConfiguration.setAccessible(true);
            Configuration configuration =
                    ((Configuration) baseConfiguration.get(renderer)).clone();
            PreviewConfigurationKt.applyTo(
                    previewElement,
                    configuration,
                    ignored -> null);
            int densityDpi = configuration.getDensity().getDpiValue();
            return densityDpi > 0 ? densityDpi : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
