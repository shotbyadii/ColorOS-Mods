package com.odialer.lockvideocover;

import android.content.Context;
import android.util.Log;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages fetching, caching, and real-time synchronization of time-synced lyrics
 * using the LRCLIB open synced lyrics database (the same backend used by BitChord).
 */
public class SyncedLyricsManager {
    private static final String TAG = "SyncedLyricsManager";
    private static final String USER_AGENT = "LockVideoCover/2.1 (https://github.com/shotbyadii/ColorOS-Mods; Android)";

    public static class LyricLine {
        public final long timeMs;
        public final String text;

        public LyricLine(long timeMs, String text) {
            this.timeMs = timeMs;
            this.text = text;
        }
    }

    private static final Pattern LRC_PATTERN =
            Pattern.compile("^\\[(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,3}))?\\]\\s*(.*)$");

    // In-memory cache for recent tracks (key: "title_artist")
    private static final LruCache<String, List<LyricLine>> sLyricsCache = new LruCache<>(50);
    private static volatile String sCurrentTrackKey = "";
    private static volatile String sFetchingTrackKey = "";
    private static volatile List<LyricLine> sCurrentLyrics = null;
    private static final AtomicInteger sFetchIdCounter = new AtomicInteger(0);

    /**
     * Clean and strip extraneous brackets, remastered tags, etc.
     */
    public static String cleanTitle(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)\\[.*?\\]|\\(.*?\\)", "")
                .replaceAll("(?i)\\b(feat\\.|ft\\.|featuring).*$", "")
                .replaceAll("(?i)-(?:\\s*(?:remaster|soundtrack|official|audio|video|lyric)).*$", "")
                .trim();
    }

    /**
     * Extracts the primary artist name before collaborations (&, feat, ft, commas, with, x).
     */
    public static String extractPrimaryArtist(String s) {
        if (s == null) return "";
        String cleaned = s.replaceAll("(?i)\\[.*?\\]|\\(.*?\\)", "").trim();
        String[] parts = cleaned.split("(?i)\\s*(?:&|,|/|;|\\bx\\b|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bwith\\b)\\s*");
        if (parts.length > 0 && !parts[0].trim().isEmpty()) {
            return parts[0].trim();
        }
        return cleaned;
    }

    public static String cleanSearchQuery(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)\\[.*?\\]|\\(.*?\\)", "")
                .replaceAll("(?i)(feat\\.|ft\\.).*", "")
                .trim();
    }

    /**
     * Checks if lyrics are already cached or loaded for the given track.
     */
    public static boolean hasLyricsForTrack(String title, String artist) {
        if (title == null || title.trim().isEmpty()) return false;
        String cleanT = cleanTitle(title);
        String primaryA = extractPrimaryArtist(artist);
        String cacheKey = (cleanT + "_" + primaryA).toLowerCase(Locale.ROOT);
        return sLyricsCache.get(cacheKey) != null;
    }

    /**
     * Initiates background lyrics retrieval for the given track with single-flight protection.
     */
    public static synchronized void prepareLyricsForTrack(String title, String artist, long durationMs) {
        if (title == null || title.trim().isEmpty()) {
            sCurrentLyrics = null;
            sCurrentTrackKey = "";
            sFetchingTrackKey = "";
            return;
        }

        final String cleanT = cleanTitle(title);
        final String cleanA = (artist != null) ? cleanSearchQuery(artist) : "";
        final String primaryA = extractPrimaryArtist(cleanA);
        final String cacheKey = (cleanT + "_" + primaryA).toLowerCase(Locale.ROOT);

        if (cacheKey.equals(sCurrentTrackKey) && sCurrentLyrics != null) {
            return;
        }
        if (cacheKey.equals(sFetchingTrackKey)) {
            return;
        }

        sCurrentTrackKey = cacheKey;

        // Check LRU cache
        List<LyricLine> cached = sLyricsCache.get(cacheKey);
        if (cached != null) {
            sFetchingTrackKey = "";
            sCurrentLyrics = cached.isEmpty() ? null : cached;
            Log.d(TAG, "Loaded " + (sCurrentLyrics != null ? sCurrentLyrics.size() : 0) +
                    " synced lyric lines from cache for: " + cleanT);
            LockscreenWallpaperService.requestOverlayRedraw();
            return;
        }

        sCurrentLyrics = null;
        sFetchingTrackKey = cacheKey;
        final int fetchId = sFetchIdCounter.incrementAndGet();
        fetchLyricsAsync(cleanT, primaryA, cleanA, durationMs, cacheKey, fetchId);
    }

    private static void fetchLyricsAsync(final String title, final String primaryArtist,
                                         final String fullArtist, final long durationMs,
                                         final String cacheKey, final int fetchId) {
        new Thread(() -> {
            try {
                if (fetchId != sFetchIdCounter.get()) return;

                List<LyricLine> parsedLines = null;

                // Tier 1: Exact GET with Primary Artist
                if (!primaryArtist.isEmpty()) {
                    parsedLines = fetchFromGet(title, primaryArtist);
                }

                // Tier 2: Exact GET with Full Artist name
                if (parsedLines == null && !fullArtist.isEmpty() && !fullArtist.equalsIgnoreCase(primaryArtist)) {
                    if (fetchId != sFetchIdCounter.get()) return;
                    parsedLines = fetchFromGet(title, fullArtist);
                }

                // Tier 3: Search with targeted track_name and artist_name
                if (parsedLines == null && !primaryArtist.isEmpty()) {
                    if (fetchId != sFetchIdCounter.get()) return;
                    parsedLines = fetchFromSearch(title, primaryArtist);
                }

                // Tier 4: Search with track_name only
                if (parsedLines == null) {
                    if (fetchId != sFetchIdCounter.get()) return;
                    parsedLines = fetchFromSearch(title, "");
                }

                if (fetchId != sFetchIdCounter.get()) return;

                if (parsedLines != null && !parsedLines.isEmpty()) {
                    sLyricsCache.put(cacheKey, parsedLines);
                    if (cacheKey.equals(sCurrentTrackKey)) {
                        sCurrentLyrics = parsedLines;
                        Log.i(TAG, "Lyrics active (" + parsedLines.size() + " lines) for: " + title);
                        LockscreenWallpaperService.requestOverlayRedraw();
                    }
                } else {
                    Log.d(TAG, "No synced lyrics available on LRCLIB for: " + title + " (" + primaryArtist + ")");
                    sLyricsCache.put(cacheKey, Collections.emptyList());
                }
            } finally {
                if (cacheKey.equals(sFetchingTrackKey)) {
                    sFetchingTrackKey = "";
                }
            }
        }).start();
    }

    private static List<LyricLine> fetchFromGet(String title, String artist) {
        try {
            String urlStr = "https://lrclib.net/api/get?track_name=" +
                    URLEncoder.encode(title, "UTF-8") +
                    "&artist_name=" + URLEncoder.encode(artist, "UTF-8");

            URL url = new URL(urlStr);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(5000);

            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }
                JSONObject obj = new JSONObject(sb.toString());
                if (obj.has("syncedLyrics") && !obj.isNull("syncedLyrics")) {
                    String syncedLrc = obj.getString("syncedLyrics");
                    if (syncedLrc != null && !syncedLrc.trim().isEmpty()) {
                        List<LyricLine> lines = parseLrc(syncedLrc);
                        if (!lines.isEmpty()) {
                            Log.i(TAG, "LRCLIB /api/get matched: " + title + " by " + artist);
                            return lines;
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "LRCLIB GET failed for '" + title + "' / '" + artist + "': " + e.getMessage());
        }
        return null;
    }

    private static List<LyricLine> fetchFromSearch(String title, String artist) {
        try {
            StringBuilder sbUrl = new StringBuilder("https://lrclib.net/api/search?track_name=");
            sbUrl.append(URLEncoder.encode(title, "UTF-8"));
            if (artist != null && !artist.trim().isEmpty()) {
                sbUrl.append("&artist_name=").append(URLEncoder.encode(artist, "UTF-8"));
            }

            URL url = new URL(sbUrl.toString());
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(5000);

            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }

                JSONArray arr = new JSONArray(sb.toString());
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.getJSONObject(i);
                    if (obj.has("syncedLyrics") && !obj.isNull("syncedLyrics")) {
                        String syncedLrc = obj.getString("syncedLyrics");
                        if (syncedLrc != null && !syncedLrc.trim().isEmpty()) {
                            List<LyricLine> lines = parseLrc(syncedLrc);
                            if (!lines.isEmpty()) {
                                Log.i(TAG, "LRCLIB /api/search matched: " + title + " (" + lines.size() + " lines)");
                                return lines;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "LRCLIB search failed for '" + title + "': " + e.getMessage());
        }
        return null;
    }

    private static List<LyricLine> parseLrc(String lrcContent) {
        List<LyricLine> lines = new ArrayList<>();
        String[] rawLines = lrcContent.split("\r?\n");

        for (String raw : rawLines) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) continue;

            Matcher m = LRC_PATTERN.matcher(trimmed);
            if (m.matches()) {
                try {
                    int minutes = Integer.parseInt(m.group(1));
                    int seconds = Integer.parseInt(m.group(2));
                    int fraction = 0;
                    if (m.group(3) != null) {
                        String fracStr = m.group(3);
                        fraction = Integer.parseInt(fracStr);
                        if (fracStr.length() == 2) {
                            fraction *= 10;
                        } else if (fracStr.length() == 1) {
                            fraction *= 100;
                        }
                    }

                    long timeMs = (minutes * 60L + seconds) * 1000L + fraction;
                    String text = m.group(4);
                    if (text != null && !text.trim().isEmpty()) {
                        lines.add(new LyricLine(timeMs, text.trim()));
                    }
                } catch (Exception ignored) {}
            }
        }

        Collections.sort(lines, Comparator.comparingLong(a -> a.timeMs));
        return lines;
    }

    /**
     * Resolves the current active lyric line for the playback position in milliseconds.
     * Returns "•••" during instrumental intro before the first sung line.
     */
    public static String getCurrentLyric(long positionMs) {
        List<LyricLine> lines = sCurrentLyrics;
        if (lines == null || lines.isEmpty() || positionMs < 0) {
            return null;
        }

        int activeIdx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).timeMs <= positionMs) {
                activeIdx = i;
            } else {
                break;
            }
        }

        if (activeIdx >= 0 && activeIdx < lines.size()) {
            return lines.get(activeIdx).text;
        }

        // Instrumental intro before first lyric timestamp
        return "•••";
    }
}
