package com.odialer.lockvideocover;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hardware-accelerated 60FPS OpenGL ES 2.0 Live Wallpaper Renderer.
 * Rewritten with:
 * - Generation-validated track state & MediaPlayer serial guards (no stale callbacks)
 * - Off-GL-thread artwork blur/feathering so OpenGL never stalls during track skips
 * - Deduplicated render loop scheduling (zero stacked timers)
 * - Seamless crossfades between Idle Wallpaper <-> Album Art Cover <-> Canvas Video
 */
public class GLVideoWallpaperRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "GLVideoWallpaper";

    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform mat4 uSTMatrix;\n" +
            "void main() {\n" +
            "  gl_Position = aPosition;\n" +
            "  vTexCoord = (uSTMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "uniform float uAlpha;\n" +
            "uniform vec2 uRippleCenter;\n" +
            "uniform float uRippleRadius;\n" +
            "uniform vec2 uResolution;\n" +
            "uniform int uUseRipple;\n" +
            "uniform int uTopGradientEnabled;\n" +
            "uniform float uTopGradStart;\n" +
            "uniform float uTopGradEnd;\n" +
            "void main() {\n" +
            "  vec2 normCoord = gl_FragCoord.xy / uResolution.xy;\n" +
            "  vec2 diff = normCoord - uRippleCenter;\n" +
            "  diff.y *= (uResolution.y / uResolution.x);\n" +
            "  float dist = length(diff);\n" +
            "  vec2 coord = vTexCoord;\n" +
            "  float light = 0.0;\n" +
            "  if (uUseRipple == 1) {\n" +
            "    vec2 waveDir = (dist > 0.001) ? (diff / dist) : vec2(0.0, 1.0);\n" +
            "    float waveDist = dist - uRippleRadius;\n" +
            "    float waveZone = 1.0 - smoothstep(0.0, 0.22, abs(waveDist));\n" +
            "    float refraction = sin(waveDist * 32.0) * waveZone * 0.016;\n" +
            "    coord = clamp(vTexCoord + waveDir * refraction, 0.001, 0.999);\n" +
            "    float crest = exp(-waveDist * waveDist * 280.0);\n" +
            "    float softGlow = exp(-waveDist * waveDist * 35.0) * 0.14;\n" +
            "    light = crest * 0.40 + softGlow;\n" +
            "  }\n" +
            "  vec4 color = texture2D(sTexture, coord);\n" +
            "  color.rgb += vec3(light);\n" +
            "  float topAlpha = 1.0;\n" +
            "  if (uTopGradientEnabled == 1) {\n" +
            "    topAlpha = 1.0 - smoothstep(uTopGradStart, uTopGradEnd, normCoord.y);\n" +
            "  }\n" +
            "  if (uUseRipple == 1) {\n" +
            "    float feather = 0.18;\n" +
            "    float radialAlpha = 1.0 - smoothstep(uRippleRadius - feather, uRippleRadius + feather, dist);\n" +
            "    gl_FragColor = vec4(color.rgb, color.a * uAlpha * radialAlpha * topAlpha);\n" +
            "  } else {\n" +
            "    gl_FragColor = vec4(color.rgb, color.a * uAlpha * topAlpha);\n" +
            "  }\n" +
            "}\n";

    private static final String FRAGMENT_SHADER_2D =
            "precision mediump float;\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform sampler2D sTexture;\n" +
            "uniform float uAlpha;\n" +
            "uniform vec2 uRippleCenter;\n" +
            "uniform float uRippleRadius;\n" +
            "uniform vec2 uResolution;\n" +
            "uniform int uUseRipple;\n" +
            "uniform int uTopGradientEnabled;\n" +
            "uniform float uTopGradStart;\n" +
            "uniform float uTopGradEnd;\n" +
            "void main() {\n" +
            "  vec2 normCoord = gl_FragCoord.xy / uResolution.xy;\n" +
            "  vec2 diff = normCoord - uRippleCenter;\n" +
            "  diff.y *= (uResolution.y / uResolution.x);\n" +
            "  float dist = length(diff);\n" +
            "  vec2 coord = vTexCoord;\n" +
            "  float light = 0.0;\n" +
            "  if (uUseRipple == 1) {\n" +
            "    vec2 waveDir = (dist > 0.001) ? (diff / dist) : vec2(0.0, 1.0);\n" +
            "    float waveDist = dist - uRippleRadius;\n" +
            "    float waveZone = 1.0 - smoothstep(0.0, 0.22, abs(waveDist));\n" +
            "    float refraction = sin(waveDist * 32.0) * waveZone * 0.016;\n" +
            "    coord = clamp(vTexCoord + waveDir * refraction, 0.001, 0.999);\n" +
            "    float crest = exp(-waveDist * waveDist * 280.0);\n" +
            "    float softGlow = exp(-waveDist * waveDist * 35.0) * 0.14;\n" +
            "    light = crest * 0.40 + softGlow;\n" +
            "  }\n" +
            "  vec4 color = texture2D(sTexture, coord);\n" +
            "  color.rgb += vec3(light);\n" +
            "  float topAlpha = 1.0;\n" +
            "  if (uTopGradientEnabled == 1) {\n" +
            "    topAlpha = 1.0 - smoothstep(uTopGradStart, uTopGradEnd, normCoord.y);\n" +
            "  }\n" +
            "  if (uUseRipple == 1) {\n" +
            "    float feather = 0.18;\n" +
            "    float radialAlpha = 1.0 - smoothstep(uRippleRadius - feather, uRippleRadius + feather, dist);\n" +
            "    gl_FragColor = vec4(color.rgb, color.a * uAlpha * radialAlpha * topAlpha);\n" +
            "  } else {\n" +
            "    gl_FragColor = vec4(color.rgb, color.a * uAlpha * topAlpha);\n" +
            "  }\n" +
            "}\n";

    private final Context mContext;
    private final HandlerThread mGLThread;
    private final Handler mGLHandler;
    private final ExecutorService mArtFormatExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean mDestroyed = false;

    private EGLDisplay mEGLDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext mEGLContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface mEGLSurface = EGL14.EGL_NO_SURFACE;

    private int mProgramOES = 0;
    private int mProgram2D = 0;
    private int mVideoTexId = 0;
    private int mWallpaperTexId = 0;
    private int mAlbumArtTexId = 0;
    private int mQualityTexId = 0;
    private int mPrevArtTexId = 0;

    // Track & async guards
    private volatile int mLatestRequestedGen = 0;
    private int mActiveGeneration = 0;
    private int mArtFormatRequestId = 0;
    private int mPlayerSerial = 0;

    // Smooth Canvas Video Dissolve over Static Artwork / Wallpaper (420ms ease-out)
    private static final long VIDEO_FADE_DURATION_MS = 420;
    private long mVideoFadeStartTime = 0;
    private boolean mIsVideoFadingIn = false;
    private float mVideoAlpha = 0.0f;

    // Smooth Track-to-Track Album Art Crossfade (320ms ease-out)
    private static final long ART_CROSSFADE_DURATION_MS = 320;
    private long mArtCrossfadeStartTime = 0;
    private boolean mIsArtCrossfading = false;
    private float mArtAlpha = 1.0f;

    private Bitmap mQualityBitmap = null;
    private Canvas mQualityCanvas = null;
    private String mLastQualityText = null;
    private long mLastCardDrawTime = 0;
    private boolean mNeedRedrawQuality = false;

    private SurfaceTexture mSurfaceTexture;
    private Surface mVideoInputSurface;
    private MediaPlayer mMediaPlayer;
    private FileInputStream mCurrentFis;

    private int mWidth = 1080;
    private int mHeight = 1920;
    private int mVideoWidth = 0;
    private int mVideoHeight = 0;

    private boolean mIsMediaPlaying = false;
    private boolean mIsVisible = false;
    private boolean mHasNewVideoFrame = false;
    private boolean mVideoIsReady = false;
    private boolean mCurrentPlayerIsIdle = false;

    private String mActiveCanvasVideoPath = null;
    private String mEffectiveIdleVideoPath = null;
    private String mCurrentlyPlayingVideoPath = null;
    private Bitmap mIdleBitmap = null;
    private Bitmap mAlbumArtBitmap = null;
    private Bitmap mRawAlbumArtBitmap = null;
    private boolean mIsDisplayingAlbumArt = false;

    private boolean mIdleVideoHasCompleted = false;

    // Transition State: ColorOS Radial Ripple Shader Animation
    private static final long TRANSITION_DURATION_MS = 460;
    private long mTransitionStartTime = 0;
    private boolean mIsTransitioning = false;
    private boolean mTransitionFadeIn = true;
    private float mCurrentAlpha = 0.0f;
    private float mRippleRadius = 0.0f;
    private static final float BUTTON_POS_X = 0.592f;
    private static final float BUTTON_POS_Y = 0.077f;
    private static final float MAX_RIPPLE_RADIUS = 2.45f;

    private final float[] mSTMatrix = new float[16];
    private final float[] mIdentityMatrix = new float[16];

    private final FloatBuffer mQuadVertices;
    private final FloatBuffer mFullScreenQuad;
    private final FloatBuffer mQuadTexCoords;
    private final FloatBuffer m2DTexCoords;

    private final Runnable mScheduledRenderRunnable = this::renderCurrentState;

    public GLVideoWallpaperRenderer(Context context) {
        mContext = context.getApplicationContext();
        Matrix.setIdentityM(mIdentityMatrix, 0);

        float[] fullQuad = { -1.0f, -1.0f, 1.0f, -1.0f, -1.0f, 1.0f, 1.0f, 1.0f };
        mQuadVertices = ByteBuffer.allocateDirect(fullQuad.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().put(fullQuad);
        mQuadVertices.position(0);

        mFullScreenQuad = ByteBuffer.allocateDirect(fullQuad.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().put(fullQuad);
        mFullScreenQuad.position(0);

        float[] quadTexCoords = { 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f };
        mQuadTexCoords = ByteBuffer.allocateDirect(quadTexCoords.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().put(quadTexCoords);
        mQuadTexCoords.position(0);

        float[] texCoords2D = { 0.0f, 1.0f, 1.0f, 1.0f, 0.0f, 0.0f, 1.0f, 0.0f };
        m2DTexCoords = ByteBuffer.allocateDirect(texCoords2D.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().put(texCoords2D);
        m2DTexCoords.position(0);

        mEffectiveIdleVideoPath = WallpaperBackupManager.getEffectiveIdleVideoPath(mContext);

        mGLThread = new HandlerThread("GLVideoRenderThread");
        mGLThread.start();
        mGLHandler = new Handler(mGLThread.getLooper());
    }

    public void onSurfaceCreated(SurfaceHolder holder) {
        mGLHandler.post(() -> initEGL(holder));
    }

    public void onSurfaceChanged(int width, int height) {
        mGLHandler.post(() -> {
            mWidth = width;
            mHeight = height;
            GLES20.glViewport(0, 0, width, height);
            mNeedRedrawQuality = true;
            if (mRawAlbumArtBitmap != null && !mRawAlbumArtBitmap.isRecycled()) {
                if (mAlbumArtBitmap == null || mAlbumArtBitmap.getWidth() != mWidth || mAlbumArtBitmap.getHeight() != mHeight) {
                    scheduleArtworkFormatLocked(mActiveGeneration, mRawAlbumArtBitmap);
                }
            }
            renderCurrentState();
        });
    }

    public void onVisibilityChanged(boolean visible) {
        mGLHandler.post(() -> {
            mIsVisible = visible;
            Log.d(TAG, "Visibility: " + visible
                    + " | isMediaPlaying: " + mIsMediaPlaying
                    + " | topGrad: " + MediaPlaybackMonitorService.isTopGradientBlendEnabled(mContext)
                    + " | keepAwake: " + CanvasScreenTimeoutManager.isKeepScreenAwakeEnabled(mContext)
                    + " | idleBmp: " + (mIdleBitmap != null ? (mIdleBitmap.getWidth() + "x" + mIdleBitmap.getHeight()) : "null"));
            if (visible) {
                mIdleVideoHasCompleted = false;
                mNeedRedrawQuality = true;
                resumeAppropriatePlayback();
            } else {
                mGLHandler.removeCallbacks(mScheduledRenderRunnable);
                if (mMediaPlayer != null && mMediaPlayer.isPlaying()) {
                    try {
                        mMediaPlayer.pause();
                    } catch (Exception ignored) {}
                }
            }
        });
    }

    /**
     * Called immediately when track changes to a new song generation.
     * Immediately stops any previous track's Canvas video and starts displaying the new cover if present.
     */
    public void onTrackChanged(int generation, Bitmap initialAlbumArt, boolean isPlaying) {
        mLatestRequestedGen = generation;
        mGLHandler.post(() -> {
            if (mDestroyed || generation < mLatestRequestedGen) {
                return;
            }
            boolean wasShowingVideo = mVideoIsReady && !mCurrentPlayerIsIdle;
            boolean wasShowingArt = mIsDisplayingAlbumArt && mAlbumArtBitmap != null;

            mActiveGeneration = generation;
            mActiveCanvasVideoPath = null;
            mIsMediaPlaying = isPlaying;

            // Stop previous song's canvas video immediately (preserve idle video if playback is paused)
            if (!mCurrentPlayerIsIdle || isPlaying) {
                stopVideoPlayback();
            }
            mNeedRedrawQuality = true;

            // Cancel any pending fade-out to idle only if new track is actually playing
            if (isPlaying && mIsTransitioning && !mTransitionFadeIn) {
                mIsTransitioning = false;
                mTransitionFadeIn = true;
                mCurrentAlpha = (wasShowingVideo || wasShowingArt) ? 1.0f : 0.0f;
            }

            if (initialAlbumArt != null && MediaPlaybackMonitorService.isAlbumArtOnNoCanvasEnabled(mContext)) {
                if (wasShowingVideo && !wasShowingArt) {
                    clearAlbumArtReferences();
                    mIsArtCrossfading = false;
                }
                mRawAlbumArtBitmap = initialAlbumArt;
                scheduleArtworkFormatLocked(generation, initialAlbumArt);
                if (isPlaying && mAlbumArtBitmap == null) {
                    mAlbumArtBitmap = initialAlbumArt;
                    updateAlbumArtTexture(mAlbumArtBitmap);
                    mIsDisplayingAlbumArt = true;
                    if (mCurrentAlpha < 0.99f) {
                        startTransitionToMedia();
                    } else {
                        renderCurrentState();
                    }
                }
            } else {
                clearAlbumArtReferences();
                mIsDisplayingAlbumArt = false;
                mIsArtCrossfading = false;
                if (!mIsTransitioning) {
                    mCurrentAlpha = isPlaying ? 1.0f : 0.0f;
                }
                renderCurrentState();
            }
        });
    }

    /**
     * Called when a Canvas MP4 resolves for `generation`.
     */
    public void playActiveCanvasVideo(int generation, String videoPath) {
        if (generation < mLatestRequestedGen) return;
        mGLHandler.post(() -> {
            if (mDestroyed || generation != mActiveGeneration) {
                Log.d(TAG, "Discarding stale video in GL thread: gen=" + generation + " active=" + mActiveGeneration);
                return;
            }
            if (videoPath == null) {
                mActiveCanvasVideoPath = null;
                if (!mCurrentPlayerIsIdle) {
                    stopVideoPlayback();
                }
                if (mIsMediaPlaying && mAlbumArtBitmap != null && MediaPlaybackMonitorService.isAlbumArtOnNoCanvasEnabled(mContext)) {
                    mIsDisplayingAlbumArt = true;
                    updateAlbumArtTexture(mAlbumArtBitmap);
                } else {
                    mIsDisplayingAlbumArt = false;
                }
                renderCurrentState();
                return;
            }

            if (videoPath.equals(mActiveCanvasVideoPath) && mVideoIsReady && mMediaPlayer != null && !mCurrentPlayerIsIdle) {
                if (mIsMediaPlaying) {
                    try {
                        if (!mMediaPlayer.isPlaying() && mIsVisible) {
                            mMediaPlayer.start();
                        }
                    } catch (Exception ignored) {}
                    renderCurrentState();
                }
                return;
            }

            mActiveCanvasVideoPath = videoPath;
            if (!mIsMediaPlaying) {
                Log.d(TAG, "Cached canvas video for gen=" + generation + " while playback paused");
                return;
            }

            if (mIsTransitioning && !mTransitionFadeIn) {
                mIsTransitioning = false;
                mTransitionFadeIn = true;
            }

            boolean animateRipple = !mIsDisplayingAlbumArt && !mVideoIsReady && !mIsTransitioning && mCurrentAlpha < 0.99f;
            startVideoPlayback(videoPath, true, false, animateRipple);
        });
    }

    /**
     * Called when Cover artwork resolves or upgrades to higher resolution for `generation`.
     */
    public void displayAlbumArt(int generation, Bitmap albumArt) {
        if (albumArt == null || generation < mLatestRequestedGen) return;
        mGLHandler.post(() -> {
            if (mDestroyed || generation != mActiveGeneration) {
                return;
            }
            // If a Canvas video is already active or selected for this SAME track, just cache raw art without killing video
            if (mActiveCanvasVideoPath != null) {
                mRawAlbumArtBitmap = albumArt;
                return;
            }
            // Skip redundant re-blur if this exact same Bitmap instance is already queued/displayed for this generation
            if (albumArt == mRawAlbumArtBitmap && (mIsDisplayingAlbumArt || mArtFormatRequestId > 0)) {
                return;
            }

            if (mIsMediaPlaying && mIsTransitioning && !mTransitionFadeIn) {
                mIsTransitioning = false;
                mTransitionFadeIn = true;
            }

            mRawAlbumArtBitmap = albumArt;
            scheduleArtworkFormatLocked(generation, albumArt);
        });
    }

    /**
     * Clears media back to idle wallpaper for `generation` (when no Canvas and art fallback is disabled).
     */
    public void clearMediaToIdle(int generation) {
        mGLHandler.post(() -> {
            if (mDestroyed || generation != mActiveGeneration) return;
            mActiveCanvasVideoPath = null;
            stopVideoPlayback();
            clearAlbumArtReferences();
            mIsDisplayingAlbumArt = false;
            mIsArtCrossfading = false;
            startFadeOutToIdle();
        });
    }

    public void pausePlayback() {
        mGLHandler.post(() -> {
            mIsMediaPlaying = false;
            startFadeOutToIdle();
        });
    }

    public void resumePlayback() {
        mGLHandler.post(() -> {
            mIsMediaPlaying = true;
            if (mIsTransitioning && !mTransitionFadeIn) {
                mIsTransitioning = false;
                mTransitionFadeIn = true;
            }

            if (mActiveCanvasVideoPath != null) {
                if (mActiveCanvasVideoPath.equals(mCurrentlyPlayingVideoPath) && mMediaPlayer != null && mVideoIsReady && !mCurrentPlayerIsIdle) {
                    try {
                        if (!mMediaPlayer.isPlaying() && mIsVisible) {
                            mMediaPlayer.start();
                        }
                        if (mCurrentAlpha < 0.99f) {
                            startTransitionToMedia();
                        } else {
                            renderCurrentState();
                        }
                    } catch (Exception e) {
                        startVideoPlayback(mActiveCanvasVideoPath, true, false, false);
                    }
                } else {
                    startVideoPlayback(mActiveCanvasVideoPath, true, false, false);
                }
            } else if (mAlbumArtBitmap != null && MediaPlaybackMonitorService.isAlbumArtOnNoCanvasEnabled(mContext)) {
                stopVideoPlayback();
                mIsDisplayingAlbumArt = true;
                updateAlbumArtTexture(mAlbumArtBitmap);
                if (mCurrentAlpha < 0.99f) {
                    startTransitionToMedia();
                } else {
                    renderCurrentState();
                }
            } else {
                resumeAppropriatePlayback();
            }
        });
    }

    private void scheduleArtworkFormatLocked(int generation, Bitmap rawArt) {
        final int reqId = ++mArtFormatRequestId;
        final int targetW = mWidth;
        final int targetH = mHeight;

        mArtFormatExecutor.execute(() -> {
            if (mDestroyed || generation != mLatestRequestedGen || reqId != mArtFormatRequestId) {
                return;
            }
            Bitmap formatted = rawArt;
            if (targetW > 0 && targetH > 0 && (rawArt.getWidth() != targetW || rawArt.getHeight() != targetH)) {
                Bitmap created = AlbumArtAestheticFraming.formatForLockscreen(mContext, rawArt, targetW, targetH);
                if (created != null) {
                    formatted = created;
                }
            }
            final Bitmap finalBmp = formatted;
            mGLHandler.post(() -> {
                if (mDestroyed || generation != mActiveGeneration || reqId != mArtFormatRequestId || mActiveCanvasVideoPath != null) {
                    if (finalBmp != rawArt && finalBmp != mAlbumArtBitmap && !finalBmp.isRecycled()) {
                        finalBmp.recycle();
                    }
                    return;
                }

                boolean canCrossfadeFromPrev = mIsDisplayingAlbumArt && mAlbumArtBitmap != null
                        && !mAlbumArtBitmap.isRecycled() && mPrevArtTexId != 0
                        && mAlbumArtBitmap != rawArt;

                if (canCrossfadeFromPrev) {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mPrevArtTexId);
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, mAlbumArtBitmap, 0);
                    mIsArtCrossfading = true;
                    mArtAlpha = 0.0f;
                    mArtCrossfadeStartTime = System.currentTimeMillis();
                } else {
                    mIsArtCrossfading = false;
                    mArtAlpha = 1.0f;
                }

                Bitmap oldBmp = mAlbumArtBitmap;
                mAlbumArtBitmap = finalBmp;
                updateAlbumArtTexture(mAlbumArtBitmap);

                if (oldBmp != null && oldBmp != finalBmp && oldBmp != mRawAlbumArtBitmap && !oldBmp.isRecycled()) {
                    oldBmp.recycle();
                }

                if (!mIsMediaPlaying) {
                    mIsArtCrossfading = false;
                    mIsDisplayingAlbumArt = false;
                    return;
                }

                if (!mCurrentPlayerIsIdle) {
                    stopVideoPlayback();
                }
                mIsDisplayingAlbumArt = true;
                mNeedRedrawQuality = true;

                if (mCurrentAlpha < 0.99f && !mIsTransitioning) {
                    startTransitionToMedia();
                } else {
                    renderCurrentState();
                }
            });
        });
    }

    private void clearAlbumArtReferences() {
        Bitmap oldBmp = mAlbumArtBitmap;
        Bitmap oldRaw = mRawAlbumArtBitmap;
        mAlbumArtBitmap = null;
        mRawAlbumArtBitmap = null;
        if (oldBmp != null && oldBmp != oldRaw && !oldBmp.isRecycled()) {
            oldBmp.recycle();
        }
    }

    private void startTransitionToMedia() {
        if (mIsTransitioning && mTransitionFadeIn) {
            return;
        }
        if (!mIsTransitioning && mCurrentAlpha >= 0.99f && mTransitionFadeIn) {
            renderCurrentState();
            return;
        }
        mTransitionFadeIn = true;
        mTransitionStartTime = System.currentTimeMillis();
        mIsTransitioning = true;
        renderCurrentState();
    }

    public void reloadIdleConfiguration() {
        mGLHandler.post(() -> {
            mEffectiveIdleVideoPath = WallpaperBackupManager.getEffectiveIdleVideoPath(mContext);
            mIdleBitmap = WallpaperBackupManager.loadBackupBitmap(mContext);
            mIdleVideoHasCompleted = false;
            updateWallpaperTexture();
            if (!mIsMediaPlaying) {
                resumeAppropriatePlayback();
            } else {
                renderCurrentState();
            }
        });
    }

    public void requestOverlayRedraw() {
        mGLHandler.post(() -> {
            mNeedRedrawQuality = true;
            renderCurrentState();
        });
    }

    public void onDestroy() {
        mDestroyed = true;
        mArtFormatExecutor.shutdownNow();
        mGLHandler.removeCallbacksAndMessages(null);
        mGLHandler.post(() -> {
            stopVideoPlayback();
            destroyEGL();
            mGLThread.quitSafely();
        });
    }

    @Override
    public void onFrameAvailable(SurfaceTexture surfaceTexture) {
        mGLHandler.post(() -> {
            mHasNewVideoFrame = true;
            renderCurrentState();
        });
    }

    private void resumeAppropriatePlayback() {
        if (mIsMediaPlaying) {
            if (mActiveCanvasVideoPath != null) {
                if (mActiveCanvasVideoPath.equals(mCurrentlyPlayingVideoPath) && mMediaPlayer != null && mVideoIsReady && !mCurrentPlayerIsIdle) {
                    try {
                        if (!mMediaPlayer.isPlaying() && mIsVisible) {
                            mMediaPlayer.start();
                        }
                        renderCurrentState();
                        return;
                    } catch (Exception ignored) {}
                }
                startVideoPlayback(mActiveCanvasVideoPath, true, false, false);
            } else if (mIsDisplayingAlbumArt && mAlbumArtBitmap != null) {
                stopVideoPlayback();
                updateAlbumArtTexture(mAlbumArtBitmap);
                renderCurrentState();
            } else {
                playIdleBackground(true);
            }
        } else {
            playIdleBackground(true);
        }
    }

    private void playIdleBackground(boolean allowVideoIntro) {
        boolean useVideo = allowVideoIntro && WallpaperBackupManager.isIdleVideoMode(mContext) && mEffectiveIdleVideoPath != null;
        if (useVideo) {
            if (mIdleVideoHasCompleted && mCurrentPlayerIsIdle && mEffectiveIdleVideoPath.equals(mCurrentlyPlayingVideoPath) && mMediaPlayer != null) {
                renderCurrentState();
                return;
            }
            startVideoPlayback(mEffectiveIdleVideoPath, false, true, false);
        } else {
            stopVideoPlayback();
            mIdleVideoHasCompleted = true;
            renderCurrentState();
        }
    }

    private void startFadeOutToIdle() {
        if ((mVideoIsReady && !mCurrentPlayerIsIdle) || (mAlbumArtBitmap != null && mIsDisplayingAlbumArt)) {
            mTransitionFadeIn = false;
            mTransitionStartTime = System.currentTimeMillis();
            mIsTransitioning = true;
            renderCurrentState();
        } else {
            stopVideoPlayback();
            mIsDisplayingAlbumArt = false;
            mCurrentAlpha = 0.0f;
            playIdleBackground(false);
        }
    }

    private void initEGL(SurfaceHolder holder) {
        try {
            mEGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            EGL14.eglInitialize(mEGLDisplay, version, 0, version, 1);

            int[] attribList = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 0,
                    EGL14.EGL_STENCIL_SIZE, 0,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            EGL14.eglChooseConfig(mEGLDisplay, attribList, 0, configs, 0, 1, numConfigs, 0);

            int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
            mEGLContext = EGL14.eglCreateContext(mEGLDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);

            int[] surfaceAttribs = { EGL14.EGL_NONE };
            mEGLSurface = EGL14.eglCreateWindowSurface(mEGLDisplay, configs[0], holder, surfaceAttribs, 0);
            EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext);

            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            Matrix.setIdentityM(mSTMatrix, 0);

            initShaders();
            initTextures();

            Log.d(TAG, "EGL initialized successfully!");
            resumeAppropriatePlayback();
        } catch (Exception e) {
            Log.e(TAG, "EGL init failed: " + e.getMessage(), e);
        }
    }

    private void initShaders() {
        mProgramOES = createProgram(VERTEX_SHADER, FRAGMENT_SHADER_OES);
        mProgram2D = createProgram(VERTEX_SHADER, FRAGMENT_SHADER_2D);
    }

    private void initTextures() {
        int[] tex = new int[5];
        GLES20.glGenTextures(5, tex, 0);
        mVideoTexId = tex[0];
        mWallpaperTexId = tex[1];
        mAlbumArtTexId = tex[2];
        mQualityTexId = tex[3];
        mPrevArtTexId = tex[4];

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mVideoTexId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        mSurfaceTexture = new SurfaceTexture(mVideoTexId);
        mSurfaceTexture.setOnFrameAvailableListener(this);
        mVideoInputSurface = new Surface(mSurfaceTexture);

        setup2DTexture(mWallpaperTexId);
        setup2DTexture(mAlbumArtTexId);
        setup2DTexture(mPrevArtTexId);
        setup2DTexture(mQualityTexId);

        mIdleBitmap = WallpaperBackupManager.loadBackupBitmap(mContext);
        updateWallpaperTexture();
    }

    private void setup2DTexture(int texId) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private void updateWallpaperTexture() {
        if (mIdleBitmap != null && !mIdleBitmap.isRecycled() && mWallpaperTexId != 0) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mWallpaperTexId);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, mIdleBitmap, 0);
            Log.d(TAG, "Loaded base idle wallpaper texture: " + mIdleBitmap.getWidth() + "x" + mIdleBitmap.getHeight());
        } else {
            Log.w(TAG, "Base idle wallpaper bitmap missing or recycled; top reveal backdrop unavailable");
        }
    }

    private void updateAlbumArtTexture(Bitmap bmp) {
        if (bmp != null && !bmp.isRecycled() && mAlbumArtTexId != 0) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mAlbumArtTexId);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        }
    }

    private void startVideoPlayback(String videoPath, boolean loop, boolean isIdleVideo, boolean animateTransition) {
        if (videoPath == null || !new File(videoPath).exists() || mVideoInputSurface == null) {
            Log.w(TAG, "Cannot start video, invalid path: " + videoPath);
            renderCurrentState();
            return;
        }

        stopVideoPlayback();
        mVideoIsReady = false;
        mCurrentPlayerIsIdle = isIdleVideo;
        mCurrentlyPlayingVideoPath = videoPath;

        final int serial = ++mPlayerSerial;
        final int launchGen = mActiveGeneration;

        try {
            File vFile = new File(videoPath);
            mCurrentFis = new FileInputStream(vFile);

            final MediaPlayer mp = new MediaPlayer();
            mMediaPlayer = mp;
            mp.setDataSource(mCurrentFis.getFD(), 0, vFile.length());
            mp.setSurface(mVideoInputSurface);
            mp.setLooping(loop);
            mp.setVolume(0f, 0f);

            if (!loop) {
                mp.setOnCompletionListener(completedMp -> {
                    if (serial != mPlayerSerial || completedMp != mMediaPlayer) return;
                    Log.d(TAG, "Idle video completed. Resting on final frame.");
                    mIdleVideoHasCompleted = true;
                });
            }

            mp.setOnPreparedListener(preparedMp -> {
                if (mDestroyed || serial != mPlayerSerial || preparedMp != mMediaPlayer) {
                    Log.d(TAG, "Ignoring stale MediaPlayer.onPrepared (serial=" + serial + ")");
                    return;
                }
                if (!isIdleVideo && launchGen != mActiveGeneration) {
                    Log.d(TAG, "Ignoring stale video prepared for old track gen=" + launchGen);
                    stopVideoPlayback();
                    return;
                }

                mVideoWidth = preparedMp.getVideoWidth();
                mVideoHeight = preparedMp.getVideoHeight();
                mVideoIsReady = true;
                Log.d(TAG, "Video prepared: " + mVideoWidth + "x" + mVideoHeight + " (" + vFile.getName() + " | idle=" + isIdleVideo + ")");

                if (!isIdleVideo && (mIsDisplayingAlbumArt || mAlbumArtBitmap != null)) {
                    mIsVideoFadingIn = true;
                    mVideoFadeStartTime = System.currentTimeMillis();
                    mVideoAlpha = 0.0f;
                } else {
                    mIsVideoFadingIn = false;
                    mVideoAlpha = 1.0f;
                }

                if (!isIdleVideo && animateTransition && !mIsDisplayingAlbumArt && !mIsTransitioning && mCurrentAlpha < 0.99f) {
                    mTransitionFadeIn = true;
                    mTransitionStartTime = System.currentTimeMillis();
                    mIsTransitioning = true;
                    mCurrentAlpha = 0.0f;
                } else if (!mIsTransitioning) {
                    mCurrentAlpha = 1.0f;
                    mRippleRadius = MAX_RIPPLE_RADIUS;
                }

                if (mIsVisible || !isIdleVideo) {
                    preparedMp.start();
                    if (!mIsVisible) {
                        // Pause immediately after decoding first frame if screen is off so wakeup is instant
                        try { preparedMp.pause(); } catch (Exception ignored) {}
                    }
                }
                renderCurrentState();
            });

            mp.setOnErrorListener((errMp, what, extra) -> {
                if (serial != mPlayerSerial || errMp != mMediaPlayer) return true;
                Log.e(TAG, "MediaPlayer error: " + what + ", " + extra);
                stopVideoPlayback();
                if (!isIdleVideo && mAlbumArtBitmap != null && MediaPlaybackMonitorService.isAlbumArtOnNoCanvasEnabled(mContext)) {
                    mIsDisplayingAlbumArt = true;
                }
                renderCurrentState();
                return true;
            });

            mp.prepareAsync();
        } catch (Exception e) {
            Log.e(TAG, "Error starting video in OpenGL: " + e.getMessage(), e);
            stopVideoPlayback();
            renderCurrentState();
        }
    }

    private void stopVideoPlayback() {
        mPlayerSerial++; // Invalidates any pending async callbacks in mGLHandler queue!
        mVideoIsReady = false;
        mVideoAlpha = 0.0f;
        mIsVideoFadingIn = false;
        mCurrentPlayerIsIdle = false;
        mCurrentlyPlayingVideoPath = null;
        if (mMediaPlayer != null) {
            MediaPlayer oldMp = mMediaPlayer;
            mMediaPlayer = null;
            try {
                if (oldMp.isPlaying()) {
                    oldMp.stop();
                }
                oldMp.reset();
                oldMp.release();
            } catch (Exception ignored) {}
        }
        if (mCurrentFis != null) {
            try { mCurrentFis.close(); } catch (Exception ignored) {}
            mCurrentFis = null;
        }
    }

    private void scheduleNextRender(long delayMs) {
        if (!mIsVisible || mDestroyed) return;
        mGLHandler.removeCallbacks(mScheduledRenderRunnable);
        mGLHandler.postDelayed(mScheduledRenderRunnable, delayMs);
    }

    private void renderCurrentState() {
        if (mDestroyed || mEGLDisplay == EGL14.EGL_NO_DISPLAY || mEGLSurface == EGL14.EGL_NO_SURFACE) {
            return;
        }

        // Pull latest video frame even if screen is briefly toggling so SurfaceTexture never stalls
        if (mHasNewVideoFrame && mSurfaceTexture != null) {
            try {
                mSurfaceTexture.updateTexImage();
                mSurfaceTexture.getTransformMatrix(mSTMatrix);
            } catch (Exception ignored) {}
            mHasNewVideoFrame = false;
        }

        boolean needsContinuousRender = false;

        // 1. Ripple / Main Transition Animation
        if (mIsTransitioning) {
            long elapsed = System.currentTimeMillis() - mTransitionStartTime;
            float t = (float) elapsed / (float) TRANSITION_DURATION_MS;
            if (t >= 1.0f) {
                mIsTransitioning = false;
                if (!mTransitionFadeIn) {
                    stopVideoPlayback();
                    mIsDisplayingAlbumArt = false;
                    mCurrentAlpha = 0.0f;
                    playIdleBackground(false);
                    return;
                } else {
                    mCurrentAlpha = 1.0f;
                    mRippleRadius = MAX_RIPPLE_RADIUS;
                    if (mVideoIsReady && !mCurrentPlayerIsIdle && !mIsVideoFadingIn) {
                        mIsDisplayingAlbumArt = false;
                    }
                }
            } else {
                float ease = 1.0f - (float) Math.pow(1.0f - t, 3);
                mCurrentAlpha = mTransitionFadeIn ? ease : (1.0f - ease);
                mRippleRadius = mTransitionFadeIn ? (ease * MAX_RIPPLE_RADIUS) : ((1.0f - ease) * MAX_RIPPLE_RADIUS);
                needsContinuousRender = true;
            }
        } else if (!mVideoIsReady && !mIsDisplayingAlbumArt) {
            mCurrentAlpha = 0.0f;
            mRippleRadius = 0.0f;
        } else {
            mCurrentAlpha = 1.0f;
            mRippleRadius = MAX_RIPPLE_RADIUS;
        }

        // 2. Track-to-Track Artwork Crossfade Animation
        if (mIsArtCrossfading) {
            long elapsed = System.currentTimeMillis() - mArtCrossfadeStartTime;
            float t = (float) elapsed / (float) ART_CROSSFADE_DURATION_MS;
            if (t >= 1.0f) {
                mIsArtCrossfading = false;
                mArtAlpha = 1.0f;
            } else {
                mArtAlpha = 1.0f - (float) Math.pow(1.0f - t, 3);
                needsContinuousRender = true;
            }
        } else {
            mArtAlpha = 1.0f;
        }

        // 3. Canvas Video Dissolve / Fade-In over Static Artwork or Wallpaper
        if (mIsVideoFadingIn) {
            long elapsed = System.currentTimeMillis() - mVideoFadeStartTime;
            float t = (float) elapsed / (float) VIDEO_FADE_DURATION_MS;
            if (t >= 1.0f) {
                mIsVideoFadingIn = false;
                mVideoAlpha = 1.0f;
                mIsDisplayingAlbumArt = false;
            } else {
                mVideoAlpha = 1.0f - (float) Math.pow(1.0f - t, 3);
                needsContinuousRender = true;
            }
        } else if (!mVideoIsReady) {
            mVideoAlpha = 0.0f;
        } else {
            mVideoAlpha = 1.0f;
        }

        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        int useRipple = mIsTransitioning ? 1 : 0;

        boolean canvasVideoActive = (mVideoIsReady && !mCurrentPlayerIsIdle && mCurrentAlpha > 0.01f && mVideoAlpha > 0.01f);
        boolean idleVideoActive = (mVideoIsReady && mCurrentPlayerIsIdle);

        boolean topGradEnabled = MediaPlaybackMonitorService.isTopGradientBlendEnabled(mContext);

        // Always render base wallpaper underneath so Top Gradient Reveal and Cover->Idle dissolves have real backing
        render2DTexture(mWallpaperTexId,
                (mIdleBitmap != null) ? mIdleBitmap.getWidth() : mWidth,
                (mIdleBitmap != null) ? mIdleBitmap.getHeight() : mHeight,
                1.0f, 0, 0f, false);

        if (canvasVideoActive) {
            // While Canvas Video fades in over a previously visible Cover, keep Cover underneath fading out cleanly
            if (mIsVideoFadingIn && mIsDisplayingAlbumArt && mAlbumArtBitmap != null && mAlbumArtTexId != 0) {
                render2DTexture(mAlbumArtTexId, mAlbumArtBitmap.getWidth(), mAlbumArtBitmap.getHeight(),
                        mCurrentAlpha * (1.0f - mVideoAlpha), 0, 0f, topGradEnabled);
            }
            float effectiveAlpha = mCurrentAlpha * mVideoAlpha;
            renderVideoFrame(effectiveAlpha, useRipple, mRippleRadius, true);
        } else if (mIsDisplayingAlbumArt && mAlbumArtBitmap != null && mAlbumArtTexId != 0
                && (mIsMediaPlaying || (mIsTransitioning && !mTransitionFadeIn && mCurrentAlpha > 0.01f))) {
            if (mIsArtCrossfading && mPrevArtTexId != 0) {
                render2DTexture(mPrevArtTexId, mWidth, mHeight, mCurrentAlpha, 0, 0f, topGradEnabled);
                render2DTexture(mAlbumArtTexId, mAlbumArtBitmap.getWidth(), mAlbumArtBitmap.getHeight(),
                        mCurrentAlpha * mArtAlpha, 0, 0f, topGradEnabled);
            } else if (mIsTransitioning) {
                render2DTexture(mAlbumArtTexId, mAlbumArtBitmap.getWidth(), mAlbumArtBitmap.getHeight(),
                        mCurrentAlpha, useRipple, mRippleRadius, topGradEnabled);
            } else {
                render2DTexture(mAlbumArtTexId, mAlbumArtBitmap.getWidth(), mAlbumArtBitmap.getHeight(),
                        1.0f, 0, 0f, topGradEnabled);
            }
        } else if (idleVideoActive) {
            renderVideoFrame(1.0f, 0, 0f, false);
        }

        // Playback Quality & Synced Lyrics Overlay
        boolean showOverlay = (mIsMediaPlaying || (mIsTransitioning && !mTransitionFadeIn))
                && (canvasVideoActive || mIsDisplayingAlbumArt)
                && mCurrentAlpha > 0.05f;

        if (showOverlay) {
            renderPlaybackQualityOverlay(mCurrentAlpha);
        }

        EGL14.eglSwapBuffers(mEGLDisplay, mEGLSurface);

        // Deduplicated render scheduling ONLY when visible!
        if (needsContinuousRender || (showOverlay && PlaybackQualityOverlay.isLyricAnimating())) {
            scheduleNextRender(16);
        } else if (showOverlay && MediaPlaybackMonitorService.isNowPlayingCardEnabled(mContext) && mIsMediaPlaying && !canvasVideoActive) {
            scheduleNextRender(250);
        }
    }

    private void renderVideoFrame(float alpha, int useRipple, float rippleRadius, boolean isCanvasVideo) {
        try {
            GLES20.glUseProgram(mProgramOES);

            int posHandle = GLES20.glGetAttribLocation(mProgramOES, "aPosition");
            int texHandle = GLES20.glGetAttribLocation(mProgramOES, "aTexCoord");
            int stmHandle = GLES20.glGetUniformLocation(mProgramOES, "uSTMatrix");
            int smpHandle = GLES20.glGetUniformLocation(mProgramOES, "sTexture");
            int alpHandle = GLES20.glGetUniformLocation(mProgramOES, "uAlpha");
            int ripHandle = GLES20.glGetUniformLocation(mProgramOES, "uUseRipple");
            int radHandle = GLES20.glGetUniformLocation(mProgramOES, "uRippleRadius");
            int resHandle = GLES20.glGetUniformLocation(mProgramOES, "uResolution");
            int ctrHandle = GLES20.glGetUniformLocation(mProgramOES, "uRippleCenter");
            int topGradHandle = GLES20.glGetUniformLocation(mProgramOES, "uTopGradientEnabled");
            int topGradStartHandle = GLES20.glGetUniformLocation(mProgramOES, "uTopGradStart");
            int topGradEndHandle = GLES20.glGetUniformLocation(mProgramOES, "uTopGradEnd");

            boolean applyTopGradient = isCanvasVideo && MediaPlaybackMonitorService.isTopGradientBlendEnabled(mContext);
            float[] gradBounds = getTopGradientBounds();
            updateVideoVertices(mVideoWidth, mVideoHeight, applyTopGradient, gradBounds[1]);

            GLES20.glEnableVertexAttribArray(posHandle);
            GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 8, mQuadVertices);

            GLES20.glEnableVertexAttribArray(texHandle);
            GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 8, mQuadTexCoords);

            GLES20.glUniformMatrix4fv(stmHandle, 1, false, mSTMatrix, 0);
            GLES20.glUniform1f(alpHandle, alpha);
            GLES20.glUniform1i(ripHandle, useRipple);
            GLES20.glUniform1f(radHandle, rippleRadius);
            GLES20.glUniform2f(resHandle, (float) mWidth, (float) mHeight);
            GLES20.glUniform2f(ctrHandle, BUTTON_POS_X, BUTTON_POS_Y);
            GLES20.glUniform1i(topGradHandle, applyTopGradient ? 1 : 0);
            GLES20.glUniform1f(topGradStartHandle, gradBounds[0]);
            GLES20.glUniform1f(topGradEndHandle, gradBounds[1]);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mVideoTexId);
            GLES20.glUniform1i(smpHandle, 0);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(posHandle);
            GLES20.glDisableVertexAttribArray(texHandle);
        } catch (Exception e) {
            Log.e(TAG, "Error rendering video frame: " + e.getMessage());
        }
    }

    private void render2DTexture(int texId, int contentW, int contentH, float alpha, int useRipple, float rippleRadius, boolean applyTopGradient) {
        if (texId == 0 || alpha <= 0.005f) return;

        GLES20.glUseProgram(mProgram2D);

        int posHandle = GLES20.glGetAttribLocation(mProgram2D, "aPosition");
        int texHandle = GLES20.glGetAttribLocation(mProgram2D, "aTexCoord");
        int stmHandle = GLES20.glGetUniformLocation(mProgram2D, "uSTMatrix");
        int smpHandle = GLES20.glGetUniformLocation(mProgram2D, "sTexture");
        int alpHandle = GLES20.glGetUniformLocation(mProgram2D, "uAlpha");
        int ripHandle = GLES20.glGetUniformLocation(mProgram2D, "uUseRipple");
        int radHandle = GLES20.glGetUniformLocation(mProgram2D, "uRippleRadius");
        int resHandle = GLES20.glGetUniformLocation(mProgram2D, "uResolution");
        int ctrHandle = GLES20.glGetUniformLocation(mProgram2D, "uRippleCenter");
        int topGradHandle = GLES20.glGetUniformLocation(mProgram2D, "uTopGradientEnabled");
        int topGradStartHandle = GLES20.glGetUniformLocation(mProgram2D, "uTopGradStart");
        int topGradEndHandle = GLES20.glGetUniformLocation(mProgram2D, "uTopGradEnd");
        float[] gradBounds = getTopGradientBounds();

        updateCropVertices(contentW, contentH);

        GLES20.glEnableVertexAttribArray(posHandle);
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 8, mQuadVertices);

        m2DTexCoords.position(0);
        GLES20.glEnableVertexAttribArray(texHandle);
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 8, m2DTexCoords);

        GLES20.glUniformMatrix4fv(stmHandle, 1, false, mIdentityMatrix, 0);
        GLES20.glUniform1f(alpHandle, alpha);
        GLES20.glUniform1i(ripHandle, useRipple);
        GLES20.glUniform1f(radHandle, rippleRadius);
        GLES20.glUniform2f(resHandle, (float) mWidth, (float) mHeight);
        GLES20.glUniform2f(ctrHandle, BUTTON_POS_X, BUTTON_POS_Y);
        GLES20.glUniform1i(topGradHandle, applyTopGradient ? 1 : 0);
        GLES20.glUniform1f(topGradStartHandle, gradBounds[0]);
        GLES20.glUniform1f(topGradEndHandle, gradBounds[1]);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(smpHandle, 0);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(posHandle);
        GLES20.glDisableVertexAttribArray(texHandle);
    }

    private void renderPlaybackQualityOverlay(float alpha) {
        if (mWidth <= 0 || mHeight <= 0) return;

        PlaybackQualityOverlay.initFonts(mContext);
        String currentQuality = PlaybackQualityOverlay.getCachedQualityText();
        if (currentQuality == null || currentQuality.isEmpty()) return;

        boolean isCardEnabled = MediaPlaybackMonitorService.isNowPlayingCardEnabled(mContext);
        long now = System.currentTimeMillis();

        String lyric = null;
        MediaPlaybackMonitorService.PlaybackSnapshot snapshot = null;
        if (isCardEnabled) {
            snapshot = MediaPlaybackMonitorService.getPlaybackSnapshot();
            long currentPos = snapshot.positionMs;
            if (snapshot.isPlaying && snapshot.lastPositionUpdateTime > 0) {
                long elapsed = android.os.SystemClock.elapsedRealtime() - snapshot.lastPositionUpdateTime;
                currentPos += (long) (elapsed * (snapshot.playbackSpeed > 0 ? snapshot.playbackSpeed : 1.0f));
            }
            lyric = SyncedLyricsManager.getCurrentLyric(currentPos);
        }

        boolean isAnimating = isCardEnabled && PlaybackQualityOverlay.isLyricAnimating();
        boolean lyricChanged = isCardEnabled && PlaybackQualityOverlay.hasLyricChanged(lyric);
        boolean cardTick = isCardEnabled && (now - mLastCardDrawTime > 250);

        boolean needsRedraw = (mQualityBitmap == null || mQualityBitmap.getWidth() != mWidth ||
                               mQualityBitmap.getHeight() != mHeight ||
                               !currentQuality.equals(mLastQualityText) ||
                               lyricChanged ||
                               isAnimating ||
                               cardTick ||
                               mNeedRedrawQuality);

        if (needsRedraw) {
            if (mQualityBitmap == null || mQualityBitmap.getWidth() != mWidth || mQualityBitmap.getHeight() != mHeight) {
                if (mQualityBitmap != null && !mQualityBitmap.isRecycled()) {
                    mQualityBitmap.recycle();
                }
                mQualityBitmap = Bitmap.createBitmap(mWidth, mHeight, Bitmap.Config.ARGB_8888);
                mQualityCanvas = new Canvas(mQualityBitmap);
            } else {
                mQualityCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
            }
            mLastQualityText = currentQuality;
            mNeedRedrawQuality = false;
            mLastCardDrawTime = now;

            if (isCardEnabled) {
                PlaybackQualityOverlay.drawBitChordCard(mQualityCanvas, mWidth, mHeight, snapshot, lyric, currentQuality);
            } else {
                PlaybackQualityOverlay.drawQualityPill(mQualityCanvas, mWidth, mHeight, currentQuality);
            }

            if (mQualityTexId != 0) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mQualityTexId);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, mQualityBitmap, 0);
            }
        }

        if (mQualityTexId == 0) return;
        renderOverlayQuad(mQualityTexId, alpha);
    }

    private void renderOverlayQuad(int texId, float alpha) {
        if (texId == 0) return;

        GLES20.glUseProgram(mProgram2D);

        int posHandle = GLES20.glGetAttribLocation(mProgram2D, "aPosition");
        int texHandle = GLES20.glGetAttribLocation(mProgram2D, "aTexCoord");
        int stmHandle = GLES20.glGetUniformLocation(mProgram2D, "uSTMatrix");
        int smpHandle = GLES20.glGetUniformLocation(mProgram2D, "sTexture");
        int alpHandle = GLES20.glGetUniformLocation(mProgram2D, "uAlpha");
        int ripHandle = GLES20.glGetUniformLocation(mProgram2D, "uUseRipple");
        int radHandle = GLES20.glGetUniformLocation(mProgram2D, "uRippleRadius");
        int resHandle = GLES20.glGetUniformLocation(mProgram2D, "uResolution");
        int ctrHandle = GLES20.glGetUniformLocation(mProgram2D, "uRippleCenter");
        int topGradHandle = GLES20.glGetUniformLocation(mProgram2D, "uTopGradientEnabled");

        mFullScreenQuad.position(0);
        GLES20.glEnableVertexAttribArray(posHandle);
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 8, mFullScreenQuad);

        m2DTexCoords.position(0);
        GLES20.glEnableVertexAttribArray(texHandle);
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 8, m2DTexCoords);

        GLES20.glUniformMatrix4fv(stmHandle, 1, false, mIdentityMatrix, 0);
        GLES20.glUniform1f(alpHandle, alpha);
        GLES20.glUniform1i(ripHandle, 0);
        GLES20.glUniform1f(radHandle, 0f);
        GLES20.glUniform2f(resHandle, (float) mWidth, (float) mHeight);
        GLES20.glUniform2f(ctrHandle, BUTTON_POS_X, BUTTON_POS_Y);
        GLES20.glUniform1i(topGradHandle, 0);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(smpHandle, 0);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(posHandle);
        GLES20.glDisableVertexAttribArray(texHandle);
    }

    private float[] getTopGradientBounds() {
        int pct = MediaPlaybackMonitorService.getTopGradientRevealPercent(mContext);
        float frac = pct / 100.0f;
        float topEnd = Math.max(0.25f, Math.min(0.95f, 1.0f - (frac * 0.65f)));
        float fadeWidth = 0.16f + (frac * 0.24f);
        float topStart = Math.max(0.05f, topEnd - fadeWidth);
        return new float[] { topStart, topEnd };
    }

    private void updateVideoVertices(int contentWidth, int contentHeight, boolean topGrad, float topEndNormY) {
        if (contentWidth <= 0 || contentHeight <= 0 || mWidth <= 0 || mHeight <= 0) {
            float[] defaultQuad = { -1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f };
            mQuadVertices.position(0);
            mQuadVertices.put(defaultQuad);
            mQuadVertices.position(0);
            return;
        }

        float screenRatio = (float) mWidth / (float) mHeight;
        float contentRatio = (float) contentWidth / (float) contentHeight;

        if (!topGrad) {
            updateCropVertices(contentWidth, contentHeight);
        } else {
            float ndcHeight = 2.0f * (screenRatio / contentRatio);
            float bottom = -1.0f;
            float top = bottom + ndcHeight;
            float minTopNdc = Math.max(0.55f, (topEndNormY * 2.0f) - 1.0f);
            // Crop-fill full height if video wouldn't reach past topEndNormY so the gradient never exposes a hard cut edge
            if (top < minTopNdc) {
                updateCropVertices(contentWidth, contentHeight);
                return;
            }

            float[] quad = {
                    -1.0f, bottom,
                     1.0f, bottom,
                    -1.0f, top,
                     1.0f, top
            };
            mQuadVertices.position(0);
            mQuadVertices.put(quad);
            mQuadVertices.position(0);
        }
    }

    private void updateCropVertices(int contentWidth, int contentHeight) {
        if (contentWidth <= 0 || contentHeight <= 0 || mWidth <= 0 || mHeight <= 0) {
            float[] defaultQuad = { -1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f };
            mQuadVertices.position(0);
            mQuadVertices.put(defaultQuad);
            mQuadVertices.position(0);
            return;
        }

        float screenRatio = (float) mWidth / (float) mHeight;
        float contentRatio = (float) contentWidth / (float) contentHeight;

        float scaleX = 1.0f;
        float scaleY = 1.0f;
        if (contentRatio > screenRatio) {
            scaleX = contentRatio / screenRatio;
        } else {
            scaleY = screenRatio / contentRatio;
        }

        float[] quad = {
                -scaleX, -scaleY,
                 scaleX, -scaleY,
                -scaleX,  scaleY,
                 scaleX,  scaleY
        };
        mQuadVertices.position(0);
        mQuadVertices.put(quad);
        mQuadVertices.position(0);
    }

    private void destroyEGL() {
        if (mQualityBitmap != null && !mQualityBitmap.isRecycled()) {
            mQualityBitmap.recycle();
            mQualityBitmap = null;
        }
        clearAlbumArtReferences();
        if (mSurfaceTexture != null) {
            mSurfaceTexture.release();
            mSurfaceTexture = null;
        }
        if (mVideoInputSurface != null) {
            mVideoInputSurface.release();
            mVideoInputSurface = null;
        }
        int[] tex = { mVideoTexId, mWallpaperTexId, mAlbumArtTexId, mQualityTexId, mPrevArtTexId };
        GLES20.glDeleteTextures(tex.length, tex, 0);
        mVideoTexId = 0;
        mWallpaperTexId = 0;
        mAlbumArtTexId = 0;
        mQualityTexId = 0;
        mPrevArtTexId = 0;
        if (mEGLDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(mEGLDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (mEGLSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(mEGLDisplay, mEGLSurface);
                mEGLSurface = EGL14.EGL_NO_SURFACE;
            }
            if (mEGLContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(mEGLDisplay, mEGLContext);
                mEGLContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(mEGLDisplay);
            mEGLDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    private int createProgram(String vertexSource, String fragmentSource) {
        int vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertexShader);
        GLES20.glAttachShader(program, fragmentShader);
        GLES20.glLinkProgram(program);
        return program;
    }

    private int loadShader(int type, String shaderCode) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, shaderCode);
        GLES20.glCompileShader(shader);
        return shader;
    }
}
