package com.grupo1.controlauto;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.RectF;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.Detection;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Motor Híbrido de Seguimiento de Objetos IA Pro (v4.0 Offline):
 *  1) MediaPipe ObjectDetector con Google EfficientDet-Lite0 (int8, 100% offline):
 *     Mucho más preciso y rápido que SSD MobileNet v1 para detectar Persona, Botella,
 *     Pelota, Celular, Vaso, Mochila y Libro.
 *  2) Tracker Visual por Color HSV (MeanShift / Histograma) integrado:
 *     - Si la IA pierde el objeto por 1 a 15 cuadros (movimiento rápido, giro de perfil
 *       o baja resolución 320x240 de la ESP32-CAM), el tracker visual mantiene el enganche
 *       suavemente sin soltar el objetivo.
 *     - Si el usuario toca CUALQUIER objeto en la pantalla (aunque no esté en las 7 clases
 *       de la IA), fija su firma visual HSV y lo sigue en tiempo real tanto en Auto como en Dron.
 */
public class TelloAiObjectTracker {

    public static final int CAPTURE_WIDTH = 480;
    public static final int CAPTURE_HEIGHT = 360;

    private static final String MODEL_ASSET_NAME = "efficientdet_lite0.tflite";

    // Límites seguros y suaves de velocidad automática RC [-100 .. +100]
    private static final int MAX_AUTO_YAW = 28;
    private static final int MAX_AUTO_THROTTLE = 14;
    private static final int MAX_AUTO_PITCH_FWD = 26;
    private static final int MAX_AUTO_PITCH_BACK = 24;

    // Zonas muertas visuales para evitar oscilaciones en estacionario
    private static final float DEADBAND_X = 0.065f;
    private static final float DEADBAND_Y = 0.130f;
    private static final float DEADBAND_DIST = 0.095f;

    // Memoria corta, puente visual y búsqueda activa
    private static final long VISUAL_BRIDGE_MAX_MS = 1400L; // hasta 1.4 s siguiendo por color si la IA parpadea
    private static final long LOST_MEMORY_MS = 350L;
    private static final long SEARCH_MAX_MS = 2200L;
    private static final int SEARCH_YAW = 18;

    private static final String VISUAL_ONLY_CLASS = "__visual_color__";

    public static class TrackableClassSpec {
        public final String classEn;
        public final String labelEs;
        public final String menuTitleEs;
        public final float minConfInitial;
        public final float minConfContinuity;
        public final float minConfZoomPass;
        public final float defaultRefSize;
        public final float minRefSize;
        public final float maxRefSize;
        public final float tooCloseSize;
        public final float maxAspectWOverH;
        public final float aimYFactor;
        public final boolean isPerson;

        TrackableClassSpec(String classEn, String labelEs, String menuTitleEs,
                           float minConfInitial, float minConfContinuity, float minConfZoomPass,
                           float defaultRefSize, float minRefSize, float maxRefSize,
                           float tooCloseSize, float maxAspectWOverH,
                           float aimYFactor, boolean isPerson) {
            this.classEn = classEn;
            this.labelEs = labelEs;
            this.menuTitleEs = menuTitleEs;
            this.minConfInitial = minConfInitial;
            this.minConfContinuity = minConfContinuity;
            this.minConfZoomPass = minConfZoomPass;
            this.defaultRefSize = defaultRefSize;
            this.minRefSize = minRefSize;
            this.maxRefSize = maxRefSize;
            this.tooCloseSize = tooCloseSize;
            this.maxAspectWOverH = maxAspectWOverH;
            this.aimYFactor = aimYFactor;
            this.isPerson = isPerson;
        }
    }

    private static final TrackableClassSpec[] COMMON_SPECS = new TrackableClassSpec[]{
            new TrackableClassSpec(
                    "person", "PERSONA", "Solo Persona (1 m · IA + Visual)",
                    0.36f, 0.25f, 0.38f,
                    0.64f, 0.60f, 0.68f, 0.78f,
                    1.50f, 0.45f, true
            ),
            new TrackableClassSpec(
                    "bottle", "BOTELLA", "Solo Botella (IA + Visual)",
                    0.26f, 0.20f, 0.28f,
                    0.20f, 0.13f, 0.26f, 0.34f,
                    1.50f, 0.50f, false
            ),
            new TrackableClassSpec(
                    "sports ball", "PELOTA", "Solo Pelota (IA + Visual)",
                    0.26f, 0.20f, 0.28f,
                    0.18f, 0.11f, 0.25f, 0.33f,
                    1.60f, 0.50f, false
            ),
            new TrackableClassSpec(
                    "cell phone", "CELULAR", "Solo Celular (IA + Visual)",
                    0.28f, 0.21f, 0.30f,
                    0.16f, 0.10f, 0.23f, 0.31f,
                    1.90f, 0.50f, false
            ),
            new TrackableClassSpec(
                    "cup", "VASO", "Solo Vaso / Taza (IA + Visual)",
                    0.28f, 0.21f, 0.30f,
                    0.17f, 0.11f, 0.24f, 0.32f,
                    1.70f, 0.50f, false
            ),
            new TrackableClassSpec(
                    "backpack", "MOCHILA", "Solo Mochila (IA + Visual)",
                    0.30f, 0.22f, 0.32f,
                    0.30f, 0.19f, 0.39f, 0.49f,
                    1.70f, 0.50f, false
            ),
            new TrackableClassSpec(
                    "book", "LIBRO", "Solo Libro (IA + Visual)",
                    0.30f, 0.22f, 0.32f,
                    0.21f, 0.13f, 0.28f, 0.37f,
                    2.15f, 0.50f, false
            )
    };

    private static final TrackableClassSpec VISUAL_SPEC = new TrackableClassSpec(
            VISUAL_ONLY_CLASS, "OBJETO VISUAL", "Tocar cualquier objeto (Color / Visual)",
            0.25f, 0.20f, 0.25f,
            0.18f, 0.09f, 0.34f, 0.45f,
            2.40f, 0.50f, false
    );

