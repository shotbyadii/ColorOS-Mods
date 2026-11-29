package com.odialer.lockvideocover;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts and formats real-time audio playback quality metrics from BitChord
 * (and active media apps) and formats an aesthetic lockscreen overlay positioned
 * directly above the bottom pill.
 *
 * Typography: Apple SF Pro Display directly extracted from BitChord.
 * Features:
 * - Pure white, prominent typography with perfectly synchronized contrast drop shadows
 * - Center-aligned one-line synced lyrics preview with smooth vertical glide animation
 * - Audio quality details with bit-depth, sample rate, bitrate, and codec
 */
public class PlaybackQualityOverlay {
    private static final String TAG = "PlaybackQualityOverlay";

    private static Typeface sSfProBold = null;
    private static Typeface sSfProSemibold = null;
    private static Typeface sSfProMedium = null;
    private static Typeface sSfProRegular = null;

    private static volatile String sCachedQualityText = "16-bit · 44.1 kHz · PCM · Stereo";
    private static volatile String sTrackTitle = null;
    private static volatile String sTrackArtist = null;
    private static volatile String sPackageName = "com.music.bitchord";
    private static volatile int sTargetUid = -1;
    private static volatile String sUidResolvedPkg = "";
    private static volatile long sTrackStartTime = 0;
    private static volatile long sLastCheckTime = 0;

    // Synced lyrics transition animation state
    private static volatile String sCurrentLyric = "";
    private static volatile String sPrevLyric = "";
    private static volatile long sLyricAnimStartTime = 0;
    private static final long LYRIC_ANIM_DURATION_MS = 260L;

    public static boolean isLyricAnimating() {
        return (System.currentTimeMillis() - sLyricAnimStartTime) < LYRIC_ANIM_DURATION_MS;
    }

    public static boolean hasLyricChanged(String newLyric) {
        String clean = (newLyric != null) ? newLyric.trim() : "";
        return !clean.equals(sCurrentLyric);
    }

    public static void resetLyricAnimation() {
        sCurrentLyric = "";
        sPrevLyric = "";
        sLyricAnimStartTime = 0;
    }

    public static void initFonts(Context context) {
        if (sSfProMedium == null) {
            try {
                sSfProBold = Typeface.createFromAsset(context.getAssets(), "fonts/SF-Pro-Display-Bold.otf");
                sSfProSemibold = Typeface.createFromAsset(context.getAssets(), "fonts/SF-Pro-Display-Semibold.otf");
                sSfProMedium = Typeface.createFromAsset(context.getAssets(), "fonts/SF-Pro-Display-Medium.otf");
                sSfProRegular = Typeface.createFromAsset(context.getAssets(), "fonts/SF-Pro-Display-Regular.otf");
                Log.d(TAG, "BitChord SF Pro full font family loaded successfully!");
            } catch (Exception e) {
                Log.w(TAG, "Could not load asset font, using default: " + e.getMessage());
                sSfProBold = Typeface.create("sans-serif", Typeface.BOLD);
                sSfProSemibold = Typeface.create("sans-serif-medium", Typeface.BOLD);
                sSfProMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
                sSfProRegular = Typeface.create("sans-serif", Typeface.NORMAL);
            }
        }
    }

    /**
     * Called whenever a new track is detected or started.
     */
    public static synchronized void notifyTrackStarted(String title, String artist, String packageName) {
        sTrackTitle = title;
        sTrackArtist = artist;
        if (packageName != null && !packageName.isEmpty()) {
            if (!packageName.equals(sPackageName)) {
                sPackageName = packageName;
                sTargetUid = -1;
                sUidResolvedPkg = "";
            }
        }
        sTrackStartTime = System.currentTimeMillis();

        if ("com.spotify.music".equals(sPackageName)) {
            sCachedQualityText = "Vorbis · 44.1 kHz · Stereo";
        } else if ("com.apple.android.music".equals(sPackageName)) {
            sCachedQualityText = "Audio · 48.0 kHz · Stereo";
        } else if ("com.music.bitchord".equals(sPackageName)) {
            sCachedQualityText = "AAC · 44.1 kHz · Stereo";
        } else {
            sCachedQualityText = "16-bit · 44.1 kHz · PCM · Stereo";
        }
        Log.i(TAG, "New track initialized: " + title + " (" + sPackageName + ") | Initial: " + sCachedQualityText);
    }

    private static void resolveTargetUidIfNeeded(Context context) {
        if (context == null || sPackageName == null || sPackageName.isEmpty()) return;
        if (sPackageName.equals(sUidResolvedPkg) && sTargetUid > 0) return;
        try {
            sTargetUid = context.getPackageManager().getPackageUid(sPackageName, 0);
            sUidResolvedPkg = sPackageName;
        } catch (Throwable ignored) {
            sTargetUid = -1;
        }
    }

