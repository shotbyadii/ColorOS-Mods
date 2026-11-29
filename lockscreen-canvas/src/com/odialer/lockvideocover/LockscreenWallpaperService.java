package com.odialer.lockvideocover;

import android.graphics.Bitmap;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.SurfaceHolder;

/**
 * 60FPS Hardware Lockscreen Video Wallpaper Engine (OpenGL ES 2.0).
 * Manages a generation-stamped single source of truth for track visual state:
 * - Prevents stale async network callbacks from previous songs overwriting current media
 * - Smoothly switches between Canvas video loops, formatted Album Art covers, and idle wallpaper
 */
public class LockscreenWallpaperService extends WallpaperService {
    private static final String TAG = "LockWallpaperService";
    private static final long PAUSE_DEBOUNCE_MS = 600L;

    public interface VideoUpdateListener {
        void onTrackChanged(int generation, Bitmap initialAlbumArt, boolean isPlaying);
        void onNewVideoAvailable(int generation, String videoPath);
        void onAlbumArtAvailable(int generation, Bitmap albumArt);
        void onClearMediaToIdle(int generation);
        void onPlaybackPaused();
        void onPlaybackResumed();
        void onWallpaperChanged();
        void onOverlayUpdateNeeded();
        void onTimeoutConfigChanged();
    }

    private static final Object STATE_LOCK = new Object();
    private static volatile VideoUpdateListener sActiveEngine = null;
    private static volatile int sCurrentGeneration = 0;
    private static volatile String sCurrentVideoPath = null;
    private static volatile Bitmap sCurrentAlbumArt = null;
    private static volatile boolean sIsMediaPlaying = false;

    private static final android.os.Handler sMainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private static Runnable sPendingPauseRunnable = null;

    public static int getCurrentGeneration() {
        return sCurrentGeneration;
    }

    public static boolean isCurrentVideoNull() {
        return sCurrentVideoPath == null;
    }

    public static boolean isMediaPlaying() {
        return sIsMediaPlaying;
    }

    public static void requestOverlayRedraw() {
        VideoUpdateListener engine = sActiveEngine;
        if (engine != null) {
            engine.onOverlayUpdateNeeded();
        }
    }

    public static void notifyWallpaperChanged() {
        VideoUpdateListener engine = sActiveEngine;
        if (engine != null) {
            engine.onWallpaperChanged();
        }
    }

    public static void notifyTimeoutSettingsChanged() {
        VideoUpdateListener engine = sActiveEngine;
        if (engine != null) {
            engine.onTimeoutConfigChanged();
        }
    }

    private static void cancelPendingPauseLocked() {
        if (sPendingPauseRunnable != null) {
            sMainHandler.removeCallbacks(sPendingPauseRunnable);
            sPendingPauseRunnable = null;
        }
    }

    /**
     * Atomically switches wallpaper state to a brand-new track generation.
     * Immediately stops any previous song's canvas video and prepares/shows the new track's artwork if available.
     */
    public static void beginTrack(int generation, Bitmap initialAlbumArt, boolean isPlaying) {
        VideoUpdateListener engine;
        synchronized (STATE_LOCK) {
            cancelPendingPauseLocked();
            sCurrentGeneration = generation;
            sCurrentVideoPath = null;
            sCurrentAlbumArt = initialAlbumArt;
            sIsMediaPlaying = isPlaying;
            engine = sActiveEngine;
        }
        Log.i(TAG, "beginTrack gen=" + generation + " | hasArt=" + (initialAlbumArt != null) + " | isPlaying=" + isPlaying);
        if (engine != null) {
            engine.onTrackChanged(generation, initialAlbumArt, isPlaying);
        }
    }

    /**
     * Applies a resolved Canvas video (cached or downloaded) ONLY if the generation matches the active track.
     */
    public static void updateActiveVideo(int generation, String videoPath) {
        VideoUpdateListener engine;
        boolean playingNow;
        synchronized (STATE_LOCK) {
            if (generation != sCurrentGeneration) {
                Log.d(TAG, "Ignoring stale video for gen=" + generation + " (current=" + sCurrentGeneration + ")");
                return;
            }
            if (videoPath != null && videoPath.equals(sCurrentVideoPath)) {
                return;
            }
            sCurrentVideoPath = videoPath;
            playingNow = sIsMediaPlaying;
            engine = sActiveEngine;
        }
        Log.i(TAG, "Updating active video (gen=" + generation + ", playing=" + playingNow + "): " + videoPath);
        if (engine != null) {
            engine.onNewVideoAvailable(generation, videoPath);
        }
    }