    private static final Map<String, TrackableClassSpec> SPEC_BY_EN = new HashMap<>();
    static {
        for (TrackableClassSpec spec : COMMON_SPECS) {
            SPEC_BY_EN.put(spec.classEn, spec);
        }
        SPEC_BY_EN.put(VISUAL_ONLY_CLASS, VISUAL_SPEC);
    }

    public static class DetectedBox {
        public String classEn = "";
        public String labelEs = "";
        public float confidence;
        public float left;
        public float top;
        public float right;
        public float bottom;
        public boolean isPrimaryTarget;
        public boolean fromZoomPass;

        public float centerX() {
            return (left + right) * 0.5f;
        }

        public float centerY() {
            return (top + bottom) * 0.5f;
        }
    }

    public static class AiTrackingOutput {
        public boolean modelReady = false;
        public boolean targetLocked = false;
        public boolean usedZoomPass = false;
        public String lockedLabelEs = "";
        public String filterShortLabelEs = "IA PRO";
        public String distanceActionEs = "DISTANCIA OK";
        public int lockedConfidencePct = 0;
        public long inferenceTimeMs = 0L;

        public boolean searching = false;
        public int searchDir = 0;

        public float distanceError = 0f;
        public float approachRate = 0f;
        public boolean tooClose = false;
        // true = este cuadro se siguió SOLO por color (la IA no lo confirmó): menos confiable
        public boolean colorBridgeOnly = false;

        public float normLeft = 0f;
        public float normTop = 0f;
        public float normRight = 0f;
        public float normBottom = 0f;
        public float normCenterX = 0.5f;
        public float normCenterY = 0.5f;

        public final List<DetectedBox> detections = new ArrayList<>();

        public int cmdRollA = 0;
        public int cmdPitchB = 0;
        public int cmdThrottleC = 0;
        public int cmdYawD = 0;
    }

    // Motor MediaPipe EfficientDet-Lite0
    private ObjectDetector objectDetector;
    private volatile boolean initialized = false;
    private volatile String initErrorMessage = null;

    // 0 = Automático IA+Visual, 1..7 = objeto específico, 8 = Solo Visual por Toque
    private volatile int selectedFilterIndex = 0;
    private volatile String selectedFilterClassEn = null;

    private String lockedClassEn = null;
    private volatile float referenceApparentSize = 0.20f;
    private volatile boolean needsInitialSizeLock = true;

    // Opciones por vehículo (el dron usa los valores por defecto; el auto los ajusta):
    // - fixedClassReference: mantener la distancia calibrada de cada clase (defaultRefSize)
    //   en lugar del tamaño que tenía el objeto al engancharlo.
    // - activeSearchMs: cuánto tiempo girar buscando cuando el objeto sale por un costado.
    private volatile boolean fixedClassReference = false;
    private volatile long activeSearchMs = SEARCH_MAX_MS;
    // fastResponse: menos suavizado para reaccionar antes (el auto lo activa; el dron no)
    private volatile boolean fastResponse = false;
    // visualBridgeMaxMs: cuánto seguir solo por color cuando la IA parpadea
    // searchFromAiOnly: buscar hacia el último lado CONFIRMADO por la IA (no por el color, que puede derivar)
    private volatile long visualBridgeMaxMs = VISUAL_BRIDGE_MAX_MS;
    private volatile boolean searchFromAiOnly = false;

    private boolean hasSmoothedState = false;
    private float smoothCx = 0.5f;
    private float smoothAimY = 0.5f;
    private float smoothLeft = 0.42f;
    private float smoothTop = 0.35f;
    private float smoothRight = 0.58f;
    private float smoothBottom = 0.65f;
    private float smoothApparentSize = 0.20f;
    private int lastLockedConfPct = 0;
    private boolean lastUsedZoom = false;

    private float prevErrX = 0f;
    private float prevErrDist = 0f;
    private long prevFrameTimeMs = 0L;
    private int consecutiveLostFrames = 12;

    private long lastSeenMs = 0L;
    private long lastAiConfirmedMs = 0L;
    private float lastSeenErrX = 0f;
    private float lastAiSeenErrX = 0f;
    private float prevSizeForRate = 0f;
    private float approachRateEma = 0f;

    // Firma Visual HSV (Histograma 18 bins de Hue + rango Sat/Val) para tracking continuo
    private static final int HUE_BINS = 18;
    private final float[] targetHueHist = new float[HUE_BINS];
    private float targetMeanSat = 0.5f;
    private float targetMeanVal = 0.5f;
    private boolean hasVisualSignature = false;
    private int[] lastFramePixels = null;
    private int lastFrameW = 0;
    private int lastFrameH = 0;
    private final float[] hsvTmp = new float[3];

    private final List<DetectedBox> lastDetections = new ArrayList<>();

    public static String[] getFilterMenuLabels() {
        String[] items = new String[COMMON_SPECS.length + 2];
        items[0] = "IA Pro Automático (EfficientDet + Color)";
        for (int i = 0; i < COMMON_SPECS.length; i++) {
            items[i + 1] = COMMON_SPECS[i].menuTitleEs;
        }
        items[COMMON_SPECS.length + 1] = VISUAL_SPEC.menuTitleEs;
        return items;
    }

    public synchronized void setSelectedFilterIndex(int index) {
        if (index <= 0) {
            this.selectedFilterIndex = 0;
            this.selectedFilterClassEn = null;
        } else if (index <= COMMON_SPECS.length) {
            this.selectedFilterIndex = index;
            this.selectedFilterClassEn = COMMON_SPECS[index - 1].classEn;
        } else {
            this.selectedFilterIndex = COMMON_SPECS.length + 1;
            this.selectedFilterClassEn = VISUAL_ONLY_CLASS;
        }
        resetTrackingState();
    }