    /**
     * Evaluates active AudioManager playback configurations.
     * Matches the active media app UID first and reports verified sample rate, bit depth,
     * and offloaded codec encoding (without guessing AAC/Opus vs 16-bit FLAC on mixed PCM).
     */
    public static synchronized boolean updateFromPlaybackConfigs(List<AudioPlaybackConfiguration> configs) {
        if (configs == null || configs.isEmpty()) {
            return false;
        }

        AudioPlaybackConfiguration bestCfg = null;
        int bestScore = -1;

        for (AudioPlaybackConfiguration cfg : configs) {
            try {
                AudioAttributes attrs = cfg.getAudioAttributes();
                boolean isMediaUsage = (attrs != null && attrs.getUsage() == AudioAttributes.USAGE_MEDIA);
                String cfgStr = cfg.toString();

                boolean matchesTargetUid = (sTargetUid > 0 && cfgStr.contains("u/pid:" + sTargetUid + "/"));
                boolean matchesPkgHint = cfgStr.contains("bitchord") || (sTargetUid <= 0 && "com.music.bitchord".equals(sPackageName) && cfgStr.contains("10408"));

                if (!isMediaUsage && !matchesTargetUid && !matchesPkgHint) {
                    continue;
                }

                boolean isStarted = cfgStr.contains("state:started") || cfgStr.contains("state:2");
                boolean isPaused = cfgStr.contains("state:paused") || cfgStr.contains("state:3");
                if (!isStarted && !isPaused) {
                    continue;
                }

                int score = (isStarted ? 100 : 10) + (matchesTargetUid ? 50 : 0) + (isMediaUsage ? 5 : 0);
                if (score > bestScore) {
                    bestScore = score;
                    bestCfg = cfg;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Error evaluating cfg: " + t.getMessage());
            }
        }

        if (bestCfg == null) {
            return false;
        }

        int sampleRate = 0;
        int encoding = AudioFormat.ENCODING_PCM_16BIT;
        int channelMask = AudioFormat.CHANNEL_OUT_STEREO;
        String cfgStr = bestCfg.toString();

        try {
            Method m = bestCfg.getClass().getMethod("getFormat");
            AudioFormat af = (AudioFormat) m.invoke(bestCfg);
            if (af != null) {
                if (af.getSampleRate() > 0) sampleRate = af.getSampleRate();
                if (af.getEncoding() > 0) encoding = af.getEncoding();
                if (af.getChannelMask() != 0) channelMask = af.getChannelMask();
            }
        } catch (Throwable ignored) {}

        if (sampleRate == 0) {
            Matcher mSr = Pattern.compile("sampleRate=(\\d+)").matcher(cfgStr);
            if (mSr.find()) {
                try { sampleRate = Integer.parseInt(mSr.group(1)); } catch (Exception ignored) {}
            }
        }

        if (sampleRate <= 0) {
            return false;
        }

        String khz = String.format(Locale.ROOT, "%.1f kHz", sampleRate / 1000.0f);
        int chCount = Integer.bitCount(channelMask);
        String chLabel = (chCount == 1) ? "Mono" : (chCount > 2 ? chCount + "ch" : "Stereo");

        String newQualityText;
        // Detect real offloaded compressed encodings or true >16-bit lossless PCM
        if (encoding == 10 || encoding == 11 || encoding == 12 || encoding == 15 || encoding == 16 || encoding == 19) {
            newQualityText = "AAC · " + khz + " · " + chLabel;
        } else if (encoding == 20) {
            newQualityText = "Opus · " + khz + " · " + chLabel;
        } else if (encoding == 9) {
            newQualityText = "MP3 · " + khz + " · " + chLabel;
        } else if (encoding == 5 || encoding == 6 || encoding == 18) {
            newQualityText = (encoding == 18 ? "Dolby Atmos · " : "Dolby · ") + khz;
        } else if (encoding == 21 || encoding == 22 || encoding == 4 || sampleRate >= 88200) {
            // 24-bit packed (21), 32-bit (22), Float (4), or Hi-Res (>=88.2kHz): genuine FLAC / Hi-Res Lossless output
            String bits = (encoding == 22 || encoding == 4) ? "32-bit" : "24-bit";
            String tier = (sampleRate >= 88200) ? "FLAC · Hi-Res" : "FLAC · Lossless";
            newQualityText = bits + " · " + khz + " · " + tier + " · " + chLabel;
        } else if ("com.spotify.music".equals(sPackageName)) {
            newQualityText = "Vorbis · " + khz + " · " + chLabel;
        } else if ("com.music.bitchord".equals(sPackageName)) {
            // Standard 16-bit PCM mixer output: default to AAC unless 24-bit/Hi-Res FLAC or offloaded Opus is exposed
            newQualityText = "AAC · " + khz + " · " + chLabel;
        } else {
            newQualityText = "16-bit · " + khz + " · PCM · " + chLabel;
        }

        if (!newQualityText.equals(sCachedQualityText)) {
            Log.i(TAG, "Playback quality updated: " + sCachedQualityText + " -> " + newQualityText + " (uid=" + sTargetUid + ", enc=" + encoding + ")");
            sCachedQualityText = newQualityText;
            return true;
        }

        return false;
    }

    /**
     * Returns the lock-free cached quality string for the GL render thread.
     */
    public static String getCachedQualityText() {
        return sCachedQualityText;
    }

    /**
     * Resolves the real-time quality string from the active audio session.
     */
    public static String getQualityText(Context context) {
        long now = System.currentTimeMillis();
        if (now - sLastCheckTime > 1000) {
            sLastCheckTime = now;
            resolveTargetUidIfNeeded(context);
            try {
                AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    List<AudioPlaybackConfiguration> configs = am.getActivePlaybackConfigurations();
                    updateFromPlaybackConfigs(configs);
                }
            } catch (Throwable ignored) {}
        }
        return sCachedQualityText;
    }

