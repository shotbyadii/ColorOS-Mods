package com.odialer.lockvideocover;

import android.app.Notification;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class MediaPlaybackMonitorService extends NotificationListenerService {
    private static final String TAG = "MediaMonitorService";
    public static final String ACTION_STATUS_UPDATE = "com.odialer.lockvideocover.STATUS_UPDATE";
    public static final String EXTRA_TITLE = "extra_title";
    public static final String EXTRA_ARTIST = "extra_artist";
    public static final String EXTRA_STATUS = "extra_status";

    public static volatile String sCurrentTitle = null;
    public static volatile String sCurrentArtist = null;
    public static volatile String sCurrentStatus = null;
    private static volatile MediaPlaybackMonitorService sInstance = null;

    private MediaSessionManager mSessionManager;
    private MediaController mActiveController;
    private BroadcastReceiver mSimReceiver;
    private AudioManager.AudioPlaybackCallback mAudioCallback;

    // Authoritative generation counter to discard any stale async canvas/artwork callbacks
    private final AtomicInteger mTrackGeneration = new AtomicInteger(0);
    private String mLastTrackKey = "";
    private String mLastCleanTitle = "";
    private String mLastArtUri = "";
    private long mLastArtFingerprint = 0L;
    private long mLastMetaBitmapFingerprint = 0L;
    private boolean mHasHiResWebArt = false;
    private boolean mCanvasResolvedForCurrentGen = false;
    private Bitmap mLastExtractedAlbumArt = null;

    private volatile int mActiveArtFetchGen = -1;
    private volatile String mActiveArtFetchUri = "";

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /**
     * Re-evaluates active media sessions and refreshes wallpaper/cover state immediately
     * (e.g., when user toggles Engine ON/OFF or Album Art Fallback ON/OFF in Settings).
     */
    public static void requestResync() {
        MediaPlaybackMonitorService inst = sInstance;
        if (inst == null) return;
        inst.mHandler.post(() -> {
            if (!isInjectionEnabled(inst)) {
                inst.detachCurrentController();
                inst.mLastTrackKey = "";
                inst.broadcastStatus(
                        sCurrentTitle != null ? sCurrentTitle : "Engine Paused",
                        sCurrentArtist != null ? sCurrentArtist : "",
                        "Engine paused");
                LockscreenWallpaperService.clearActiveVideo();
                LockscreenWallpaperService.notifyTimeoutSettingsChanged();
                return;
            }
            inst.mLastTrackKey = ""; // Force full re-evaluation for active track
            if (inst.mSessionManager != null) {
                ComponentName cn = new ComponentName(inst, MediaPlaybackMonitorService.class);
                try {
                    inst.evaluateActiveSession(inst.mSessionManager.getActiveSessions(cn));
                } catch (SecurityException ignored) {}
            }
            LockscreenWallpaperService.notifyTimeoutSettingsChanged();
        });
    }

    public static class PlaybackSnapshot {
        public String title = "";
        public String artist = "";
        public long durationMs = 0;
        public long positionMs = 0;
        public long lastPositionUpdateTime = 0;
        public float playbackSpeed = 0f;
        public boolean isPlaying = false;
        public boolean isExplicit = false;
        public String packageName = "com.music.bitchord";
    }

    private static final PlaybackSnapshot sSnapshot = new PlaybackSnapshot();

    public static synchronized PlaybackSnapshot getPlaybackSnapshot() {
        if (sInstance != null && sInstance.mActiveController != null) {
            try {
                MediaMetadata meta = sInstance.mActiveController.getMetadata();
                if (meta != null) {
                    sSnapshot.durationMs = meta.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    sSnapshot.title = meta.getString(MediaMetadata.METADATA_KEY_TITLE);
                    sSnapshot.artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST);
                }
                PlaybackState state = sInstance.mActiveController.getPlaybackState();
                if (state != null) {
                    sSnapshot.positionMs = state.getPosition();
                    sSnapshot.lastPositionUpdateTime = state.getLastPositionUpdateTime();
                    sSnapshot.playbackSpeed = state.getPlaybackSpeed();
                    sSnapshot.isPlaying = isPlayingOrBuffering(state);
                }
                sSnapshot.packageName = sInstance.mActiveController.getPackageName();
            } catch (Throwable ignored) {}
        }
        return sSnapshot;
    }

    public static boolean isTopGradientBlendEnabled(Context context) {
        return context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .getBoolean("top_gradient_blend", true);
    }

    public static void setTopGradientBlendEnabled(Context context, boolean enabled) {
        context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("top_gradient_blend", enabled).apply();
    }

    public static int getTopGradientRevealPercent(Context context) {
        int val = context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .getInt("top_gradient_reveal_percent", 35);
        return Math.max(10, Math.min(70, val));
    }

    public static void setTopGradientRevealPercent(Context context, int percent) {
        int clamped = Math.max(10, Math.min(70, percent));
        context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .edit().putInt("top_gradient_reveal_percent", clamped).apply();
    }

    public static boolean isNowPlayingCardEnabled(Context context) {
        return context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .getBoolean("now_playing_card_enabled", true);
    }

    public static void setNowPlayingCardEnabled(Context context, boolean enabled) {
        context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("now_playing_card_enabled", enabled).apply();
    }

    public static boolean isWakeOnTrackChangeEnabled(Context context) {
        return context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .getBoolean("wake_on_track_change", true);
    }

    public static void setWakeOnTrackChangeEnabled(Context context, boolean enabled) {
        context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("wake_on_track_change", enabled).apply();
    }

    public static boolean isInjectionEnabled(Context context) {
        return context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .getBoolean("injection_enabled", true);
    }

    public static void setInjectionEnabled(Context context, boolean enabled) {
        context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("injection_enabled", enabled).apply();
    }

    public static boolean isAlbumArtOnNoCanvasEnabled(Context context) {
        return context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .getBoolean("album_art_on_no_canvas", true);
    }

    public static void setAlbumArtOnNoCanvasEnabled(Context context, boolean enabled) {
        context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("album_art_on_no_canvas", enabled).apply();
    }

    private final MediaController.Callback mControllerCallback = new MediaController.Callback() {
        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            handleMetadataChange(metadata);
            PlaybackQualityOverlay.checkStreamUpgrade(MediaPlaybackMonitorService.this);
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            if (state != null) {
                boolean isPlaying = isPlayingOrBuffering(state);
                LockscreenWallpaperService.notifyPlaybackState(isPlaying);
                if (isPlaying) {
                    PlaybackQualityOverlay.checkStreamUpgrade(MediaPlaybackMonitorService.this);
                    if (mActiveController != null && (mLastTrackKey.isEmpty())) {
                        handleMetadataChange(mActiveController.getMetadata());
                    }
                }
            }
        }

        @Override
        public void onSessionEvent(String event, Bundle extras) {
            PlaybackQualityOverlay.checkStreamUpgrade(MediaPlaybackMonitorService.this);
        }

        @Override
        public void onExtrasChanged(Bundle extras) {
            PlaybackQualityOverlay.checkStreamUpgrade(MediaPlaybackMonitorService.this);
        }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener mSessionsChangedListener =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> controllers) {
                    evaluateActiveSession(controllers);
                }
            };

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        sInstance = this;
        Log.d(TAG, "NotificationListener connected");

        IntentFilter simFilter = new IntentFilter("com.odialer.lockvideocover.SIMULATE_TRACK");
        mSimReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String title = intent.getStringExtra("title");
                String artist = intent.getStringExtra("artist");
                if (title != null && !title.trim().isEmpty()) {
                    processTrack(title, artist != null ? artist : "", null, null, null, true);
                }
            }
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(mSimReceiver, simFilter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(mSimReceiver, simFilter);
        }

        mSessionManager = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
        if (mSessionManager != null) {
            ComponentName componentName = new ComponentName(this, MediaPlaybackMonitorService.class);
            try {
                mSessionManager.addOnActiveSessionsChangedListener(mSessionsChangedListener, componentName);
                evaluateActiveSession(mSessionManager.getActiveSessions(componentName));
            } catch (SecurityException e) {
                Log.e(TAG, "SecurityException registering session listener: " + e.getMessage());
            }
        }

        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            try {
                mAudioCallback = new AudioManager.AudioPlaybackCallback() {
                    @Override
                    public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                        boolean changed = PlaybackQualityOverlay.updateFromPlaybackConfigs(configs);
                        if (changed) {
                            LockscreenWallpaperService.requestOverlayRedraw();
                        }
                    }
                };
                am.registerAudioPlaybackCallback(mAudioCallback, mHandler);
                Log.d(TAG, "AudioPlaybackCallback registered for real-time codec updates");
            } catch (Throwable t) {
                Log.w(TAG, "Could not register AudioPlaybackCallback: " + t.getMessage());
            }
        }
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        if (mSessionManager != null) {
            try {
                mSessionManager.removeOnActiveSessionsChangedListener(mSessionsChangedListener);
            } catch (Throwable ignored) {}
        }
        detachCurrentController();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        boolean isSupportedMediaApp = "com.music.bitchord".equals(pkg) ||
                "com.spotify.music".equals(pkg) ||
                "com.apple.android.music".equals(pkg) ||
                "com.google.android.apps.youtube.music".equals(pkg);
        if (!isSupportedMediaApp) return;

        // Re-evaluate sessions first so MediaSession stays authoritative
        if (mSessionManager != null) {
            ComponentName componentName = new ComponentName(this, MediaPlaybackMonitorService.class);
            try {
                evaluateActiveSession(mSessionManager.getActiveSessions(componentName));
            } catch (SecurityException ignored) {}
        }

        // Only use notification bitmap/title if MediaSession metadata is missing or lacked artwork for the SAME track
        Notification n = sbn.getNotification();
        if (n != null && n.extras != null) {
            CharSequence titleCS = n.extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence textCS = n.extras.getCharSequence(Notification.EXTRA_TEXT);
            Bitmap notifArt = extractNotificationBitmap(n);

            if (mActiveController == null || mActiveController.getMetadata() == null) {
                if (titleCS != null && titleCS.length() > 0) {
                    processTrack(titleCS.toString(), textCS != null ? textCS.toString() : "", null, notifArt, null);
                }
            } else if (notifArt != null && titleCS != null && cleanNoise(titleCS.toString()).equalsIgnoreCase(mLastCleanTitle)) {
                int gen = mTrackGeneration.get();
                if (!mCanvasResolvedForCurrentGen && mLastExtractedAlbumArt == null && isAlbumArtOnNoCanvasEnabled(this)) {
                    mLastExtractedAlbumArt = notifArt;
                    mLastArtFingerprint = fingerprintBitmap(notifArt);
                    LockscreenWallpaperService.displayAlbumArtBackground(gen, notifArt);
                }
            }
        }

        PlaybackQualityOverlay.checkStreamUpgrade(this);
    }

    private Bitmap extractNotificationBitmap(Notification n) {
        if (n == null || n.extras == null) return null;
        try {
            if (n.extras.containsKey(Notification.EXTRA_PICTURE)) {
                Object pic = n.extras.get(Notification.EXTRA_PICTURE);
                if (pic instanceof Bitmap) return (Bitmap) pic;
                if (pic instanceof android.graphics.drawable.Icon) return iconToBitmap((android.graphics.drawable.Icon) pic);
            }
            if (n.extras.containsKey(Notification.EXTRA_LARGE_ICON)) {
                Object iconObj = n.extras.get(Notification.EXTRA_LARGE_ICON);
                if (iconObj instanceof Bitmap) return (Bitmap) iconObj;
                if (iconObj instanceof android.graphics.drawable.Icon) return iconToBitmap((android.graphics.drawable.Icon) iconObj);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error extracting notification bitmap: " + t.getMessage());
        }
        return null;
    }

    private Bitmap iconToBitmap(android.graphics.drawable.Icon icon) {
        if (icon == null) return null;
        try {
            android.graphics.drawable.Drawable d = icon.loadDrawable(this);
            if (d == null) return null;
            if (d instanceof android.graphics.drawable.BitmapDrawable) {
                return ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
            }
            int w = Math.max(1, d.getIntrinsicWidth());
            int h = Math.max(1, d.getIntrinsicHeight());
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(b);
            d.setBounds(0, 0, w, h);
            d.draw(c);
            return b;
        } catch (Throwable t) {
            Log.w(TAG, "Error converting icon to bitmap: " + t.getMessage());
            return null;
        }
    }

    private void evaluateActiveSession(List<MediaController> controllers) {
        if (!isInjectionEnabled(this)) {
            detachCurrentController();
            LockscreenWallpaperService.notifyPlaybackState(false);
            return;
        }

        List<MediaController> validControllers = new ArrayList<>();
        if (controllers != null) {
            for (MediaController c : controllers) {
                if (c != null && !getPackageName().equals(c.getPackageName())) {
                    validControllers.add(c);
                }
            }
        }

        if (validControllers.isEmpty()) {
            detachCurrentController();
            LockscreenWallpaperService.notifyPlaybackState(false);
            return;
        }

        MediaController target = null;

        // 1. Prioritize any ACTUALLY PLAYING session (preferring BitChord if multiple are playing)
        for (MediaController c : validControllers) {
            if (isPlayingOrBuffering(c.getPlaybackState())) {
                if ("com.music.bitchord".equals(c.getPackageName())) {
                    target = c;
                    break;
                }
                if (target == null) {
                    target = c;
                }
            }
        }

        // 2. If none are currently playing, keep active controller if still valid, else BitChord, else first with metadata
        if (target == null && mActiveController != null) {
            for (MediaController c : validControllers) {
                if (c.getSessionToken().equals(mActiveController.getSessionToken())) {
                    target = c;
                    break;
                }
            }
        }
        if (target == null) {
            for (MediaController c : validControllers) {
                if ("com.music.bitchord".equals(c.getPackageName()) && c.getMetadata() != null) {
                    target = c;
                    break;
                }
            }
        }
        if (target == null) {
            for (MediaController c : validControllers) {
                if (c.getMetadata() != null) {
                    target = c;
                    break;
                }
            }
        }
        if (target == null) {
            target = validControllers.get(0);
        }

        boolean controllerChanged = (mActiveController == null || !mActiveController.getSessionToken().equals(target.getSessionToken()));
        if (controllerChanged) {
            detachCurrentController();
            mActiveController = target;
            mActiveController.registerCallback(mControllerCallback, mHandler);
            Log.i(TAG, "Attached to active media session: " + mActiveController.getPackageName());
        }

        handleMetadataChange(mActiveController.getMetadata());
        PlaybackState state = mActiveController.getPlaybackState();
        if (state != null) {
            LockscreenWallpaperService.notifyPlaybackState(isPlayingOrBuffering(state));
        }
    }

    private static boolean isPlayingOrBuffering(PlaybackState state) {
        if (state == null) return false;
        int s = state.getState();
        return s == PlaybackState.STATE_PLAYING ||
               s == PlaybackState.STATE_BUFFERING ||
               s == PlaybackState.STATE_CONNECTING ||
               s == PlaybackState.STATE_SKIPPING_TO_NEXT ||
               s == PlaybackState.STATE_SKIPPING_TO_PREVIOUS ||
               s == PlaybackState.STATE_FAST_FORWARDING ||
               s == PlaybackState.STATE_REWINDING;
    }

    private void detachCurrentController() {
        if (mActiveController != null) {
            try {
                mActiveController.unregisterCallback(mControllerCallback);
            } catch (Throwable ignored) {}
            mActiveController = null;
        }
    }

    private void handleMetadataChange(MediaMetadata metadata) {
        if (metadata == null) return;
        String title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE);
        String artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST);
        String album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM);

        Bitmap art = extractArtworkFromMetadata(metadata);
        if (art == null && title != null && cleanNoise(title).equalsIgnoreCase(mLastCleanTitle)) {
            art = findAlbumArtFromActiveNotifications(title);
        }

        processTrack(title, artist, album, art, metadata);
    }

    private String extractArtUri(MediaMetadata metadata) {
        if (metadata == null) return null;
        String uriStr = null;
        if (metadata.getDescription() != null && metadata.getDescription().getIconUri() != null) {
            uriStr = metadata.getDescription().getIconUri().toString();
        }
        if (uriStr == null) uriStr = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
        if (uriStr == null) uriStr = metadata.getString(MediaMetadata.METADATA_KEY_ART_URI);
        if (uriStr == null) uriStr = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI);
        return uriStr;
    }

    private Bitmap extractArtworkFromMetadata(MediaMetadata metadata) {
        if (metadata == null) return null;
        Bitmap art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (art == null) art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (art == null && metadata.getDescription() != null) {
            art = metadata.getDescription().getIconBitmap();
        }
        if (art != null) return art;

        String uriStr = extractArtUri(metadata);
        if (uriStr != null && (uriStr.startsWith("content://") || uriStr.startsWith("android.resource://"))) {
            try (InputStream is = getContentResolver().openInputStream(Uri.parse(uriStr))) {
                art = BitmapFactory.decodeStream(is);
                if (art != null) {
                    Log.i(TAG, "Loaded album art from local content URI: " + uriStr);
                    return art;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed reading local URI: " + t.getMessage());
            }
        }
        return null;
    }

    private void fetchArtworkFallbackAsync(String title, String artist, String uriStr, int gen) {
        final String safeUri = (uriStr != null) ? uriStr : "";
        if (gen == mActiveArtFetchGen && safeUri.equals(mActiveArtFetchUri)) {
            return; // Avoid duplicate downloads for the same generation & URI
        }
        mActiveArtFetchGen = gen;
        mActiveArtFetchUri = safeUri;

        new Thread(() -> {
            if (gen != mTrackGeneration.get()) return;
            Bitmap resolved = null;

            if (uriStr != null && (uriStr.startsWith("http://") || uriStr.startsWith("https://"))) {
                try {
                    String hiResUrl = uriStr.replaceAll("=w\\d+-h\\d+", "=w1400-h1400");
                    URL u = new URL(hiResUrl);
                    HttpURLConnection conn = (HttpURLConnection) u.openConnection();
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0");
                    conn.setConnectTimeout(4500);
                    conn.setReadTimeout(4500);
                    if (conn.getResponseCode() == 200) {
                        try (InputStream is = conn.getInputStream()) {
                            resolved = BitmapFactory.decodeStream(is);
                            if (resolved != null) {
                                Log.i(TAG, "Downloaded artwork from HTTP URI (gen=" + gen + "): " + resolved.getWidth() + "x" + resolved.getHeight());
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Error downloading art URI: " + t.getMessage());
                }
            }

            if (gen != mTrackGeneration.get()) return;

            if (resolved == null) {
                resolved = findAlbumArtFromActiveNotifications(title);
            }

            boolean fromWebHiRes = false;
            if (resolved == null || resolved.getWidth() < 600) {
                Bitmap hiRes = AlbumArtAestheticFraming.fetchHighResArtFromWeb(title, artist);
                if (hiRes != null) {
                    resolved = hiRes;
                    fromWebHiRes = true;
                }
            }

            if (gen != mTrackGeneration.get() || resolved == null) return;

            final Bitmap finalArt = resolved;
            final boolean isHiRes = fromWebHiRes || (finalArt.getWidth() >= 800);
            mHandler.post(() -> {
                if (gen != mTrackGeneration.get()) return;
                long fp = fingerprintBitmap(finalArt);
                if (mLastExtractedAlbumArt == null || finalArt.getWidth() > mLastExtractedAlbumArt.getWidth() || (!mHasHiResWebArt && fp != mLastArtFingerprint)) {
                    mLastExtractedAlbumArt = finalArt;
                    mLastArtFingerprint = fp;
                    if (isHiRes) mHasHiResWebArt = true;
                    if (isAlbumArtOnNoCanvasEnabled(MediaPlaybackMonitorService.this) && !mCanvasResolvedForCurrentGen) {
                        Log.i(TAG, "Applied async artwork (gen=" + gen + "): " + title);
                        LockscreenWallpaperService.displayAlbumArtBackground(gen, finalArt);
                    }
                }
            });
        }).start();
    }

    private Bitmap findAlbumArtFromActiveNotifications(String expectedTitle) {
        try {
            String targetPkg = (mActiveController != null) ? mActiveController.getPackageName() : null;
            String expectedClean = expectedTitle != null ? cleanNoise(expectedTitle) : "";
            StatusBarNotification[] sbns = getActiveNotifications();
            if (sbns != null) {
                for (StatusBarNotification sbn : sbns) {
                    if (sbn == null || sbn.getNotification() == null || sbn.getNotification().extras == null) continue;
                    String pkg = sbn.getPackageName();
                    boolean matchesPkg = (targetPkg != null && targetPkg.equals(pkg))
                            || (pkg != null && (pkg.contains("bitchord") || pkg.contains("spotify") || pkg.contains("youtube.music")));
                    if (!matchesPkg) continue;

                    CharSequence t = sbn.getNotification().extras.getCharSequence(Notification.EXTRA_TITLE);
                    if (t != null && !expectedClean.isEmpty() && !cleanNoise(t.toString()).equalsIgnoreCase(expectedClean)) {
                        continue; // Never steal artwork from a different/older song notification!
                    }
                    Bitmap notifArt = extractNotificationBitmap(sbn.getNotification());
                    if (notifArt != null) {
                        return notifArt;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void wakeScreenIfOff() {
        if (!isWakeOnTrackChangeEnabled(this)) return;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                Log.i(TAG, "Phone screen is off during song shift -> Waking screen now");
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock wakeLock = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE,
                        "LockVideoCover:TrackShiftWake"
                );
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(3000);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to wake screen on track shift: " + t.getMessage());
        }
    }

    private void processTrack(String rawTitle, String rawArtist, String album, Bitmap art, MediaMetadata metadata) {
        processTrack(rawTitle, rawArtist, album, art, metadata, false);
    }

    private void processTrack(String rawTitle, String rawArtist, String album, Bitmap art, MediaMetadata metadata, boolean forcePlaying) {
        if (rawTitle == null || rawTitle.trim().isEmpty()) return;

        final String cleanTitle = cleanNoise(rawTitle);
        final String cleanArtist = (rawArtist != null) ? cleanNoise(rawArtist) : "";
        final String trackKey = (cleanTitle + "_" + cleanArtist).trim();
        final String artUri = extractArtUri(metadata);

        boolean hadPrevTrack = !mLastTrackKey.isEmpty();
        boolean isNewTrack = !trackKey.equalsIgnoreCase(mLastTrackKey);

        if (!isNewTrack) {
            // Same track: check if metadata brought a genuinely new cover (ignore repeat pings of the exact same thumbnail!)
            final int gen = mTrackGeneration.get();
            if (art != null) {
                long metaFp = fingerprintBitmap(art);
                boolean metaActuallyChanged = (metaFp != mLastMetaBitmapFingerprint);
                mLastMetaBitmapFingerprint = metaFp;

                boolean shouldUpgrade = (mLastExtractedAlbumArt == null)
                        || (metaActuallyChanged && !mHasHiResWebArt)
                        || (art.getWidth() > mLastExtractedAlbumArt.getWidth());

                if (shouldUpgrade) {
                    mLastExtractedAlbumArt = art;
                    mLastArtFingerprint = metaFp;
                    mLastArtUri = (artUri != null) ? artUri : mLastArtUri;
                    if (art.getWidth() >= 800) mHasHiResWebArt = true;
                    Log.i(TAG, "Cover updated on same track (gen=" + gen + ", " + art.getWidth() + "x" + art.getHeight() + ")");
                    if (isAlbumArtOnNoCanvasEnabled(this) && !mCanvasResolvedForCurrentGen) {
                        LockscreenWallpaperService.displayAlbumArtBackground(gen, art);
                    }
                    if (art.getWidth() < 600 && !mHasHiResWebArt && isAlbumArtOnNoCanvasEnabled(this)) {
                        fetchArtworkFallbackAsync(cleanTitle, cleanArtist, artUri, gen);
                    }
                }
            } else if (artUri != null && !artUri.equals(mLastArtUri) && isAlbumArtOnNoCanvasEnabled(this)) {
                mLastArtUri = artUri;
                fetchArtworkFallbackAsync(cleanTitle, cleanArtist, artUri, gen);
            }
            return;
        }

        // --- BRAND NEW TRACK ---
        final int gen = mTrackGeneration.incrementAndGet();
        mLastTrackKey = trackKey;
        mLastCleanTitle = cleanTitle;
        mLastArtUri = (artUri != null) ? artUri : "";
        mLastExtractedAlbumArt = art;
        mLastArtFingerprint = fingerprintBitmap(art);
        mLastMetaBitmapFingerprint = mLastArtFingerprint;
        mHasHiResWebArt = (art != null && art.getWidth() >= 800);
        mCanvasResolvedForCurrentGen = false;

        boolean playingNow = forcePlaying || (mActiveController == null) || isPlayingOrBuffering(mActiveController.getPlaybackState());
        boolean artFallbackEnabled = isAlbumArtOnNoCanvasEnabled(this);

        Log.i(TAG, "Track changed (gen=" + gen + ", playing=" + playingNow + ") -> Title: " + rawTitle + " | Artist: " + rawArtist);

        if (playingNow && hadPrevTrack) {
            wakeScreenIfOff();
        }

        String activePkg = (mActiveController != null) ? mActiveController.getPackageName() : "com.music.bitchord";
        PlaybackQualityOverlay.notifyTrackStarted(cleanTitle, cleanArtist, activePkg);
        PlaybackQualityOverlay.resetLyricAnimation();
        PlaybackQualityOverlay.checkStreamUpgrade(this);
        scheduleQualitySyncChecks(gen);

        long duration = (metadata != null) ? metadata.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0;
        SyncedLyricsManager.prepareLyricsForTrack(cleanTitle, cleanArtist, duration);

        // Atomically tell WallpaperService that a new track started:
        // Immediately stops any old Canvas video and shows available new Cover right now!
        LockscreenWallpaperService.beginTrack(gen, artFallbackEnabled ? art : null, playingNow);

        // Immediately start async artwork resolution IN PARALLEL if art is missing, HTTP URI, or low-res
        if (artFallbackEnabled && (art == null || art.getWidth() < 600)) {
            fetchArtworkFallbackAsync(cleanTitle, cleanArtist, artUri, gen);
        }

        broadcastStatus(rawTitle, rawArtist, "Checking local cache...");

        // 1. Check disk cache synchronously (instant!)
        File cached = CanvasCacheManager.getCachedFileForTrack(this, trackKey);
        if (cached != null) {
            mCanvasResolvedForCurrentGen = true;
            Log.d(TAG, "Loaded canvas from cache (gen=" + gen + "): " + cached.getAbsolutePath());
            broadcastStatus(rawTitle, rawArtist, "Playing cached canvas");
            LockscreenWallpaperService.updateActiveVideo(gen, cached.getAbsolutePath());
            return;
        }

        broadcastStatus(rawTitle, rawArtist, "Resolving Spotify Canvas...");

        // 2. Query Spotify Canvas (guarded strictly by gen)
        SpotifyCanvasScraper.resolveCanvas(this, cleanTitle, cleanArtist, album, new SpotifyCanvasScraper.CanvasResultCallback() {
            @Override
            public void onSuccess(String videoUrl, String trackUri) {
                if (gen != mTrackGeneration.get()) return;
                broadcastStatus(rawTitle, rawArtist, "Downloading Spotify Canvas...");
                File downloaded = CanvasCacheManager.downloadAndCache(MediaPlaybackMonitorService.this, videoUrl, trackKey);
                if (gen != mTrackGeneration.get()) return;
                if (downloaded != null) {
                    mCanvasResolvedForCurrentGen = true;
                    broadcastStatus(rawTitle, rawArtist, "Playing Spotify Canvas");
                    LockscreenWallpaperService.updateActiveVideo(gen, downloaded.getAbsolutePath());
                } else {
                    tryAppleMusicFallback(cleanTitle, cleanArtist, rawTitle, rawArtist, trackKey, gen);
                }
            }

            @Override
            public void onNoCanvas() {
                if (gen != mTrackGeneration.get()) return;
                tryAppleMusicFallback(cleanTitle, cleanArtist, rawTitle, rawArtist, trackKey, gen);
            }

            @Override
            public void onError(String message) {
                if (gen != mTrackGeneration.get()) return;
                tryAppleMusicFallback(cleanTitle, cleanArtist, rawTitle, rawArtist, trackKey, gen);
            }
        });
    }

    private void tryAppleMusicFallback(String searchTitle, String searchArtist, String displayTitle,
                                       String displayArtist, String trackKey, int gen) {
        if (gen != mTrackGeneration.get()) return;
        broadcastStatus(displayTitle, displayArtist, "Searching Apple Music motion art...");
        AppleMusicCanvasScraper.resolveCanvas(searchTitle, searchArtist, new AppleMusicCanvasScraper.AppleCanvasCallback() {
            @Override
            public void onSuccess(String videoUrl) {
                if (gen != mTrackGeneration.get()) return;
                broadcastStatus(displayTitle, displayArtist, "Downloading Apple Music artwork...");
                File downloaded = CanvasCacheManager.downloadAndCache(MediaPlaybackMonitorService.this, videoUrl, trackKey);
                if (gen != mTrackGeneration.get()) return;
                if (downloaded != null) {
                    mCanvasResolvedForCurrentGen = true;
                    broadcastStatus(displayTitle, displayArtist, "Playing Apple Music Artwork");
                    LockscreenWallpaperService.updateActiveVideo(gen, downloaded.getAbsolutePath());
                } else {
                    onFallbackNoCanvas(displayTitle, displayArtist, gen);
                }
            }

            @Override
            public void onNoCanvas() {
                if (gen != mTrackGeneration.get()) return;
                onFallbackNoCanvas(displayTitle, displayArtist, gen);
            }
        });
    }

    private void onFallbackNoCanvas(String displayTitle, String displayArtist, int gen) {
        if (gen != mTrackGeneration.get()) return;

        if (isAlbumArtOnNoCanvasEnabled(this)) {
            Log.i(TAG, "No canvas for track '" + displayTitle + "' (gen=" + gen + "). Ensuring album art is active.");
            broadcastStatus(displayTitle, displayArtist, "Album art background active (no canvas)");
            if (mLastExtractedAlbumArt != null) {
                LockscreenWallpaperService.displayAlbumArtBackground(gen, mLastExtractedAlbumArt);
            } else {
                fetchArtworkFallbackAsync(displayTitle, displayArtist, mLastArtUri, gen);
            }
        } else {
            Log.i(TAG, "No canvas for track '" + displayTitle + "' (gen=" + gen + "). Restoring idle background.");
            broadcastStatus(displayTitle, displayArtist, "No canvas (idle wallpaper active)");
            LockscreenWallpaperService.clearToIdleForTrack(gen);
        }
    }

    private void scheduleQualitySyncChecks(final int gen) {
        long[] delays = { 400L, 1200L, 2500L };
        for (long delay : delays) {
            mHandler.postDelayed(() -> {
                if (gen == mTrackGeneration.get()) {
                    PlaybackQualityOverlay.checkStreamUpgrade(MediaPlaybackMonitorService.this);
                }
            }, delay);
        }
    }

    private static long fingerprintBitmap(Bitmap b) {
        if (b == null || b.isRecycled()) return 0L;
        int w = b.getWidth();
        int h = b.getHeight();
        if (w <= 0 || h <= 0) return 0L;
        long hash = w * 31L + h;
        int[] xs = { w / 4, w / 2, (w * 3) / 4 };
        int[] ys = { h / 4, h / 2, (h * 3) / 4 };
        for (int x : xs) {
            for (int y : ys) {
                int cx = Math.max(0, Math.min(w - 1, x));
                int cy = Math.max(0, Math.min(h - 1, y));
                hash = hash * 31L + b.getPixel(cx, cy);
            }
        }
        return hash;
    }

    private static String cleanNoise(String text) {
        if (text == null) return "";
        return text.replaceAll("(?i)\\((?:from|official|lyrical|video|audio)[^)]*\\)|\\[[^]]*\\]|\\b(?:official (?:video|audio|music video)|lyrical|full song|4k video)\\b", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private void broadcastStatus(String title, String artist, String status) {
        sCurrentTitle = title;
        sCurrentArtist = artist;
        sCurrentStatus = status;

        Intent intent = new Intent(ACTION_STATUS_UPDATE);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_TITLE, title);
        intent.putExtra(EXTRA_ARTIST, artist);
        intent.putExtra(EXTRA_STATUS, status);
        sendBroadcast(intent);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (mSimReceiver != null) {
            try { unregisterReceiver(mSimReceiver); } catch (Throwable ignored) {}
            mSimReceiver = null;
        }
        if (mAudioCallback != null) {
            try {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am != null) am.unregisterAudioPlaybackCallback(mAudioCallback);
            } catch (Throwable ignored) {}
            mAudioCallback = null;
        }
        detachCurrentController();
        if (sInstance == this) {
            sInstance = null;
        }
    }
}