    public int getSelectedFilterIndex() {
        return selectedFilterIndex;
    }

    public String getSelectedFilterShortLabel() {
        int idx = selectedFilterIndex;
        if (idx <= 0) return "IA PRO";
        if (idx <= COMMON_SPECS.length) return COMMON_SPECS[idx - 1].labelEs;
        return "VISUAL";
    }

    public synchronized boolean initialize(Context context) {
        if (initialized && objectDetector != null) {
            return true;
        }
        try {
            BaseOptions baseOptions = BaseOptions.builder()
                    .setModelAssetPath(MODEL_ASSET_NAME)
                    .build();

            ObjectDetector.ObjectDetectorOptions options =
                    ObjectDetector.ObjectDetectorOptions.builder()
                            .setBaseOptions(baseOptions)
                            .setRunningMode(RunningMode.IMAGE)
                            .setMaxResults(8)
                            .setScoreThreshold(0.22f)
                            .build();

            objectDetector = ObjectDetector.createFromOptions(context.getApplicationContext(), options);
            initialized = true;
            initErrorMessage = null;
            return true;
        } catch (Throwable t) {
            initialized = false;
            initErrorMessage = t.getMessage();
            return false;
        }
    }

    public boolean isInitialized() {
        return initialized;
    }

    public String getInitErrorMessage() {
        return initErrorMessage;
    }

    public void setFixedClassReference(boolean enabled) {
        this.fixedClassReference = enabled;
    }

    public void setVisualBridgeMaxMs(long ms) {
        this.visualBridgeMaxMs = Math.max(0L, Math.min(VISUAL_BRIDGE_MAX_MS, ms));
    }

    public void setSearchFromAiOnly(boolean enabled) {
        this.searchFromAiOnly = enabled;
    }

    public void setFastResponse(boolean enabled) {
        this.fastResponse = enabled;
    }

    public void setActiveSearchMs(long searchMs) {
        this.activeSearchMs = Math.max(0L, Math.min(SEARCH_MAX_MS, searchMs));
    }

    // El objeto "visual" (tocado en pantalla) no tiene tamaño real conocido: usa el medido
    private float referenceSizeFor(TrackableClassSpec spec, float measuredApparent) {
        if (fixedClassReference && spec != VISUAL_SPEC) {
            return spec.defaultRefSize;
        }
        return clampFloat(measuredApparent, spec.minRefSize, spec.maxRefSize);
    }

    public synchronized void resetTrackingState() {
        this.hasSmoothedState = false;
        this.lockedClassEn = null;
        this.needsInitialSizeLock = true;
        this.consecutiveLostFrames = 0;
        this.prevErrX = 0f;
        this.prevErrDist = 0f;
        this.referenceApparentSize = 0.20f;
        this.lastSeenMs = 0L;
        this.lastAiConfirmedMs = 0L;
        this.lastSeenErrX = 0f;
        this.lastAiSeenErrX = 0f;
        this.approachRateEma = 0f;
        this.prevSizeForRate = 0f;
        this.hasVisualSignature = false;
        this.lastDetections.clear();
    }

    /**
     * Tocar cualquier lugar del video fija inmediatamente el objeto:
     *  - Si tocas un recuadro detectado por la IA (EfficientDet), lo fija con IA + Color.
     *  - Si tocas cualquier otro objeto en pantalla (una pelota, taza, juguete, mano, etc.),
     *    captura su firma visual de color HSV y lo sigue directamente en tiempo real.
     */
    public synchronized String lockObjectAtPoint(float vNormX, float vNormY) {
        DetectedBox bestHit = null;
        float bestDist = Float.MAX_VALUE;

        if (!VISUAL_ONLY_CLASS.equals(selectedFilterClassEn)) {
            for (DetectedBox box : lastDetections) {
                if (vNormX >= (box.left - 0.06f) && vNormX <= (box.right + 0.06f)
                        && vNormY >= (box.top - 0.06f) && vNormY <= (box.bottom + 0.06f)) {
                    float d = (float) Math.hypot(vNormX - box.centerX(), vNormY - box.centerY());
                    if (d < bestDist) {
                        bestDist = d;
                        bestHit = box;
                    }
                }
            }
        }

        long now = System.currentTimeMillis();

        if (bestHit != null) {
            TrackableClassSpec spec = SPEC_BY_EN.get(bestHit.classEn);
            if (spec != null) {
                this.lockedClassEn = spec.classEn;
                this.smoothCx = bestHit.centerX();
                this.smoothAimY = computeAimY(bestHit, spec);
                this.smoothLeft = bestHit.left;
                this.smoothTop = bestHit.top;
                this.smoothRight = bestHit.right;
                this.smoothBottom = bestHit.bottom;

                float apparent = computeApparentSize(bestHit, spec);
                this.referenceApparentSize = referenceSizeFor(spec, apparent);
                this.smoothApparentSize = apparent;
                this.needsInitialSizeLock = false;
                this.hasSmoothedState = true;
                this.consecutiveLostFrames = 0;
                this.prevErrX = 0f;
                this.prevErrDist = 0f;
                this.lastSeenMs = now;
                this.lastAiConfirmedMs = now;
                this.lastSeenErrX = (this.smoothCx - 0.5f) * 2.0f; this.lastAiSeenErrX = this.lastSeenErrX;
                this.prevSizeForRate = apparent;
                this.approachRateEma = 0f;
                this.lastLockedConfPct = Math.round(bestHit.confidence * 100f);
                this.lastUsedZoom = bestHit.fromZoomPass;

                if (lastFramePixels != null && lastFrameW > 0 && lastFrameH > 0) {
                    learnVisualSignature(lastFramePixels, lastFrameW, lastFrameH,
                            bestHit.left, bestHit.top, bestHit.right, bestHit.bottom, 1.0f);
                }
                return spec.labelEs + " IA (" + this.lastLockedConfPct + "%)";
            }
        }

        // Modo Toque Libre (Tracker Visual HSV sobre el punto tocado)
        if (lastFramePixels == null || lastFrameW <= 0 || lastFrameH <= 0) {
            return null;
        }
        float halfW = 0.085f;
        float halfH = 0.110f;
        float left = clamp01(vNormX - halfW);
        float top = clamp01(vNormY - halfH);
        float right = clamp01(vNormX + halfW);
        float bottom = clamp01(vNormY + halfH);

        boolean learned = learnVisualSignature(lastFramePixels, lastFrameW, lastFrameH, left, top, right, bottom, 1.0f);
        if (!learned) {
            return null;
        }

        this.lockedClassEn = VISUAL_ONLY_CLASS;
        this.smoothCx = (left + right) * 0.5f;
        this.smoothAimY = (top + bottom) * 0.5f;
        this.smoothLeft = left;
        this.smoothTop = top;
        this.smoothRight = right;
        this.smoothBottom = bottom;
        float apparent = (float) Math.sqrt(Math.max(0.01f, (right - left) * (bottom - top)));
        this.referenceApparentSize = clampFloat(apparent, VISUAL_SPEC.minRefSize, VISUAL_SPEC.maxRefSize);
        this.smoothApparentSize = apparent;
        this.needsInitialSizeLock = false;
        this.hasSmoothedState = true;
        this.consecutiveLostFrames = 0;
        this.prevErrX = 0f;
        this.prevErrDist = 0f;
        this.lastSeenMs = now;
        this.lastAiConfirmedMs = now;
        this.lastSeenErrX = (this.smoothCx - 0.5f) * 2.0f; this.lastAiSeenErrX = this.lastSeenErrX;
        this.prevSizeForRate = apparent;
        this.approachRateEma = 0f;
        this.lastLockedConfPct = 90;
        this.lastUsedZoom = false;
        return "OBJETO VISUAL (COLOR)";
    }