    /**
     * Applies updated/fetched Album Art ONLY if the generation matches the active track.
     * If a Canvas video is already active for this same generation, caches art without overriding video.
     */
    public static void displayAlbumArtBackground(int generation, Bitmap albumArt) {
        if (albumArt == null) return;
        VideoUpdateListener engine;
        boolean videoAlreadySelected;
        boolean playingNow;
        synchronized (STATE_LOCK) {
            if (generation != sCurrentGeneration) {
                Log.d(TAG, "Ignoring stale album art for gen=" + generation + " (current=" + sCurrentGeneration + ")");
                return;
            }
            sCurrentAlbumArt = albumArt;
            videoAlreadySelected = (sCurrentVideoPath != null);
            playingNow = sIsMediaPlaying;
            engine = sActiveEngine;
        }
        if (videoAlreadySelected) {
            Log.d(TAG, "Cached artwork for gen=" + generation + " (canvas video already active)");
            return;
        }
        Log.i(TAG, "Displaying album art background (gen=" + generation + ", playing=" + playingNow + ", " + albumArt.getWidth() + "x" + albumArt.getHeight() + ")");
        if (engine != null) {
            engine.onAlbumArtAvailable(generation, albumArt);
        }
    }

    /**
     * Restores idle wallpaper for the current track if Canvas isn't available and Album Art fallback is disabled.
     */
    public static void clearToIdleForTrack(int generation) {
        VideoUpdateListener engine;
        synchronized (STATE_LOCK) {
            if (generation != sCurrentGeneration) {
                return;
            }
            sCurrentVideoPath = null;
            sCurrentAlbumArt = null;
            engine = sActiveEngine;
        }
        Log.d(TAG, "Clearing media to idle for gen=" + generation);
        if (engine != null) {
            engine.onClearMediaToIdle(generation);
        }
    }

    public static void clearActiveVideo() {
        VideoUpdateListener engine;
        synchronized (STATE_LOCK) {
            cancelPendingPauseLocked();
            sCurrentVideoPath = null;
            sCurrentAlbumArt = null;
            sIsMediaPlaying = false;
            engine = sActiveEngine;
        }
        Log.d(TAG, "Clearing active canvas. Restoring idle wallpaper.");
        if (engine != null) {
            engine.onPlaybackPaused();
        }
    }

    public static void notifyPlaybackState(boolean isPlaying) {
        if (isPlaying) {
            VideoUpdateListener engine;
            boolean wasPlaying;
            synchronized (STATE_LOCK) {
                cancelPendingPauseLocked();
                wasPlaying = sIsMediaPlaying;
                sIsMediaPlaying = true;
                engine = sActiveEngine;
            }
            if (!wasPlaying && engine != null) {
                engine.onPlaybackResumed();
            }
        } else {
            synchronized (STATE_LOCK) {
                if (sPendingPauseRunnable == null) {
                    sPendingPauseRunnable = () -> {
                        VideoUpdateListener engine;
                        synchronized (STATE_LOCK) {
                            sPendingPauseRunnable = null;
                            sIsMediaPlaying = false;
                            engine = sActiveEngine;
                        }
                        Log.d(TAG, "Debounced pause triggered");
                        if (engine != null) {
                            engine.onPlaybackPaused();
                        }
                    };
                    sMainHandler.postDelayed(sPendingPauseRunnable, PAUSE_DEBOUNCE_MS);
                }
            }
        }
    }

    @Override
    public Engine onCreateEngine() {
        return new CanvasWallpaperEngine();
    }

    private class CanvasWallpaperEngine extends Engine implements VideoUpdateListener {
        private GLVideoWallpaperRenderer mRenderer;
        private CanvasScreenTimeoutManager mTimeoutManager;
        private boolean mEngineVisible = false;
        private boolean mLastTimeoutCanvasActive = false;

        private void syncTimeoutState(boolean forceResetOnVisible) {
            if (mTimeoutManager == null) return;
            if (mEngineVisible) {
                boolean isPlaybackOrCanvasActive;
                synchronized (STATE_LOCK) {
                    boolean keepAwake = CanvasScreenTimeoutManager.isKeepScreenAwakeEnabled(getApplicationContext());
                    isPlaybackOrCanvasActive = sIsMediaPlaying
                            && (keepAwake || sCurrentVideoPath != null || sCurrentAlbumArt != null);
                }
                if (forceResetOnVisible || isPlaybackOrCanvasActive != mLastTimeoutCanvasActive) {
                    mLastTimeoutCanvasActive = isPlaybackOrCanvasActive;
                    mTimeoutManager.onLockscreenBecameVisible(isPlaybackOrCanvasActive);
                }
            } else {
                mLastTimeoutCanvasActive = false;
                mTimeoutManager.onLockscreenBecameInvisible();
            }
        }

