package com.acid.browser;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Unobstructed Ambient Edge Glow HUD Overlay above the WebView / GeckoView viewport.
 *
 * <p>Design guarantees:
 * <ul>
 *   <li>Zero screen dimming and zero centered cards — 100% hollow, transparent center;</li>
 *   <li>100% touch pass-through ({@link #onTouchEvent} always returns {@code false});</li>
 *   <li>Aurora edge glow (rotating {@link SweepGradient} hairline + four mitered inward-feathered
 *       edge gradients) shared across built-in {@link #MODE_AGENT} and external MCP actions;</li>
 *   <li>Foreground vs background intensity differentiation (full vivid glow when AI drives the
 *       visible foreground tab; softer 0.55x edge glow when MCP drives background containers);</li>
 *   <li>Smooth fade-in, 1800ms afterglow linger + 350ms alpha fade-out after MCP completion,
 *       dropping to 0 FPS / 0 CPU when idle.</li>
 * </ul>
 */
public class AgentOverlayView extends View implements WindowPixelCopyCapturer.ConditionalVisualOverlay {

    public static final int MODE_HUMAN = 0;
    public static final int MODE_AGENT = 1;
    public static final int MODE_TAKEOVER_REQUESTED = 2;

    public static final int GLOW_NONE = 0;
    public static final int GLOW_AI_FOREGROUND = 1;
    public static final int GLOW_AI_BACKGROUND = 2;
    public static final int GLOW_TAKEOVER = 3;

    public static final long FADE_IN_DURATION_MS = 220L;
    public static final long LINGER_DURATION_MS = 1800L;
    public static final long FADE_OUT_DURATION_MS = 350L;
    public static final float BACKGROUND_ALPHA_MULTIPLIER = 0.55f;

    // Aurora palette: Cyan -> Indigo -> Violet -> Magenta -> Teal -> Cyan
    private static final int[] AURORA_COLORS = new int[] {
        0xFF38BDF8,
        0xFF6366F1,
        0xFFA855F7,
        0xFFEC4899,
        0xFF2DD4BF,
        0xFF38BDF8
    };
    private static final float[] AURORA_POSITIONS = new float[] {
        0.00f, 0.20f, 0.42f, 0.65f, 0.84f, 1.00f
    };

    // Warm Amber takeover palette
    private static final int[] TAKEOVER_COLORS = new int[] {
        0xFFF59E0B,
        0xFFFB923C,
        0xFFFBBF24,
        0xFFF59E0B
    };
    private static final float[] TAKEOVER_POSITIONS = new float[] {
        0.00f, 0.33f, 0.67f, 1.00f
    };

    private static final int NEUTRAL_SLATE_MUTED = 0xFF94A3B8;

    /**
     * Resolves the desired ambient glow mode from current Agent &amp; external MCP states.
     */
    public static int resolveDesiredGlowMode(
        int controlMode,
        boolean isOverviewShowing,
        boolean isCurrentTabDriven,
        boolean externalAiActive,
        boolean externalAiOnForegroundTab
    ) {
        if (isOverviewShowing) {
            return GLOW_NONE;
        }
        if (controlMode == MODE_TAKEOVER_REQUESTED) {
            return GLOW_TAKEOVER;
        }
        if (controlMode == MODE_AGENT && isCurrentTabDriven) {
            return GLOW_AI_FOREGROUND;
        }
        if (externalAiActive) {
            return externalAiOnForegroundTab ? GLOW_AI_FOREGROUND : GLOW_AI_BACKGROUND;
        }
        return GLOW_NONE;
    }

    /**
     * Pure deterministic alpha curve for ambient glow fade-in, afterglow linger, and fade-out.
     */
    public static float computeGlowAlpha(
        boolean isActive,
        long elapsedFadeInMs,
        long elapsedSinceReleaseMs,
        long lingerMs,
        long fadeOutMs,
        float releaseBaseAlpha
    ) {
        if (isActive) {
            if (FADE_IN_DURATION_MS <= 0L) return 1.0f;
            return Math.max(0f, Math.min(1f, elapsedFadeInMs / (float) FADE_IN_DURATION_MS));
        }
        if (releaseBaseAlpha <= 0.001f) {
            return 0f;
        }
        long safeLinger = Math.max(0L, lingerMs);
        long safeFadeOut = Math.max(1L, fadeOutMs);
        if (elapsedSinceReleaseMs < safeLinger) {
            return releaseBaseAlpha;
        }
        long fadeElapsed = elapsedSinceReleaseMs - safeLinger;
        if (fadeElapsed >= safeFadeOut) {
            return 0f;
        }
        float remaining = 1.0f - (fadeElapsed / (float) safeFadeOut);
        return Math.max(0f, Math.min(1f, releaseBaseAlpha * remaining));
    }

    /**
     * Backward-compatible overload reporting whether this overlay currently paints visible pixels.
     */
    public static boolean shouldDrawHudOverlay(
        int controlMode,
        boolean isOverviewShowing,
        boolean isCurrentTabDriven,
        boolean dismissedTip,
        boolean delegateAgentBorderToChromeOverlay,
        boolean hasActivePulses
    ) {
        return shouldDrawHudOverlay(
            controlMode,
            isOverviewShowing,
            isCurrentTabDriven,
            false,
            false,
            0f,
            hasActivePulses
        );
    }

    /**
     * Pure decision helper matching {@link #onDraw} to report whether this always-attached HUD
     * currently paints any visible pixels (ambient edge glow, lingering fade-out, or touch pulse).
     */
    public static boolean shouldDrawHudOverlay(
        int controlMode,
        boolean isOverviewShowing,
        boolean isCurrentTabDriven,
        boolean externalAiActive,
        boolean externalAiOnForegroundTab,
        float currentGlowAlpha,
        boolean hasActivePulses
    ) {
        if (isOverviewShowing) {
            return false;
        }
        int desired = resolveDesiredGlowMode(
            controlMode,
            false,
            isCurrentTabDriven,
            externalAiActive,
            externalAiOnForegroundTab
        );
        if (desired != GLOW_NONE || currentGlowAlpha > 0.001f) {
            return true;
        }
        return hasActivePulses;
    }

    /**
     * Samples the smoothly interpolated color along the rotating aurora (or warm amber) wheel.
     */
    public static int sampleAuroraColor(float angleDeg, boolean warmTakeover) {
        float norm = (angleDeg % 360f + 360f) % 360f / 360f;
        int[] colors = warmTakeover ? TAKEOVER_COLORS : AURORA_COLORS;
        float[] pos = warmTakeover ? TAKEOVER_POSITIONS : AURORA_POSITIONS;
        for (int i = 0; i < pos.length - 1; i++) {
            if (norm >= pos[i] && norm <= pos[i + 1]) {
                float span = Math.max(0.0001f, pos[i + 1] - pos[i]);
                float t = (norm - pos[i]) / span;
                return lerpColor(colors[i], colors[i + 1], t);
            }
        }
        return colors[0];
    }

    private static int lerpColor(int c0, int c1, float t) {
        float clamped = Math.max(0f, Math.min(1f, t));
        int a = Math.round(((c0 >>> 24) & 0xFF) + (((c1 >>> 24) & 0xFF) - ((c0 >>> 24) & 0xFF)) * clamped);
        int r = Math.round(((c0 >> 16) & 0xFF) + (((c1 >> 16) & 0xFF) - ((c0 >> 16) & 0xFF)) * clamped);
        int g = Math.round(((c0 >> 8) & 0xFF) + (((c1 >> 8) & 0xFF) - ((c0 >> 8) & 0xFF)) * clamped);
        int b = Math.round((c0 & 0xFF) + ((c1 & 0xFF) - (c0 & 0xFF)) * clamped);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int withAlpha(int rgbColor, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        return (a << 24) | (rgbColor & 0x00FFFFFF);
    }

    public interface TabStateProvider {
        boolean isAgentDrivingCurrentTab();
        boolean isOverviewShowing();
    }

    private int mControlMode = MODE_HUMAN;
    private TabStateProvider mTabStateProvider = null;
    @SuppressWarnings("unused")
    private boolean mDelegateAgentBorderToChromeOverlay = false;

    private boolean mExternalAiActive = false;
    private boolean mExternalAiForeground = false;

    // Glow state machine
    private boolean mWasActive = false;
    private boolean mReleasing = false;
    private boolean mLastActiveUsedLinger = false;
    private int mRenderedGlowMode = GLOW_NONE;
    private long mFadeInStartMs = 0L;
    private long mReleaseStartMs = 0L;
    private long mReleaseLingerMs = 0L;
    private float mReleaseBaseAlpha = 0f;
    private float mCurrentAlpha = 0f;
    private float mForegroundWeight = 1.0f;
    private long mLastFrameMs = 0L;

    // Pre-allocated drawing objects (zero per-frame allocations)
    private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mEdgeGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPulsePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mBorderRect = new RectF();
    private final Path mEdgePath = new Path();
    private final Matrix mSweepMatrix = new Matrix();
    private final float[] mEdgeStops = new float[] { 0.0f, 0.36f, 1.0f };
    private final int[] mEdgeColors = new int[3];

    private SweepGradient mAuroraSweep = null;
    private SweepGradient mTakeoverSweep = null;
    private int mSweepWidth = 0;
    private int mSweepHeight = 0;

    private static class ClickPulse {
        float x;
        float y;
        long startTime;
        static final long DURATION_MS = 650L;
    }

    private final List<ClickPulse> mPulses = new ArrayList<ClickPulse>();

    public AgentOverlayView(Context context) {
        super(context);
        setWillNotDraw(false);
        mBorderPaint.setStyle(Paint.Style.STROKE);
        mBorderPaint.setStrokeCap(Paint.Cap.ROUND);
        mBorderPaint.setStrokeJoin(Paint.Join.ROUND);

        mEdgeGlowPaint.setStyle(Paint.Style.FILL);
        mPulsePaint.setStyle(Paint.Style.STROKE);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setControlMode(int mode) {
        if (mControlMode != mode) {
            mControlMode = mode;
            syncGlowTransitions(SystemClock.uptimeMillis());
            postInvalidateOnAnimation();
        }
    }

    public void setExternalAiActivity(final boolean active, final boolean onForegroundTab) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyExternalAiActivityOnMain(active, onForegroundTab);
        } else {
            post(new Runnable() {
                @Override
                public void run() {
                    applyExternalAiActivityOnMain(active, onForegroundTab);
                }
            });
        }
    }

    private void applyExternalAiActivityOnMain(boolean active, boolean onForegroundTab) {
        boolean changed = (mExternalAiActive != active) || (mExternalAiForeground != onForegroundTab);
        mExternalAiActive = active;
        mExternalAiForeground = onForegroundTab;
        if (changed) {
            syncGlowTransitions(SystemClock.uptimeMillis());
            postInvalidateOnAnimation();
        }
    }

    public boolean isExternalAiActive() {
        return mExternalAiActive;
    }

    public boolean isExternalAiForeground() {
        return mExternalAiForeground;
    }

    public float getCurrentGlowAlpha() {
        return mCurrentAlpha;
    }

    public void setTabStateProvider(TabStateProvider provider) {
        mTabStateProvider = provider;
        syncGlowTransitions(SystemClock.uptimeMillis());
        postInvalidateOnAnimation();
    }

    /**
     * Kept for API compatibility; Ambient Edge Glow always renders cleanly on the viewport container.
     */
    public void setDelegateAgentBorderToChromeOverlay(boolean delegate) {
        mDelegateAgentBorderToChromeOverlay = delegate;
    }

    public int getControlMode() {
        return mControlMode;
    }

    @Override
    public boolean hasVisibleVisualContent() {
        boolean isCurrentTabDriven = (mTabStateProvider == null || mTabStateProvider.isAgentDrivingCurrentTab());
        boolean isOverviewShowing = (mTabStateProvider != null && mTabStateProvider.isOverviewShowing());
        long now = SystemClock.uptimeMillis();
        boolean hasActivePulses = false;
        for (int i = 0; i < mPulses.size(); i++) {
            ClickPulse p = mPulses.get(i);
            if (p != null && (now - p.startTime) <= ClickPulse.DURATION_MS) {
                hasActivePulses = true;
                break;
            }
        }
        return shouldDrawHudOverlay(
            mControlMode,
            isOverviewShowing,
            isCurrentTabDriven,
            mExternalAiActive,
            mExternalAiForeground,
            mCurrentAlpha,
            hasActivePulses
        );
    }

    public void showClickPulse(final float x, final float y, final String label) {
        showClickPulse(x, y, label, true);
    }

    public void showClickPulse(final float x, final float y, final String label, final boolean isForegroundTab) {
        if (!isForegroundTab) return;
        Runnable addTask = new Runnable() {
            @Override
            public void run() {
                if (mTabStateProvider != null && mTabStateProvider.isOverviewShowing()) {
                    return;
                }
                ClickPulse p = new ClickPulse();
                p.x = x;
                p.y = y;
                p.startTime = SystemClock.uptimeMillis();
                mPulses.add(p);
                postInvalidateOnAnimation();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            addTask.run();
        } else {
            post(addTask);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        // Always 100% touch-transparent so users can freely scroll, zoom, tap, or watch video.
        return false;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0 && (w != mSweepWidth || h != mSweepHeight)) {
            mSweepWidth = w;
            mSweepHeight = h;
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            mAuroraSweep = new SweepGradient(cx, cy, AURORA_COLORS, AURORA_POSITIONS);
            mTakeoverSweep = new SweepGradient(cx, cy, TAKEOVER_COLORS, TAKEOVER_POSITIONS);
        }
    }

    private void syncGlowTransitions(long now) {
        boolean isCurrentTabDriven = (mTabStateProvider == null || mTabStateProvider.isAgentDrivingCurrentTab());
        boolean isOverviewShowing = (mTabStateProvider != null && mTabStateProvider.isOverviewShowing());
        if (isOverviewShowing) {
            mWasActive = false;
            mReleasing = false;
            mCurrentAlpha = 0f;
            mRenderedGlowMode = GLOW_NONE;
            mLastFrameMs = now;
            return;
        }

        int desiredMode = resolveDesiredGlowMode(
            mControlMode,
            false,
            isCurrentTabDriven,
            mExternalAiActive,
            mExternalAiForeground
        );

        if (desiredMode != GLOW_NONE) {
            if (!mWasActive) {
                mFadeInStartMs = now - Math.round(mCurrentAlpha * FADE_IN_DURATION_MS);
                mWasActive = true;
                mReleasing = false;
            }
            mRenderedGlowMode = desiredMode;
            mLastActiveUsedLinger = mExternalAiActive && (desiredMode == GLOW_AI_FOREGROUND || desiredMode == GLOW_AI_BACKGROUND);
            mCurrentAlpha = computeGlowAlpha(true, now - mFadeInStartMs, 0L, 0L, FADE_OUT_DURATION_MS, 0f);
        } else {
            if (mWasActive) {
                mWasActive = false;
                if (mCurrentAlpha > 0.001f || mLastActiveUsedLinger) {
                    mReleasing = true;
                    mReleaseStartMs = now;
                    mReleaseLingerMs = mLastActiveUsedLinger ? LINGER_DURATION_MS : 0L;
                    // For external MCP quick calls (<220ms), allow smooth bloom to 1.0 during linger
                    mReleaseBaseAlpha = mLastActiveUsedLinger ? 1.0f : mCurrentAlpha;
                } else {
                    mReleasing = false;
                    mCurrentAlpha = 0f;
                    mRenderedGlowMode = GLOW_NONE;
                }
            }
            if (mReleasing) {
                long elapsedRelease = now - mReleaseStartMs;
                if (mReleaseLingerMs > 0L && elapsedRelease < mReleaseLingerMs) {
                    mCurrentAlpha = computeGlowAlpha(true, now - mFadeInStartMs, 0L, 0L, FADE_OUT_DURATION_MS, 0f);
                } else {
                    mCurrentAlpha = computeGlowAlpha(
                        false,
                        0L,
                        elapsedRelease,
                        mReleaseLingerMs,
                        FADE_OUT_DURATION_MS,
                        mReleaseBaseAlpha
                    );
                }
                if (mCurrentAlpha <= 0.001f && elapsedRelease >= mReleaseLingerMs) {
                    mCurrentAlpha = 0f;
                    mReleasing = false;
                    mRenderedGlowMode = GLOW_NONE;
                }
            } else {
                mCurrentAlpha = 0f;
                mRenderedGlowMode = GLOW_NONE;
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        long now = SystemClock.uptimeMillis();
        syncGlowTransitions(now);

        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            mLastFrameMs = now;
            return;
        }

        boolean isOverviewShowing = (mTabStateProvider != null && mTabStateProvider.isOverviewShowing());
        if (isOverviewShowing) {
            mLastFrameMs = now;
            return;
        }

        boolean needsMoreFrames = false;

        // Smoothly interpolate foreground vs background weight
        float targetFgWeight = (mRenderedGlowMode == GLOW_AI_BACKGROUND) ? 0.0f : 1.0f;
        if (mLastFrameMs > 0L && now > mLastFrameMs) {
            float dt = Math.min(80f, (float) (now - mLastFrameMs));
            float step = dt / 240f;
            if (mForegroundWeight < targetFgWeight) {
                mForegroundWeight = Math.min(targetFgWeight, mForegroundWeight + step);
            } else if (mForegroundWeight > targetFgWeight) {
                mForegroundWeight = Math.max(targetFgWeight, mForegroundWeight - step);
            }
        } else {
            mForegroundWeight = targetFgWeight;
        }
        mLastFrameMs = now;

        if (mCurrentAlpha > 0.001f && mRenderedGlowMode != GLOW_NONE) {
            needsMoreFrames = true;
            boolean warmTakeover = (mRenderedGlowMode == GLOW_TAKEOVER);

            float intensityScale = BACKGROUND_ALPHA_MULTIPLIER + (1.0f - BACKGROUND_ALPHA_MULTIPLIER) * mForegroundWeight;
            if (warmTakeover) {
                intensityScale = 1.0f;
            }
            float featherDp = warmTakeover ? 16.0f : (12.0f + 6.0f * mForegroundWeight);
            float strokeDp = warmTakeover ? 2.4f : (1.8f + 0.7f * mForegroundWeight);

            double breathePhase = (now % 2400L) / 2400.0 * Math.PI * 2.0;
            float breathe = (float) (0.78 + 0.22 * (0.5 + 0.5 * Math.sin(breathePhase)));
            float masterAlpha = Math.max(0f, Math.min(1f, mCurrentAlpha * intensityScale * breathe));

            float sweepAngle = (now % 4200L) / 4200.0f * 360.0f;
            float saturationMix = warmTakeover ? 1.0f : (0.68f + 0.32f * mForegroundWeight);

            // 1. Four mitered inward-feathered edge glow bands (100% hollow center)
            float featherPx = Math.min(dp(featherDp), Math.min(w, h) * 0.22f);
            if (featherPx > 1f) {
                int maxEdgeAlpha = Math.round(92f * masterAlpha); // ~0.36 peak edge alpha -> 0.0 inward
                int midEdgeAlpha = Math.round(32f * masterAlpha);
                drawFeatheredEdgeTrapezoids(canvas, w, h, featherPx, sweepAngle, warmTakeover, saturationMix, maxEdgeAlpha, midEdgeAlpha);
            }

            // 2. Rotating SweepGradient hairline perimeter stroke along viewport inner edge
            SweepGradient sweep = warmTakeover ? mTakeoverSweep : mAuroraSweep;
            if (sweep != null) {
                mSweepMatrix.setRotate(sweepAngle, w * 0.5f, h * 0.5f);
                sweep.setLocalMatrix(mSweepMatrix);
                mBorderPaint.setShader(sweep);
            } else {
                mBorderPaint.setShader(null);
                mBorderPaint.setColor(sampleAuroraColor(sweepAngle, warmTakeover));
            }
            float strokePx = dp(strokeDp);
            mBorderPaint.setStrokeWidth(strokePx);
            mBorderPaint.setAlpha(Math.min(255, Math.max(0, Math.round(225f * masterAlpha))));
            float half = strokePx * 0.5f;
            mBorderRect.set(half, half, w - half, h - half);
            float cornerPx = dp(2.0f);
            canvas.drawRoundRect(mBorderRect, cornerPx, cornerPx, mBorderPaint);
        }

        // 3. Lightweight foreground-only click ripples (zero heavy cards or pills)
        Iterator<ClickPulse> it = mPulses.iterator();
        while (it.hasNext()) {
            ClickPulse p = it.next();
            long elapsed = now - p.startTime;
            if (elapsed > ClickPulse.DURATION_MS) {
                it.remove();
                continue;
            }
            needsMoreFrames = true;
            float progress = elapsed / (float) ClickPulse.DURATION_MS;
            float easeOut = 1f - (1f - progress) * (1f - progress);
            int alpha = Math.round(215f * (1f - progress));

            float outerRadius = dp(6f) + dp(26f) * easeOut;
            mPulsePaint.setStyle(Paint.Style.STROKE);
            mPulsePaint.setStrokeWidth(dp(2.0f));
            mPulsePaint.setColor(withAlpha(0x38BDF8, alpha));
            canvas.drawCircle(p.x, p.y, outerRadius, mPulsePaint);

            mPulsePaint.setStyle(Paint.Style.FILL);
            mPulsePaint.setColor(withAlpha(0xA855F7, Math.round(alpha * 0.85f)));
            canvas.drawCircle(p.x, p.y, dp(3.5f) * (1f - progress * 0.4f), mPulsePaint);
        }

        if (needsMoreFrames) {
            postInvalidateOnAnimation();
        }
    }

    private void drawFeatheredEdgeTrapezoids(
        Canvas canvas,
        int w,
        int h,
        float f,
        float sweepAngle,
        boolean warmTakeover,
        float saturationMix,
        int peakAlpha,
        int midAlpha
    ) {
        if (peakAlpha <= 0) return;

        // Top edge (270 deg in SweepGradient coordinates)
        drawSingleEdgeTrapezoid(
            canvas,
            0f, 0f, w, 0f, w - f, f, f, f,
            0f, 0f, 0f, f,
            270f - sweepAngle, warmTakeover, saturationMix, peakAlpha, midAlpha
        );
        // Right edge (0 deg)
        drawSingleEdgeTrapezoid(
            canvas,
            w, 0f, w, h, w - f, h - f, w - f, f,
            w, 0f, w - f, 0f,
            0f - sweepAngle, warmTakeover, saturationMix, peakAlpha, midAlpha
        );
        // Bottom edge (90 deg)
        drawSingleEdgeTrapezoid(
            canvas,
            w, h, 0f, h, f, h - f, w - f, h - f,
            0f, h, 0f, h - f,
            90f - sweepAngle, warmTakeover, saturationMix, peakAlpha, midAlpha
        );
        // Left edge (180 deg)
        drawSingleEdgeTrapezoid(
            canvas,
            0f, h, 0f, 0f, f, f, f, h - f,
            0f, 0f, f, 0f,
            180f - sweepAngle, warmTakeover, saturationMix, peakAlpha, midAlpha
        );
    }

    private void drawSingleEdgeTrapezoid(
        Canvas canvas,
        float x0, float y0,
        float x1, float y1,
        float x2, float y2,
        float x3, float y3,
        float gx0, float gy0,
        float gx1, float gy1,
        float colorAngleDeg,
        boolean warmTakeover,
        float saturationMix,
        int peakAlpha,
        int midAlpha
    ) {
        int rawRgb = sampleAuroraColor(colorAngleDeg, warmTakeover);
        int rgb = (saturationMix < 0.999f) ? lerpColor(NEUTRAL_SLATE_MUTED, rawRgb, saturationMix) : rawRgb;
        mEdgeColors[0] = withAlpha(rgb, peakAlpha);
        mEdgeColors[1] = withAlpha(rgb, midAlpha);
        mEdgeColors[2] = withAlpha(rgb, 0);

        mEdgeGlowPaint.setShader(new LinearGradient(
            gx0, gy0, gx1, gy1,
            mEdgeColors, mEdgeStops,
            Shader.TileMode.CLAMP
        ));
        mEdgePath.reset();
        mEdgePath.moveTo(x0, y0);
        mEdgePath.lineTo(x1, y1);
        mEdgePath.lineTo(x2, y2);
        mEdgePath.lineTo(x3, y3);
        mEdgePath.close();
        canvas.drawPath(mEdgePath, mEdgeGlowPaint);
    }
}