    public synchronized void processFrame(Bitmap frameBitmap, int currentTofCm, AiTrackingOutput out) {
        out.modelReady = initialized;
        out.usedZoomPass = false;
        out.filterShortLabelEs = getSelectedFilterShortLabel();
        out.lockedLabelEs = "";
        out.distanceActionEs = "DISTANCIA OK";
        out.searching = false;
        out.colorBridgeOnly = false;
        out.searchDir = 0;
        out.distanceError = 0f;
        out.approachRate = 0f;
        out.tooClose = false;
        out.detections.clear();
        out.cmdRollA = 0;
        out.cmdPitchB = 0;
        out.cmdThrottleC = 0;
        out.cmdYawD = 0;

        if (frameBitmap == null || frameBitmap.isRecycled()) {
            out.targetLocked = false;
            return;
        }

        int srcW = frameBitmap.getWidth();
        int srcH = frameBitmap.getHeight();
        if (srcW <= 0 || srcH <= 0) {
            out.targetLocked = false;
            return;
        }

        if (lastFramePixels == null || lastFramePixels.length != srcW * srcH) {
            lastFramePixels = new int[srcW * srcH];
        }
        lastFrameW = srcW;
        lastFrameH = srcH;
        frameBitmap.getPixels(lastFramePixels, 0, srcW, 0, 0, srcW, srcH);

        long t0 = System.currentTimeMillis();
        lastDetections.clear();

        boolean isVisualOnlyMode = VISUAL_ONLY_CLASS.equals(selectedFilterClassEn)
                || VISUAL_ONLY_CLASS.equals(lockedClassEn);

        // 1. DETECCIÓN IA (MediaPipe EfficientDet-Lite0)
        if (!isVisualOnlyMode && initialized && objectDetector != null) {
            runMediaPipeDetection(frameBitmap, 0f, 0f, 1f, 1f, false);

            // Pasada 2 (Zoom digital 1.8x) si el objeto seguido se alejó o no apareció
            boolean recentlySeen = hasSmoothedState && (t0 - lastSeenMs) <= SEARCH_MAX_MS;
            String desiredClass = (selectedFilterClassEn != null)
                    ? selectedFilterClassEn
                    : (recentlySeen ? lockedClassEn : null);

            boolean needZoomPass = (desiredClass != null)
                    ? !containsDetectionOfClass(desiredClass)
                    : lastDetections.isEmpty();

            if (needZoomPass) {
                float zoomSpan = 0.56f;
                float focusX = (hasSmoothedState && consecutiveLostFrames <= 6) ? smoothCx : 0.50f;
                float focusY = (hasSmoothedState && consecutiveLostFrames <= 6) ? smoothAimY : 0.50f;

                float roiL = clampFloat(focusX - zoomSpan * 0.5f, 0f, 1f - zoomSpan);
                float roiT = clampFloat(focusY - zoomSpan * 0.5f, 0f, 1f - zoomSpan);
                int cropX = Math.max(0, Math.round(roiL * srcW));
                int cropY = Math.max(0, Math.round(roiT * srcH));
                int cropW = Math.max(16, Math.min(srcW - cropX, Math.round(zoomSpan * srcW)));
                int cropH = Math.max(16, Math.min(srcH - cropY, Math.round(zoomSpan * srcH)));

                Bitmap cropped = null;
                try {
                    cropped = Bitmap.createBitmap(frameBitmap, cropX, cropY, cropW, cropH);
                    runMediaPipeDetection(cropped,
                            (float) cropX / srcW, (float) cropY / srcH,
                            (float) (cropX + cropW) / srcW, (float) (cropY + cropH) / srcH,
                            true);
                } catch (Exception ignored) {
                } finally {
                    if (cropped != null && !cropped.isRecycled()) {
                        cropped.recycle();
                    }
                }
            }
        }

        DetectedBox bestTarget = isVisualOnlyMode ? null : selectBestTarget(t0);
        boolean trackedByVisualBridge = false;

        // 2. CAPA HÍBRIDA VISUAL (HSV MeanShift):
        //    - Si estamos en modo visual por toque, o si la IA parpadeó por movimiento/baja resolución,
        //      el tracker visual busca el color del objeto cerca de su última posición y mantiene el enganche.
        if (bestTarget != null) {
            lastAiConfirmedMs = t0;
            // Actualizar firma visual suavemente mientras la IA confirma el objeto
            learnVisualSignature(lastFramePixels, srcW, srcH,
                    bestTarget.left, bestTarget.top, bestTarget.right, bestTarget.bottom,
                    hasVisualSignature ? 0.25f : 1.0f);
        } else if (hasSmoothedState && hasVisualSignature
                && (isVisualOnlyMode || (t0 - lastAiConfirmedMs <= visualBridgeMaxMs))) {
            DetectedBox visualHit = trackVisualColorWindow(lastFramePixels, srcW, srcH);
            if (visualHit != null) {
                bestTarget = visualHit;
                trackedByVisualBridge = true;
                lastDetections.add(visualHit);
            }
        }

        out.inferenceTimeMs = System.currentTimeMillis() - t0;

        if (bestTarget != null) {
            bestTarget.isPrimaryTarget = true;
        }
        out.detections.addAll(lastDetections);

        // 3. Si no se encontró ni por IA ni por Tracker Visual
        if (bestTarget == null) {
            consecutiveLostFrames++;
            long lostMs = t0 - lastSeenMs;
            TrackableClassSpec prevSpec = (lockedClassEn != null) ? SPEC_BY_EN.get(lockedClassEn) : null;

            if (hasSmoothedState && prevSpec != null && lostMs <= LOST_MEMORY_MS) {
                out.targetLocked = true;
                out.lockedLabelEs = prevSpec.labelEs;
                out.distanceActionEs = "HOVER";
                out.usedZoomPass = lastUsedZoom;
                out.lockedConfidencePct = lastLockedConfPct;
                out.normLeft = smoothLeft;
                out.normTop = smoothTop;
                out.normRight = smoothRight;
                out.normBottom = smoothBottom;
                out.normCenterX = smoothCx;
                out.normCenterY = smoothAimY;
            } else if (hasSmoothedState && prevSpec != null && lostMs <= activeSearchMs
                    && Math.abs(searchFromAiOnly ? lastAiSeenErrX : lastSeenErrX) > 0.25f) {
                out.targetLocked = false;
                out.searching = true;
                out.searchDir = ((searchFromAiOnly ? lastAiSeenErrX : lastSeenErrX) > 0f) ? 1 : -1;
                out.lockedLabelEs = prevSpec.labelEs;
                out.cmdYawD = out.searchDir * SEARCH_YAW;
                out.distanceActionEs = (out.searchDir > 0) ? "BUSCANDO →" : "← BUSCANDO";
                prevErrX = 0f;
                prevErrDist = 0f;
            } else {
                out.targetLocked = false;
                if (lostMs > SEARCH_MAX_MS && !VISUAL_ONLY_CLASS.equals(lockedClassEn)) {
                    hasSmoothedState = false;
                    lockedClassEn = null;
                    needsInitialSizeLock = true;
                    approachRateEma = 0f;
                    hasVisualSignature = false;
                }
                prevErrX = 0f;
                prevErrDist = 0f;
            }
            return;
        }

        TrackableClassSpec activeSpec = SPEC_BY_EN.get(bestTarget.classEn);
        if (activeSpec == null) {
            activeSpec = VISUAL_SPEC;
        }

        if (lockedClassEn == null || (!trackedByVisualBridge && !lockedClassEn.equals(activeSpec.classEn))) {
            lockedClassEn = activeSpec.classEn;
            needsInitialSizeLock = true;
            hasSmoothedState = false;
            prevErrX = 0f;
            prevErrDist = 0f;
            approachRateEma = 0f;
        }

        float rawCx = bestTarget.centerX();
        float rawAimY = computeAimY(bestTarget, activeSpec);
        float rawSize = computeApparentSize(bestTarget, activeSpec);

        long dtMs = (prevFrameTimeMs > 0L) ? (t0 - prevFrameTimeMs) : 85L;
        float dtSec = clampFloat(dtMs / 1000.0f, 0.04f, 0.45f);
        prevFrameTimeMs = t0;

        if (!hasSmoothedState || consecutiveLostFrames > 4) {
            smoothCx = rawCx;
            smoothAimY = rawAimY;
            smoothLeft = bestTarget.left;
            smoothTop = bestTarget.top;
            smoothRight = bestTarget.right;
            smoothBottom = bestTarget.bottom;
            smoothApparentSize = rawSize;
            prevSizeForRate = rawSize;
            approachRateEma = 0f;
            hasSmoothedState = true;
        } else {
            float alphaPos = trackedByVisualBridge ? 0.50f : 0.44f;
            float alphaSize = trackedByVisualBridge ? 0.28f : 0.36f;
            if (fastResponse) {
                alphaPos = trackedByVisualBridge ? 0.62f : 0.66f;
                alphaSize = trackedByVisualBridge ? 0.42f : 0.58f;
            }
            smoothCx += alphaPos * (rawCx - smoothCx);
            smoothAimY += alphaPos * (rawAimY - smoothAimY);
            smoothLeft += alphaPos * (bestTarget.left - smoothLeft);
            smoothTop += alphaPos * (bestTarget.top - smoothTop);
            smoothRight += alphaPos * (bestTarget.right - smoothRight);
            smoothBottom += alphaPos * (bestTarget.bottom - smoothBottom);
            smoothApparentSize += alphaSize * (rawSize - smoothApparentSize);

            float instRate = (smoothApparentSize - prevSizeForRate) / (dtSec * Math.max(0.08f, referenceApparentSize));
            approachRateEma += 0.35f * (clampFloat(instRate, -1.8f, 1.8f) - approachRateEma);
            prevSizeForRate = smoothApparentSize;
        }

        if (needsInitialSizeLock) {
            referenceApparentSize = referenceSizeFor(activeSpec, smoothApparentSize);
            needsInitialSizeLock = false;
        }

        consecutiveLostFrames = 0;
        lastSeenMs = t0;
        lastLockedConfPct = Math.round(bestTarget.confidence * 100f);
        lastUsedZoom = bestTarget.fromZoomPass;

        // 4. Controlador PD de 3 ejes (Yaw + Pitch + Throttle)
        float errX = (smoothCx - 0.50f) * 2.0f;
        float errY = (0.50f - smoothAimY) * 2.0f;
        float errDist = (referenceApparentSize - smoothApparentSize) / Math.max(0.08f, referenceApparentSize);
        lastSeenErrX = errX;
        if (!trackedByVisualBridge || isVisualOnlyMode) {
            lastAiSeenErrX = errX;
        }

        int cmdYaw = 0;
        if (Math.abs(errX) > DEADBAND_X) {
            float dErrX = (errX - prevErrX) / dtSec;
            float rawYaw = (errX * 36.0f) + (dErrX * 5.0f);
            cmdYaw = clampInt(Math.round(rawYaw), -MAX_AUTO_YAW, MAX_AUTO_YAW);
            if (Math.abs(cmdYaw) < 7) cmdYaw = (errX > 0f) ? 7 : -7;
        }
        prevErrX = errX;

        int cmdThrottle = 0;
        if (Math.abs(errY) > DEADBAND_Y) {
            float rawThr = errY * 22.0f;
            cmdThrottle = clampInt(Math.round(rawThr), -MAX_AUTO_THROTTLE, MAX_AUTO_THROTTLE);
            if (cmdThrottle < 0 && currentTofCm > 0 && currentTofCm <= 55) {
                cmdThrottle = 0;
            }
        }

        int cmdPitch = 0;
        boolean tooClose = smoothApparentSize >= activeSpec.tooCloseSize || errDist < -0.22f;
        String distAction = "DISTANCIA OK";

        if (tooClose) {
            cmdPitch = -clampInt(Math.round(14.0f + Math.abs(errDist) * 26.0f), 12, MAX_AUTO_PITCH_BACK);
            distAction = "MUY CERCA · ATRÁS";
        } else if (Math.abs(errX) < 0.42f) {
            if (errDist > DEADBAND_DIST) {
                float dErrDist = (errDist - prevErrDist) / dtSec;
                float rawFwd = (errDist * 30.0f) + (dErrDist * 3.0f);
                cmdPitch = clampInt(Math.round(rawFwd), 10, MAX_AUTO_PITCH_FWD);
                distAction = "SIGUIENDO · AVANZA";
            } else if (errDist < -DEADBAND_DIST) {
                float rawBack = Math.abs(errDist) * 28.0f;
                cmdPitch = -clampInt(Math.round(rawBack), 10, MAX_AUTO_PITCH_BACK);
                distAction = "SE ACERCA · ATRÁS";
            }
        } else {
            distAction = "CENTRANDO GIRO";
        }
        prevErrDist = errDist;

        out.targetLocked = true;
        out.colorBridgeOnly = trackedByVisualBridge && !isVisualOnlyMode;
        out.usedZoomPass = bestTarget.fromZoomPass;
        out.lockedLabelEs = trackedByVisualBridge
                ? (activeSpec.labelEs + " [COLOR]")
                : activeSpec.labelEs;
        out.distanceActionEs = distAction;
        out.lockedConfidencePct = lastLockedConfPct;
        out.distanceError = errDist;
        out.approachRate = approachRateEma;
        out.tooClose = tooClose;
        out.normLeft = smoothLeft;
        out.normTop = smoothTop;
        out.normRight = smoothRight;
        out.normBottom = smoothBottom;
        out.normCenterX = smoothCx;
        out.normCenterY = smoothAimY;
        out.cmdRollA = 0;
        out.cmdPitchB = cmdPitch;
        out.cmdThrottleC = cmdThrottle;
        out.cmdYawD = cmdYaw;
    }