        @Override
        public void onCreate(SurfaceHolder surfaceHolder) {
            super.onCreate(surfaceHolder);
            sActiveEngine = this;
            mRenderer = new GLVideoWallpaperRenderer(getApplicationContext());
            mTimeoutManager = new CanvasScreenTimeoutManager(getApplicationContext());
            Log.d(TAG, "Wallpaper Engine created with OpenGL ES 2.0");
        }

        @Override
        public void onDestroy() {
            super.onDestroy();
            if (sActiveEngine == this) {
                sActiveEngine = null;
            }
            if (mTimeoutManager != null) {
                mTimeoutManager.onLockscreenBecameInvisible();
                mTimeoutManager = null;
            }
            if (mRenderer != null) {
                mRenderer.onDestroy();
                mRenderer = null;
            }
            Log.d(TAG, "Wallpaper Engine destroyed");
        }

        @Override
        public void onSurfaceCreated(SurfaceHolder holder) {
            super.onSurfaceCreated(holder);
            Log.d(TAG, "Surface created");
            if (mRenderer != null) {
                mRenderer.onSurfaceCreated(holder);
                int gen;
                boolean playing;
                String videoPath;
                Bitmap art;
                synchronized (STATE_LOCK) {
                    gen = sCurrentGeneration;
                    playing = sIsMediaPlaying;
                    videoPath = sCurrentVideoPath;
                    art = sCurrentAlbumArt;
                }
                if (gen > 0 && (videoPath != null || art != null)) {
                    mRenderer.onTrackChanged(gen, art, playing);
                    if (videoPath != null) {
                        mRenderer.playActiveCanvasVideo(gen, videoPath);
                    }
                }
            }
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            Log.d(TAG, "Surface changed: " + width + "x" + height);
            if (mRenderer != null) {
                mRenderer.onSurfaceChanged(width, height);
            }
        }

        @Override
        public void onVisibilityChanged(boolean visible) {
            super.onVisibilityChanged(visible);
            mEngineVisible = visible;
            Log.d(TAG, "Visibility changed: " + visible);
            if (mRenderer != null) {
                mRenderer.onVisibilityChanged(visible);
            }
            syncTimeoutState(true);
        }

        @Override
        public void onTrackChanged(int generation, Bitmap initialAlbumArt, boolean isPlaying) {
            if (mRenderer != null) {
                mRenderer.onTrackChanged(generation, initialAlbumArt, isPlaying);
            }
            syncTimeoutState(true);
        }

        @Override
        public void onNewVideoAvailable(int generation, String videoPath) {
            Log.i(TAG, "New active video requested (gen=" + generation + "): " + videoPath);
            if (mRenderer != null) {
                mRenderer.playActiveCanvasVideo(generation, videoPath);
            }
            syncTimeoutState(false);
        }

        @Override
        public void onAlbumArtAvailable(int generation, Bitmap albumArt) {
            if (mRenderer != null) {
                mRenderer.displayAlbumArt(generation, albumArt);
            }
            syncTimeoutState(false);
        }

        @Override
        public void onClearMediaToIdle(int generation) {
            if (mRenderer != null) {
                mRenderer.clearMediaToIdle(generation);
            }
            syncTimeoutState(false);
        }

        @Override
        public void onPlaybackPaused() {
            Log.d(TAG, "Playback paused -> Restoring idle live wallpaper");
            if (mRenderer != null) {
                mRenderer.pausePlayback();
            }
            syncTimeoutState(false);
        }

        @Override
        public void onPlaybackResumed() {
            Log.d(TAG, "Playback resumed");
            if (mRenderer != null) {
                mRenderer.resumePlayback();
            }
            syncTimeoutState(true);
        }

        @Override
        public void onWallpaperChanged() {
            Log.d(TAG, "Wallpaper changed -> Reloading idle configuration");
            if (mRenderer != null) {
                mRenderer.reloadIdleConfiguration();
            }
        }

        @Override
        public void onOverlayUpdateNeeded() {
            if (mRenderer != null) {
                mRenderer.requestOverlayRedraw();
            }
        }

        @Override
        public void onTimeoutConfigChanged() {
            syncTimeoutState(true);
        }
    }
}