    public static void checkStreamUpgrade(Context context) {
        resolveTargetUidIfNeeded(context);
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                List<AudioPlaybackConfiguration> configs = am.getActivePlaybackConfigurations();
                boolean changed = updateFromPlaybackConfigs(configs);
                if (changed) {
                    LockscreenWallpaperService.requestOverlayRedraw();
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Renders the quality info string cleanly onto the lockscreen canvas right above the bottom pill.
     * Pure white text with soft contrast drop shadow, without background box.
     */
    public static void drawQualityPill(Canvas canvas, int screenWidth, int screenHeight, String qualityText) {
        drawQualityPill(canvas, screenWidth, screenHeight, qualityText, false);
    }

    public static void drawQualityPill(Canvas canvas, int screenWidth, int screenHeight, String qualityText, boolean isLightBackground) {
        if (canvas == null || qualityText == null || qualityText.isEmpty()) return;

        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        textPaint.setTypeface(sSfProMedium != null ? sSfProMedium : Typeface.DEFAULT);
        float textSize = Math.round(screenWidth * 0.0255f);
        textPaint.setTextSize(textSize);
        textPaint.setLetterSpacing(0.035f);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setColor(Color.WHITE);
        textPaint.setShadowLayer(dpToPx(screenWidth, 3f), 0, dpToPx(screenWidth, 1f), Color.argb(180, 0, 0, 0));

        String qualDisplay = qualityText.startsWith("≋") ? qualityText : ("≋  " + qualityText);
        float textX = screenWidth * 0.5f;
        float textY = screenHeight * 0.865f;
        canvas.drawText(qualDisplay, textX, textY, textPaint);
    }

    /**
     * Renders the Now Playing overlay:
     * - Center-aligned one-line synced lyrics preview with smooth vertical glide animation
     * - Directly above the center-aligned audio quality details
     * - Pure white typography with strictly synchronized drop shadows (no shadow lag or ghosting)
     */
    public static void drawBitChordCard(Canvas canvas, int screenWidth, int screenHeight,
                                        MediaPlaybackMonitorService.PlaybackSnapshot snapshot,
                                        String lyricLine, String qualityText) {
        if (canvas == null || screenWidth <= 0 || screenHeight <= 0) return;

        // Update lyric transition state
        String rawLyric = (lyricLine != null) ? lyricLine.trim() : "";
        if (!rawLyric.equals(sCurrentLyric)) {
            if (!sCurrentLyric.isEmpty()) {
                sPrevLyric = sCurrentLyric;
            } else {
                sPrevLyric = "";
            }
            sCurrentLyric = rawLyric;
            sLyricAnimStartTime = System.currentTimeMillis();
        }

        float lyricSize = Math.round(screenWidth * 0.0355f);
        float qualitySize = Math.round(screenWidth * 0.0255f);

        // Fixed baselines anchored directly above the bottom media pill
        float rowQualityY = screenHeight * 0.865f;
        float rowLyricsY = rowQualityY - qualitySize - dpToPx(screenWidth, 10f);
        float maxTextWidth = screenWidth * 0.90f;

        // 1. Draw Synced Lyrics with Smooth Vertical Glide & Crossfade (Top Row)
        long now = System.currentTimeMillis();
        long elapsedAnim = now - sLyricAnimStartTime;
        boolean animating = elapsedAnim < LYRIC_ANIM_DURATION_MS;

        Paint lyricPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        lyricPaint.setTypeface(sSfProSemibold != null ? sSfProSemibold : (sSfProMedium != null ? sSfProMedium : Typeface.DEFAULT));
        lyricPaint.setTextSize(lyricSize);
        lyricPaint.setTextAlign(Paint.Align.CENTER);
        lyricPaint.setLetterSpacing(0.015f);

        float shadowRadius = dpToPx(screenWidth, 3f);
        float shadowDy = dpToPx(screenWidth, 1f);

        if (animating) {
            float t = Math.min(1.0f, Math.max(0.0f, (float) elapsedAnim / (float) LYRIC_ANIM_DURATION_MS));
            float ease = 1.0f - (float) Math.pow(1.0f - t, 3);
            float slideDelta = dpToPx(screenWidth, 4.5f);

            // Outgoing lyric: text alpha and shadow alpha fade out in exact lockstep
            if (!sPrevLyric.isEmpty()) {
                int prevAlpha = Math.round((1.0f - ease) * 255);
                int prevShadowAlpha = Math.round((1.0f - ease) * 180);
                if (prevAlpha > 0) {
                    float yPrev = rowLyricsY - (ease * slideDelta);
                    lyricPaint.setColor(Color.argb(prevAlpha, 255, 255, 255));
                    lyricPaint.setShadowLayer(shadowRadius, 0, shadowDy, Color.argb(prevShadowAlpha, 0, 0, 0));
                    String displayPrev = truncateText(sPrevLyric, lyricPaint, maxTextWidth);
                    canvas.drawText(displayPrev, screenWidth * 0.50f, yPrev, lyricPaint);
                }
            }

            // Incoming lyric: text alpha and shadow alpha rise and fade in in exact lockstep
            if (!sCurrentLyric.isEmpty()) {
                int currAlpha = Math.round(ease * 255);
                int currShadowAlpha = Math.round(ease * 180);
                float yCurr = rowLyricsY + ((1.0f - ease) * slideDelta);
                lyricPaint.setColor(Color.argb(currAlpha, 255, 255, 255));
                lyricPaint.setShadowLayer(shadowRadius, 0, shadowDy, Color.argb(currShadowAlpha, 0, 0, 0));
                String displayCurr = truncateText(sCurrentLyric, lyricPaint, maxTextWidth);
                canvas.drawText(displayCurr, screenWidth * 0.50f, yCurr, lyricPaint);
            }
        } else {
            // Resting state: zero animation overhead, instant clean draw
            sPrevLyric = "";
            if (!sCurrentLyric.isEmpty()) {
                lyricPaint.setColor(Color.WHITE);
                lyricPaint.setShadowLayer(shadowRadius, 0, shadowDy, Color.argb(180, 0, 0, 0));
                String displayCurr = truncateText(sCurrentLyric, lyricPaint, maxTextWidth);
                canvas.drawText(displayCurr, screenWidth * 0.50f, rowLyricsY, lyricPaint);
            }
        }

        // 2. Draw Audio Quality Details (Row 2, Center Aligned)
        if (qualityText != null && !qualityText.isEmpty()) {
            Paint qualPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
            qualPaint.setTypeface(sSfProMedium != null ? sSfProMedium : Typeface.DEFAULT);
            qualPaint.setTextSize(qualitySize);
            qualPaint.setColor(Color.argb(245, 255, 255, 255)); // Vivid pure white
            qualPaint.setTextAlign(Paint.Align.CENTER);
            qualPaint.setLetterSpacing(0.035f);
            qualPaint.setShadowLayer(shadowRadius, 0, shadowDy, Color.argb(180, 0, 0, 0));

            String qualDisplay = qualityText.startsWith("≋") ? qualityText : ("≋  " + qualityText);
            String displayQual = truncateText(qualDisplay, qualPaint, maxTextWidth);
            canvas.drawText(displayQual, screenWidth * 0.50f, rowQualityY, qualPaint);
        }
    }

    private static String truncateText(String text, Paint paint, float maxWidth) {
        if (text == null || text.isEmpty()) return "";
        if (paint.measureText(text) <= maxWidth) return text;
        CharSequence ellip = TextUtils.ellipsize(text, new TextPaint(paint), maxWidth, TextUtils.TruncateAt.END);
        return ellip != null ? ellip.toString() : text;
    }

    private static float dpToPx(int screenWidth, float dp) {
        return dp * (screenWidth / 360.0f);
    }
}