    // =========================================================================
    // MOTOR 1: DETECCIÓN CON MEDIAPIPE EFFICIENTDET-LITE0
    // =========================================================================

    private void runMediaPipeDetection(
            Bitmap bmp,
            float roiL, float roiT, float roiR, float roiB,
            boolean isZoomPass) {

        if (objectDetector == null || bmp == null || bmp.isRecycled()) return;

        MPImage mpImage = new BitmapImageBuilder(bmp).build();
        ObjectDetectorResult result = objectDetector.detect(mpImage);
        if (result == null || result.detections() == null) return;

        float bmpW = Math.max(1f, bmp.getWidth());
        float bmpH = Math.max(1f, bmp.getHeight());
        float roiW = roiR - roiL;
        float roiH = roiB - roiT;
        String filterClass = this.selectedFilterClassEn;

        for (Detection det : result.detections()) {
            if (det.categories() == null || det.categories().isEmpty()) continue;
            Category cat = det.categories().get(0);
            String rawEn = (cat.categoryName() != null)
                    ? cat.categoryName().trim().toLowerCase(Locale.US) : "";
            float score = cat.score();

            if (filterClass != null && !filterClass.equals(rawEn)) continue;
            TrackableClassSpec spec = SPEC_BY_EN.get(rawEn);
            if (spec == null || VISUAL_ONLY_CLASS.equals(spec.classEn)) continue;

            boolean isContinuing = hasSmoothedState && rawEn.equals(lockedClassEn);
            float minRequired = isZoomPass
                    ? spec.minConfZoomPass
                    : (isContinuing ? spec.minConfContinuity : spec.minConfInitial);
            if (score < minRequired) continue;
            if (isZoomPass && spec.isPerson) continue;

            RectF bb = det.boundingBox();
            float cLeft = clamp01(bb.left / bmpW);
            float cTop = clamp01(bb.top / bmpH);
            float cRight = clamp01(bb.right / bmpW);
            float cBottom = clamp01(bb.bottom / bmpH);

            float cW = cRight - cLeft;
            float cH = cBottom - cTop;
            if (cW < 0.02f || cH < 0.03f) continue;
            if (isZoomPass && (cW > 0.82f || cH > 0.90f)) continue;

            float fullLeft = clamp01(roiL + cLeft * roiW);
            float fullTop = clamp01(roiT + cTop * roiH);
            float fullRight = clamp01(roiL + cRight * roiW);
            float fullBottom = clamp01(roiT + cBottom * roiH);

            float fullW = fullRight - fullLeft;
            float fullH = fullBottom - fullTop;
            if (fullW < 0.015f || fullH < 0.03f) continue;
            if (fullW > spec.maxAspectWOverH * fullH) continue;

            DetectedBox box = new DetectedBox();
            box.classEn = spec.classEn;
            box.labelEs = spec.labelEs;
            box.confidence = score;
            box.left = fullLeft;
            box.top = fullTop;
            box.right = fullRight;
            box.bottom = fullBottom;
            box.isPrimaryTarget = false;
            box.fromZoomPass = isZoomPass;
            lastDetections.add(box);
        }
    }

    // =========================================================================
    // MOTOR 2: TRACKER VISUAL HSV (HISTOGRAMA + MEAN-SHIFT EN VENTANA LOCAL)
    // =========================================================================

    private boolean learnVisualSignature(int[] pixels, int w, int h,
                                         float nLeft, float nTop, float nRight, float nBottom,
                                         float blendAlpha) {
        // Muestrear el 55% interior de la caja para evitar el fondo
        float padX = (nRight - nLeft) * 0.22f;
        float padY = (nBottom - nTop) * 0.22f;
        int x0 = Math.max(0, Math.round((nLeft + padX) * w));
        int y0 = Math.max(0, Math.round((nTop + padY) * h));
        int x1 = Math.min(w - 1, Math.round((nRight - padX) * w));
        int y1 = Math.min(h - 1, Math.round((nBottom - padY) * h));
        if (x1 <= x0 + 2 || y1 <= y0 + 2) return false;

        float[] hist = new float[HUE_BINS];
        float satSum = 0f;
        float valSum = 0f;
        int count = 0;
        int stepX = Math.max(1, (x1 - x0) / 20);
        int stepY = Math.max(1, (y1 - y0) / 20);

        for (int y = y0; y <= y1; y += stepY) {
            int row = y * w;
            for (int x = x0; x <= x1; x += stepX) {
                Color.colorToHSV(pixels[row + x], hsvTmp);
                float hue = hsvTmp[0]; // 0..360
                float sat = hsvTmp[1]; // 0..1
                float val = hsvTmp[2]; // 0..1
                if (val < 0.12f) continue;

                int bin = Math.min(HUE_BINS - 1, Math.max(0, (int) (hue / (360f / HUE_BINS))));
                float weight = (sat > 0.18f) ? (0.4f + sat) : 0.25f;
                hist[bin] += weight;
                satSum += sat;
                valSum += val;
                count++;
            }
        }

        if (count < 8) return false;

        float total = 0f;
        for (int i = 0; i < HUE_BINS; i++) total += hist[i];
        if (total <= 0.001f) return false;
        for (int i = 0; i < HUE_BINS; i++) hist[i] /= total;

        float meanSat = satSum / count;
        float meanVal = valSum / count;

        if (!hasVisualSignature || blendAlpha >= 0.99f) {
            System.arraycopy(hist, 0, targetHueHist, 0, HUE_BINS);
            targetMeanSat = meanSat;
            targetMeanVal = meanVal;
        } else {
            for (int i = 0; i < HUE_BINS; i++) {
                targetHueHist[i] = targetHueHist[i] * (1f - blendAlpha) + hist[i] * blendAlpha;
            }
            targetMeanSat = targetMeanSat * (1f - blendAlpha) + meanSat * blendAlpha;
            targetMeanVal = targetMeanVal * (1f - blendAlpha) + meanVal * blendAlpha;
        }
        hasVisualSignature = true;
        return true;
    }

    private DetectedBox trackVisualColorWindow(int[] pixels, int w, int h) {
        float boxW = Math.max(0.08f, smoothRight - smoothLeft);
        float boxH = Math.max(0.10f, smoothBottom - smoothTop);

        // Ventana de búsqueda ampliada alrededor de la última posición conocida
        float searchPadX = Math.max(0.12f, boxW * 0.70f);
        float searchPadY = Math.max(0.12f, boxH * 0.70f);
        int sx0 = Math.max(0, Math.round((smoothLeft - searchPadX) * w));
        int sy0 = Math.max(0, Math.round((smoothTop - searchPadY) * h));
        int sx1 = Math.min(w - 1, Math.round((smoothRight + searchPadX) * w));
        int sy1 = Math.min(h - 1, Math.round((smoothBottom + searchPadY) * h));
        if (sx1 <= sx0 + 4 || sy1 <= sy0 + 4) return null;

        int step = Math.max(2, Math.min(w, h) / 120);
        double sumW = 0.0;
        double sumX = 0.0;
        double sumY = 0.0;
        double sumXX = 0.0;
        double sumYY = 0.0;
        int matchedSamples = 0;
        int totalSamples = 0;

        float prevPxX = smoothCx * w;
        float prevPxY = ((smoothTop + smoothBottom) * 0.5f) * h;
        float maxRadius = (float) Math.hypot(searchPadX * w + boxW * w * 0.5f, searchPadY * h + boxH * h * 0.5f);

        for (int y = sy0; y <= sy1; y += step) {
            int row = y * w;
            for (int x = sx0; x <= sx1; x += step) {
                totalSamples++;
                Color.colorToHSV(pixels[row + x], hsvTmp);
                float hue = hsvTmp[0];
                float sat = hsvTmp[1];
                float val = hsvTmp[2];

                if (Math.abs(val - targetMeanVal) > 0.42f) continue;
                if (Math.abs(sat - targetMeanSat) > 0.45f) continue;

                int bin = Math.min(HUE_BINS - 1, Math.max(0, (int) (hue / (360f / HUE_BINS))));
                float p = targetHueHist[bin];
                if (p < 0.07f) continue;

                float distNorm = (float) Math.hypot(x - prevPxX, y - prevPxY) / Math.max(1f, maxRadius);
                float spatialWeight = 1.0f - 0.45f * Math.min(1f, distNorm);
                double weight = p * spatialWeight;

                sumW += weight;
                sumX += x * weight;
                sumY += y * weight;
                sumXX += x * x * weight;
                sumYY += y * y * weight;
                matchedSamples++;
            }
        }

        if (matchedSamples < 10 || sumW < 0.45) {
            return null;
        }

        float matchRatio = (float) matchedSamples / Math.max(1, totalSamples);
        if (matchRatio < 0.03f || matchRatio > 0.88f) {
            // Muy poco match (perdido) o toda la escena es del mismo color (falso positivo)
            return null;
        }

        float cx = (float) (sumX / sumW) / w;
        float cy = (float) (sumY / sumW) / h;

        // Estimación suave de tamaño a partir de la dispersión de los píxeles coincidentes
        double varX = Math.max(0.0, (sumXX / sumW) - Math.pow(cx * w, 2));
        double varY = Math.max(0.0, (sumYY / sumW) - Math.pow(cy * h, 2));
        float estW = clampFloat((float) (Math.sqrt(varX) * 3.1 / w), boxW * 0.78f, boxW * 1.22f);
        float estH = clampFloat((float) (Math.sqrt(varY) * 3.1 / h), boxH * 0.78f, boxH * 1.22f);

        float newW = boxW * 0.75f + estW * 0.25f;
        float newH = boxH * 0.75f + estH * 0.25f;

        DetectedBox box = new DetectedBox();
        box.classEn = (lockedClassEn != null) ? lockedClassEn : VISUAL_ONLY_CLASS;
        TrackableClassSpec spec = SPEC_BY_EN.get(box.classEn);
        box.labelEs = (spec != null) ? spec.labelEs : "OBJETO VISUAL";
        box.confidence = clampFloat(0.55f + matchRatio * 0.8f, 0.55f, 0.92f);
        box.left = clamp01(cx - newW * 0.5f);
        box.top = clamp01(cy - newH * 0.5f);
        box.right = clamp01(cx + newW * 0.5f);
        box.bottom = clamp01(cy + newH * 0.5f);
        box.isPrimaryTarget = true;
        box.fromZoomPass = false;
        return box;
    }

    private boolean containsDetectionOfClass(String classEn) {
        for (DetectedBox b : lastDetections) {
            if (classEn.equals(b.classEn)) return true;
        }
        return false;
    }

    private DetectedBox selectBestTarget(long nowMs) {
        if (lastDetections.isEmpty()) return null;

        if (hasSmoothedState && lockedClassEn != null && !VISUAL_ONLY_CLASS.equals(lockedClassEn)) {
            boolean reacquiring = (nowMs - lastSeenMs) > LOST_MEMORY_MS;
            DetectedBox bestLocked = null;
            float bestScore = -1f;

            for (DetectedBox cand : lastDetections) {
                if (!lockedClassEn.equals(cand.classEn)) continue;
                float distToPrev = (float) Math.hypot(cand.centerX() - smoothCx, cand.centerY() - smoothAimY);
                if (!reacquiring && distToPrev > 0.42f) continue;

                float score = cand.confidence / (1.0f + (reacquiring ? 0.6f : 2.0f) * distToPrev);
                if (score > bestScore) {
                    bestScore = score;
                    bestLocked = cand;
                }
            }
            if (bestLocked != null) return bestLocked;
            if ((nowMs - lastSeenMs) <= SEARCH_MAX_MS) return null;
        }

        DetectedBox bestInitial = null;
        float bestScore = -1f;
        for (DetectedBox cand : lastDetections) {
            TrackableClassSpec spec = SPEC_BY_EN.get(cand.classEn);
            if (spec == null || VISUAL_ONLY_CLASS.equals(spec.classEn)) continue;
            if (cand.confidence < spec.minConfInitial) continue;

            float distCenter = (float) Math.hypot(cand.centerX() - 0.5f, cand.centerY() - 0.5f);
            float priority = (!spec.isPerson && distCenter < 0.34f) ? 1.24f : 1.00f;
            float score = (cand.confidence * priority) / (1.0f + 0.85f * distCenter);
            if (score > bestScore) {
                bestScore = score;
                bestInitial = cand;
            }
        }
        return bestInitial;
    }

    private static float computeAimY(DetectedBox box, TrackableClassSpec spec) {
        return box.top + spec.aimYFactor * (box.bottom - box.top);
    }

    private static float computeApparentSize(DetectedBox box, TrackableClassSpec spec) {
        float w = Math.max(0.02f, box.right - box.left);
        float h = Math.max(0.04f, box.bottom - box.top);
        float linear = (float) Math.sqrt(w * h);
        if (spec.isPerson) {
            return (0.50f * h) + (0.50f * linear);
        }
        return (0.60f * h) + (0.40f * linear);
    }

    public synchronized void close() {
        initialized = false;
        if (objectDetector != null) {
            try { objectDetector.close(); } catch (Throwable ignored) {}
            objectDetector = null;
        }
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static float clampFloat(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
