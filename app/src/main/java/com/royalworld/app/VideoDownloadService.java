package com.royalworld.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import androidx.core.app.NotificationCompat;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class VideoDownloadService extends Service {
    public static final String ACTION_START = "com.royalworld.app.ACTION_START_DOWNLOAD";
    public static final String ACTION_CANCEL = "com.royalworld.app.ACTION_CANCEL_DOWNLOAD";
    public static final String ACTION_PROGRESS = "com.royalworld.app.ACTION_DOWNLOAD_PROGRESS";

    public static final String EXTRA_CLASS_ID = "classId";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_QUALITY = "quality";
    public static final String EXTRA_COURSE = "courseTitle";
    public static final String EXTRA_CHAPTER = "chapter";
    public static final String EXTRA_LEC_NUM = "lecNum";
    public static final String EXTRA_PERCENT = "percent";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_STATE = "state"; // "downloading", "done", "error", "cancelled"

    private static final String CHANNEL_ID = "royalworld_downloads";
    private static final int NOTIF_ID = 4001;
    private static final byte XOR_KEY = (byte) 0x5A;
    private static final String BUNNY_CDN_HOST = "vz-0d9ed9ee-956.b-cdn.net";
    private static final String VERCEL_ORIGIN = "https://royalworldofficial.vercel.app/";
    private static final String PLAYER_REFERER = "https://player.mediadelivery.net/";
    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final int SEGMENT_THREADS = 12;          // HLS: ek saath 12 segments
    private static final int MP4_THREADS = 8;               // CDN / normal servers par parallel connections
    private static final int MP4_THREADS_SLOW_HOST = 4;     // heroku bot servers: zyada connections par throttle ho sakte hain
    private static final long PARALLEL_MIN_BYTES = 2L * 1024L * 1024L;
    private static final int IO_BUFFER = 128 * 1024;

    /** One running / queued download. Cancelling also force-closes its sockets so it stops instantly. */
    private static final class Job {
        final String classId;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final Set<HttpURLConnection> conns = Collections.newSetFromMap(new ConcurrentHashMap<HttpURLConnection, Boolean>());

        Job(String classId) { this.classId = classId; }

        void cancel() {
            cancelled.set(true);
            for (HttpURLConnection c : conns) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private NotificationManager notifManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object notifLock = new Object();
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final ExecutorService jobQueue = Executors.newSingleThreadExecutor();
    private final AtomicInteger activeJobs = new AtomicInteger(0);
    private volatile String runningClassId = null;
    private Notification lastNotification = null; // guarded by notifLock

    @Override
    public void onCreate() {
        super.onCreate();
        try { System.setProperty("http.maxConnections", "32"); } catch (Throwable ignored) {}
        notifManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createChannel();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "Offline Lecture Downloads",
                NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Shows live download progress for offline lectures");
            notifManager.createNotificationChannel(ch);
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        for (Job j : jobs.values()) j.cancel();
        jobQueue.shutdownNow();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopIfIdle();
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        String classId = intent.getStringExtra(EXTRA_CLASS_ID);

        if (ACTION_CANCEL.equals(action)) {
            if (classId != null) cancelJob(classId);
            stopIfIdle();
            return START_NOT_STICKY;
        }

        String title = intent.getStringExtra(EXTRA_TITLE);
        String url = intent.getStringExtra(EXTRA_URL);
        String quality = intent.getStringExtra(EXTRA_QUALITY);
        String courseTitle = intent.getStringExtra(EXTRA_COURSE);
        String chapterName = intent.getStringExtra(EXTRA_CHAPTER);
        String lecNum = intent.getStringExtra(EXTRA_LEC_NUM);
        final String safeTitle = title != null ? title : "Lecture";

        // startForegroundService() obliges us to call startForeground() quickly - always do it first.
        Notification initial;
        synchronized (notifLock) {
            initial = (activeJobs.get() > 0 && lastNotification != null)
                ? lastNotification
                : buildProgressNotif(safeTitle, "Connecting...", 0, classId != null ? classId : "x").build();
        }
        startForegroundCompat(initial);

        if (classId == null || url == null) {
            stopIfIdle();
            return START_NOT_STICKY;
        }

        // Same lecture tapped twice -> ignore the duplicate.
        if (jobs.containsKey(classId)) return START_NOT_STICKY;

        final Job job = new Job(classId);
        jobs.put(classId, job);
        activeJobs.incrementAndGet();

        final String fUrl = url.trim();
        final String fQuality = "720p".equals(quality) ? "720p" : "480p";
        final String fCourse = courseTitle;
        final String fChapter = chapterName;
        final String fLec = lecNum;

        sendProgressBroadcast(classId, 1, "Queued...", "downloading");

        jobQueue.submit(() -> {
            try {
                if (!job.cancelled.get()) {
                    runningClassId = classId;
                    final Notification n = buildProgressNotif(safeTitle, "Connecting...", 0, classId).build();
                    synchronized (notifLock) { lastNotification = n; }
                    mainHandler.post(() -> { if (!job.cancelled.get()) startForegroundCompat(n); });
                    runDownloadJob(job, safeTitle, fUrl, fQuality, fCourse, fChapter, fLec);
                }
            } catch (Throwable t) {
                // runDownloadJob handles its own errors; this is a last-resort guard
            } finally {
                runningClassId = null;
                jobs.remove(classId);
                if (activeJobs.decrementAndGet() <= 0) stopIfIdle();
            }
        });

        return START_NOT_STICKY;
    }

    /** Cancel one job: stop sockets now, drop its notification immediately. */
    private void cancelJob(String classId) {
        Job job = jobs.get(classId);
        if (job == null) {
            sendProgressBroadcast(classId, 0, "Download Cancelled", "cancelled");
            return;
        }
        boolean wasRunning;
        synchronized (notifLock) {
            job.cancelled.set(true); // set under the lock so no late progress update can re-post the notification
            wasRunning = classId.equals(runningClassId);
            if (wasRunning) lastNotification = null;
        }
        job.cancel();
        sendProgressBroadcast(classId, 0, "Download Cancelled", "cancelled");
        if (wasRunning) {
            mainHandler.post(() -> {
                try { stopForeground(Service.STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
                try { notifManager.cancel(NOTIF_ID); } catch (Throwable ignored) {}
            });
        }
    }

    /** When no job is left: remove the foreground notification for good and stop the service. */
    private void stopIfIdle() {
        mainHandler.post(() -> {
            if (activeJobs.get() > 0) return;
            try { stopForeground(Service.STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
            try { notifManager.cancel(NOTIF_ID); } catch (Throwable ignored) {}
            stopSelf();
        });
    }

    private void startForegroundCompat(Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable ignored) {}
    }

    private NotificationCompat.Builder buildProgressNotif(String title, String text, int progress, String classId) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);

        Intent cancelIntent = new Intent(this, VideoDownloadService.class);
        cancelIntent.setAction(ACTION_CANCEL);
        cancelIntent.putExtra(EXTRA_CLASS_ID, classId);
        PendingIntent cancelPi = PendingIntent.getService(this, Math.abs(classId.hashCode()), cancelIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading: " + title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(100, progress, progress == 0)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi);
    }

    /** Progress update that can never resurrect a notification of a cancelled download. */
    private void postProgress(Job job, String title, String text, int pct) {
        synchronized (notifLock) {
            if (job.cancelled.get()) return;
            Notification n = buildProgressNotif(title, text, pct, job.classId).build();
            lastNotification = n;
            notifManager.notify(NOTIF_ID, n);
        }
    }

    private void notifyFinished(String title, String msg, boolean success, int idOffset) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(success ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(msg)
            .setAutoCancel(true)
            .setOngoing(false)
            .setContentIntent(openPi);
        notifManager.notify(NOTIF_ID + 100 + Math.abs(idOffset % 500), b.build());
    }

    private void sendProgressBroadcast(String classId, int percent, String status, String state) {
        Intent i = new Intent(ACTION_PROGRESS);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_CLASS_ID, classId);
        i.putExtra(EXTRA_PERCENT, percent);
        i.putExtra(EXTRA_STATUS, status);
        i.putExtra(EXTRA_STATE, state);
        sendBroadcast(i);
    }

    private static void xor(byte[] b, int len) {
        for (int i = 0; i < len; i++) b[i] = (byte) (b[i] ^ XOR_KEY);
    }

    private void runDownloadJob(Job job, String title, String rawUrl, String requestedQuality, String courseTitle, String chapterName, String lecNum) {
        final String classId = job.classId;
        try {
            File vaultRoot = new File(getFilesDir(), "rw_vault");
            if (!vaultRoot.exists()) vaultRoot.mkdirs();
            try { File nm = new File(vaultRoot, ".nomedia"); if (!nm.exists()) nm.createNewFile(); } catch (Exception ignored) {}

            sendProgressBroadcast(classId, 1, "Finding stream...", "downloading");
            postProgress(job, title, "Finding stream...", 0);

            String lowerUrl = rawUrl.toLowerCase(Locale.ROOT);
            boolean isBunnyHost = lowerUrl.contains("mediadelivery.net/")
                || lowerUrl.contains("b-cdn.net/")
                || lowerUrl.contains("bunnycdn.com/");

            // Case A: Direct video file URL on any server (with or without query string)
            if (isDirectVideoExt(rawUrl)) {
                String ref = isBunnyHost ? PLAYER_REFERER : null;
                downloadDirectMp4(job, vaultRoot, title, requestedQuality, rawUrl, ref, courseTitle, chapterName, lecNum);
                return;
            }

            // Case B: Bunny.net HLS (.m3u8)
            if (isBunnyHost) {
                String videoUuid = extractUuid(rawUrl);
                if (videoUuid != null) {
                    String[] resolved = resolveBunnyHlsPlaylist(rawUrl, videoUuid, requestedQuality);
                    if (job.cancelled.get()) return;
                    if (resolved == null) {
                        throw new Exception("Stream not reachable on Bunny CDN");
                    }
                    downloadHlsPlaylistAndSave(job, vaultRoot, title, resolved[0], resolved[1], resolved[2], PLAYER_REFERER, courseTitle, chapterName, lecNum);
                    return;
                }
            }

            // Case C: Universal External Server (direct stream without .mp4 extension, generic .m3u8, Google Drive, or HTML watch/embed page)
            downloadUniversalStream(job, vaultRoot, title, requestedQuality, rawUrl, null, 0, courseTitle, chapterName, lecNum);

        } catch (Exception e) {
            if (job.cancelled.get()) return;
            String msg = e.getMessage() != null ? e.getMessage() : "Unknown error";
            notifyFinished("\u274C Download Failed: " + title, msg, false, classId.hashCode());
            sendProgressBroadcast(classId, 0, "Failed: " + msg, "error");
        }
    }

    private boolean isDirectVideoExt(String url) {
        String path = stripQuery(url).toLowerCase(Locale.ROOT);
        return path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".webm")
            || path.endsWith(".mkv") || path.endsWith(".mov");
    }

    private String stripQuery(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = url.length();
        if (q >= 0 && q < cut) cut = q;
        if (h >= 0 && h < cut) cut = h;
        return url.substring(0, cut);
    }

    private String originOf(String urlStr) {
        try {
            URL u = new URL(urlStr);
            int port = u.getPort();
            return u.getProtocol() + "://" + u.getHost() + (port > 0 ? ":" + port : "") + "/";
        } catch (Exception e) {
            return null;
        }
    }

    private String rewriteGoogleDriveUrl(String urlStr) {
        try {
            String driveId = null;
            Matcher gm = Pattern.compile("/file/d/([a-zA-Z0-9_-]+)").matcher(urlStr);
            if (gm.find()) {
                driveId = gm.group(1);
            } else if (urlStr.contains("drive.google.com") && urlStr.contains("id=")) {
                Matcher gm2 = Pattern.compile("[?&]id=([a-zA-Z0-9_-]+)").matcher(urlStr);
                if (gm2.find()) driveId = gm2.group(1);
            }
            if (driveId != null) {
                return "https://drive.usercontent.google.com/download?id=" + driveId + "&export=download&confirm=t";
            }
        } catch (Exception ignored) {}
        return urlStr;
    }

    private void downloadUniversalStream(Job job, File vaultRoot, String title, String requestedQuality,
                                         String rawUrl, String customReferer, int depth,
                                         String courseTitle, String chapterName, String lecNum) throws Exception {
        if (job.cancelled.get()) return;
        if (depth > 2) throw new Exception("Video stream could not be resolved");

        String targetUrl = rewriteGoogleDriveUrl(rawUrl.trim());
        String effectiveReferer = (customReferer != null && !customReferer.isEmpty()) ? customReferer : originOf(targetUrl);

        HttpURLConnection conn = openConnection(targetUrl, effectiveReferer, 25000, 45000);
        job.conns.add(conn);
        try {
            int code = conn.getResponseCode();
            if ((code == 403 || code == 401 || code == 400) && effectiveReferer != null) {
                job.conns.remove(conn);
                try { conn.disconnect(); } catch (Exception ignored) {}
                effectiveReferer = null;
                conn = openConnection(targetUrl, null, 25000, 45000);
                job.conns.add(conn);
                code = conn.getResponseCode();
            }
            if ((code == 502 || code == 503 || code == 504) && !job.cancelled.get()) {
                job.conns.remove(conn);
                try { conn.disconnect(); } catch (Exception ignored) {}
                try { Thread.sleep(2500); } catch (InterruptedException ignored) {}
                conn = openConnection(targetUrl, effectiveReferer, 25000, 45000);
                job.conns.add(conn);
                code = conn.getResponseCode();
            }
            if (code >= 400) throw new Exception("HTTP " + code);

            String finalUrl = conn.getURL() != null ? conn.getURL().toString() : targetUrl;
            String ctype = conn.getContentType() != null ? conn.getContentType().toLowerCase(Locale.ROOT) : "";
            String disp = conn.getHeaderField("Content-Disposition");
            String dispLower = disp != null ? disp.toLowerCase(Locale.ROOT) : "";

            boolean looksLikeM3u8 = ctype.contains("mpegurl") || ctype.contains("m3u8")
                || stripQuery(finalUrl).toLowerCase(Locale.ROOT).endsWith(".m3u8");

            if (looksLikeM3u8) {
                String playlistText = readTextFromStream(conn.getInputStream(), 2 * 1024 * 1024);
                job.conns.remove(conn);
                conn.disconnect();
                if (!playlistText.contains("#EXTM3U")) throw new Exception("Invalid HLS playlist");
                handleGenericHlsText(job, vaultRoot, title, requestedQuality, playlistText, finalUrl, effectiveReferer, courseTitle, chapterName, lecNum);
                return;
            }

            boolean looksLikeVideo = ctype.startsWith("video/")
                || ctype.contains("application/octet-stream")
                || ctype.contains("binary/octet-stream")
                || ctype.contains("video/mp4")
                || dispLower.contains(".mp4") || dispLower.contains(".mkv")
                || dispLower.contains(".webm") || dispLower.contains(".mov")
                || isDirectVideoExt(finalUrl)
                || (!ctype.contains("text/html") && !ctype.contains("application/json") && finalUrl.contains("/dl/"));

            if (looksLikeVideo) {
                long cLen = conn.getContentLengthLong();
                String accRanges = conn.getHeaderField("Accept-Ranges");
                boolean isHeroku = finalUrl.toLowerCase(Locale.ROOT).contains("herokuapp.com");
                if (cLen > PARALLEL_MIN_BYTES && "bytes".equalsIgnoreCase(accRanges != null ? accRanges.trim() : "")) {
                    job.conns.remove(conn);
                    try { conn.disconnect(); } catch (Exception ignored) {}
                    int th = isHeroku ? MP4_THREADS_SLOW_HOST : MP4_THREADS;
                    if (downloadMp4Parallel(job, vaultRoot, title, requestedQuality, finalUrl, effectiveReferer, cLen, courseTitle, chapterName, lecNum, th)) {
                        return;
                    }
                    if (job.cancelled.get()) return;
                    // Fallback to single stream if parallel Range failed
                    conn = openConnection(finalUrl, effectiveReferer, 25000, 45000);
                    job.conns.add(conn);
                    if (conn.getResponseCode() >= 400) throw new Exception("HTTP " + conn.getResponseCode());
                }
                streamMp4ConnectionToVault(job, conn, vaultRoot, title, requestedQuality, courseTitle, chapterName, lecNum);
                return;
            }

            // Read HTML / text body to inspect for embedded video URL or #EXTM3U
            String body = readTextFromStream(conn.getInputStream(), 512 * 1024);
            job.conns.remove(conn);
            conn.disconnect();
            if (job.cancelled.get()) return;

            if (body.trim().startsWith("#EXTM3U")) {
                handleGenericHlsText(job, vaultRoot, title, requestedQuality, body, finalUrl, effectiveReferer, courseTitle, chapterName, lecNum);
                return;
            }

            // Check if the HTML embeds a Bunny playlist or mediadelivery link
            Matcher bm = Pattern.compile("(https://[^\"'\\s<>]+mediadelivery\\.net/(?:embed|play)/\\d+/[0-9a-fA-F-]+[^\"'\\s<>]*)").matcher(body);
            if (bm.find()) {
                String bunnyEmbed = cleanExtractedUrl(bm.group(1));
                String uuid = extractUuid(bunnyEmbed);
                if (uuid != null) {
                    String[] resolved = resolveBunnyHlsPlaylist(bunnyEmbed, uuid, requestedQuality);
                    if (resolved != null) {
                        downloadHlsPlaylistAndSave(job, vaultRoot, title, resolved[0], resolved[1], resolved[2], PLAYER_REFERER, courseTitle, chapterName, lecNum);
                        return;
                    }
                }
            }

            String extracted = extractVideoUrlFromHtml(body, finalUrl, depth == 0);
            if (extracted == null) {
                throw new Exception("Video stream not found on this server");
            }
            downloadUniversalStream(job, vaultRoot, title, requestedQuality, extracted, finalUrl, depth + 1, courseTitle, chapterName, lecNum);
        } catch (Exception e) {
            if (job.cancelled.get()) return;
            throw e;
        } finally {
            job.conns.remove(conn);
            try { conn.disconnect(); } catch (Exception ignored) {}
        }
    }

    private void handleGenericHlsText(Job job, File vaultRoot, String title, String requestedQuality,
                                      String playlistText, String playlistUrl, String referer,
                                      String courseTitle, String chapterName, String lecNum) throws Exception {
        boolean isMaster = playlistText.contains("#EXT-X-STREAM-INF");
        if (isMaster) {
            String[] picked = pickVariantFromMaster(playlistText, playlistUrl, requestedQuality, referer);
            if (picked == null) throw new Exception("No playable HLS variant found");
            downloadHlsPlaylistAndSave(job, vaultRoot, title, picked[0], picked[1], picked[2], referer, courseTitle, chapterName, lecNum);
        } else {
            downloadHlsPlaylistAndSave(job, vaultRoot, title, requestedQuality, playlistText, playlistUrl, referer, courseTitle, chapterName, lecNum);
        }
    }

    private String readTextFromStream(InputStream is, int maxBytes) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = is.read(buf)) != -1) {
            bos.write(buf, 0, r);
            if (bos.size() >= maxBytes) break;
        }
        is.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private String cleanExtractedUrl(String u) {
        if (u == null) return null;
        return u.trim()
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
            .replace("\\/", "/");
    }

    private String extractVideoUrlFromHtml(String html, String baseUrl, boolean allowIframe) {
        if (html == null || html.isEmpty()) return null;
        String[] patterns = new String[]{
            "<video[^>]+src\\s*=\\s*[\"']([^\"']+)[\"']",
            "<source[^>]+src\\s*=\\s*[\"']([^\"']+)[\"']",
            "[\"']((?:https?:)?//[^\"'\\s<>\\\\]+\\.(?:mp4|m3u8|webm|mkv|m4v)(?:\\?[^\"'\\s<>\\\\]*)?)[\"']",
            "(?:src|file|url|streamUrl|videoUrl|downloadUrl)\\s*[:=]\\s*[\"']([^\"'\\s<>]+(?:\\.(?:mp4|m3u8|webm|mkv|m4v)|/dl/|/stream/|/video/)[^\"'\\s<>]*)[\"']"
        };
        for (String pat : patterns) {
            Matcher m = Pattern.compile(pat, Pattern.CASE_INSENSITIVE).matcher(html);
            while (m.find()) {
                String candidate = cleanExtractedUrl(m.group(1));
                if (candidate == null || candidate.isEmpty() || candidate.startsWith("data:") || candidate.startsWith("blob:")) continue;
                String resolved = resolveRelativeUrl(baseUrl, candidate);
                if (!resolved.equals(baseUrl)) return resolved;
            }
        }
        if (allowIframe) {
            Matcher im = Pattern.compile("<iframe[^>]+src\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE).matcher(html);
            while (im.find()) {
                String candidate = cleanExtractedUrl(im.group(1));
                if (candidate == null || candidate.isEmpty() || candidate.startsWith("about:") || candidate.startsWith("javascript:")) continue;
                String resolved = resolveRelativeUrl(baseUrl, candidate);
                if (!resolved.equals(baseUrl)) return resolved;
            }
        }
        return null;
    }

    private void downloadHlsPlaylistAndSave(Job job, File vaultRoot, String title, String activeQuality,
                                            String playlistText, String baseSegmentUrl, String referer,
                                            String courseTitle, String chapterName, String lecNum) throws Exception {
        final String classId = job.classId;
        String[] lines = playlistText.split("\\r?\\n");
        List<String> segmentUrls = new ArrayList<>();
        List<String> playlistOutputLines = new ArrayList<>();
        int segIdx = 0;

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("#EXT-X-MAP:")) {
                Matcher mapMatcher = Pattern.compile("URI=\"([^\"]+)\"").matcher(trimmed);
                if (mapMatcher.find()) {
                    String mapUrl = resolveRelativeUrl(baseSegmentUrl, mapMatcher.group(1));
                    String localMapName = "seg_" + segIdx + ".rwts";
                    segmentUrls.add(mapUrl);
                    playlistOutputLines.add(mapMatcher.replaceFirst("URI=\"" + localMapName + "\""));
                    segIdx++;
                } else {
                    playlistOutputLines.add(trimmed);
                }
            } else if (trimmed.startsWith("#")) {
                playlistOutputLines.add(trimmed);
            } else {
                String segUrl = resolveRelativeUrl(baseSegmentUrl, trimmed);
                String localName = "seg_" + segIdx + ".rwts";
                segmentUrls.add(segUrl);
                playlistOutputLines.add(localName);
                segIdx++;
            }
        }

        final int totalSegments = segmentUrls.size();
        if (totalSegments == 0) {
            throw new Exception("No video segments found");
        }

        File hlsDir = new File(vaultRoot, classId);
        if (hlsDir.exists()) deleteRecursive(hlsDir); // never mix with a half-finished older attempt
        hlsDir.mkdirs();

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(SEGMENT_THREADS, totalSegments));
        final AtomicInteger completed = new AtomicInteger(0);
        final AtomicLong totalBytes = new AtomicLong(0);
        final AtomicLong lastEmit = new AtomicLong(0);
        final AtomicBoolean failed = new AtomicBoolean(false);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < totalSegments; i++) {
            final int idx = i;
            final String segUrl = segmentUrls.get(i);
            futures.add(pool.submit(() -> {
                if (job.cancelled.get() || failed.get()) return;
                File outSeg = new File(hlsDir, "seg_" + idx + ".rwts");
                long bytes = downloadAndEncryptWithRetry(job, segUrl, outSeg, referer);
                if (bytes <= 0) {
                    if (!job.cancelled.get()) failed.set(true);
                    return;
                }
                totalBytes.addAndGet(bytes);
                int done = completed.incrementAndGet();
                int pct = Math.min(99, (int) ((done * 100L) / totalSegments));
                long now = System.currentTimeMillis();
                long prev = lastEmit.get();
                if (done == totalSegments || (now - prev >= 500 && lastEmit.compareAndSet(prev, now))) {
                    String mb = String.format(Locale.US, "%.1f MB", totalBytes.get() / (1024.0 * 1024.0));
                    String status = pct + "% \u2022 " + mb + " (" + activeQuality + ")";
                    postProgress(job, title, status, pct);
                    if (!job.cancelled.get()) sendProgressBroadcast(classId, pct, status, "downloading");
                }
            }));
        }

        for (Future<?> f : futures) {
            try { f.get(); } catch (Exception ignored) {}
        }
        pool.shutdownNow();

        if (job.cancelled.get()) {
            deleteRecursive(hlsDir);
            return;
        }
        if (failed.get()) {
            deleteRecursive(hlsDir);
            throw new Exception("Network interrupted during download");
        }

        StringBuilder sb = new StringBuilder();
        for (String l : playlistOutputLines) sb.append(l).append("\n");
        FileOutputStream pFos = new FileOutputStream(new File(hlsDir, "index.m3u8"));
        pFos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        pFos.close();

        String sizeMb = String.format(Locale.US, "%.1f MB", totalBytes.get() / (1024.0 * 1024.0));
        File metaFile = new File(vaultRoot, classId + ".json");
        JSONObject meta = new JSONObject();
        meta.put("id", classId);
        meta.put("classId", classId);
        meta.put("type", "hls");
        meta.put("title", title + " (" + activeQuality + ")");
        meta.put("courseTitle", courseTitle != null ? courseTitle : "RoyalWorld");
        meta.put("chapter", chapterName != null ? chapterName : "Chapter");
        meta.put("lecNum", lecNum != null ? lecNum : "Lec");
        meta.put("sizeMb", sizeMb);
        FileOutputStream mFos = new FileOutputStream(metaFile);
        mFos.write(meta.toString().getBytes(StandardCharsets.UTF_8));
        mFos.close();

        notifyFinished("\u2705 Saved Offline: " + title, activeQuality + " \u2022 " + sizeMb + " (Ready to watch offline)", true, classId.hashCode());
        sendProgressBroadcast(classId, 100, "Saved (" + sizeMb + ")", "done");
    }

    private void downloadDirectMp4(Job job, File vaultRoot, String title, String qLabel, String mp4Url, String referer,
                                   String courseTitle, String chapterName, String lecNum) throws Exception {
        String effectiveReferer = referer;
        HttpURLConnection conn = openConnection(mp4Url, effectiveReferer, 15000, 30000);
        job.conns.add(conn);
        try {
            int code = conn.getResponseCode();
            if ((code == 403 || code == 401) && effectiveReferer != null) {
                job.conns.remove(conn);
                try { conn.disconnect(); } catch (Exception ignored) {}
                effectiveReferer = null;
                conn = openConnection(mp4Url, null, 15000, 30000);
                job.conns.add(conn);
                code = conn.getResponseCode();
            }
            if (code >= 400) throw new Exception("HTTP " + code);

            // Server Range support karta hai to file ko parallel chunks me utaro (pehle direct .mp4 links single stream the)
            long cLen = conn.getContentLengthLong();
            String acc = conn.getHeaderField("Accept-Ranges");
            if (cLen > PARALLEL_MIN_BYTES && acc != null && "bytes".equalsIgnoreCase(acc.trim())) {
                String curUrl = conn.getURL() != null ? conn.getURL().toString() : mp4Url;
                job.conns.remove(conn);
                try { conn.disconnect(); } catch (Exception ignored) {}
                if (downloadMp4Parallel(job, vaultRoot, title, qLabel, curUrl, effectiveReferer, cLen, courseTitle, chapterName, lecNum, MP4_THREADS)) {
                    return;
                }
                if (job.cancelled.get()) return;
                conn = openConnection(curUrl, effectiveReferer, 15000, 30000);
                job.conns.add(conn);
                if (conn.getResponseCode() >= 400) throw new Exception("HTTP " + conn.getResponseCode());
            }
            streamMp4ConnectionToVault(job, conn, vaultRoot, title, qLabel, courseTitle, chapterName, lecNum);
        } finally {
            job.conns.remove(conn);
            try { conn.disconnect(); } catch (Exception ignored) {}
        }
    }


    /**
     * Parallel Range download using a queue of small chunks:
     *  - tez connection wale threads zyada chunks utha lete hain (slow connection poori file ko rok nahi pata)
     *  - chunk beech me toot jaye to wahi chunk wahin se resume hota hai
     *  - chunk poora padhne ke baad socket keep-alive pool me wapas jata hai (naya TLS handshake nahi)
     * Returns false if server does not honour Range (caller falls back to single stream).
     */
    private boolean downloadMp4Parallel(Job job, File vaultRoot, String title, String qLabel,
                                        String mp4Url, String referer, long contentLength,
                                        String courseTitle, String chapterName, String lecNum, int threads) throws Exception {
        final String classId = job.classId;
        final File outFile = new File(vaultRoot, classId + ".rwvid");
        if (outFile.exists()) outFile.delete();
        try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw")) {
            raf.setLength(contentLength);
        }

        long ck = contentLength / (threads * 6L);
        if (ck < 1024L * 1024L) ck = 1024L * 1024L;
        if (ck > 6L * 1024L * 1024L) ck = 6L * 1024L * 1024L;
        final long chunkSize = ck;
        final int chunkCount = (int) ((contentLength + chunkSize - 1) / chunkSize);
        final int workerCount = Math.max(1, Math.min(threads, chunkCount));

        final AtomicInteger nextChunk = new AtomicInteger(0);
        final AtomicLong downloaded = new AtomicLong(0);
        final AtomicLong lastEmit = new AtomicLong(0);
        final AtomicBoolean failed = new AtomicBoolean(false);
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        List<Future<?>> futures = new ArrayList<>();

        for (int t = 0; t < workerCount; t++) {
            futures.add(pool.submit(() -> {
                try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw")) {
                    final byte[] buf = new byte[IO_BUFFER];
                    while (!job.cancelled.get() && !failed.get()) {
                        int idx = nextChunk.getAndIncrement();
                        if (idx >= chunkCount) break;
                        final long start = idx * chunkSize;
                        final long end = Math.min(contentLength - 1, start + chunkSize - 1);
                        long pos = start;
                        boolean chunkOk = false;

                        for (int attempt = 0; attempt < 5 && !chunkOk; attempt++) {
                            if (job.cancelled.get() || failed.get()) return;
                            HttpURLConnection c = null;
                            boolean attemptOk = false;
                            try {
                                c = openConnection(mp4Url, referer, 20000, 40000);
                                c.setRequestProperty("Range", "bytes=" + pos + "-" + end);
                                job.conns.add(c);
                                int code = c.getResponseCode();
                                if (code != 206) {
                                    if (code == 429 || code == 502 || code == 503 || code == 504) {
                                        throw new Exception("server busy " + code);   // retry same chunk
                                    }
                                    failed.set(true);   // Range support nahi -> single-stream fallback
                                    return;
                                }
                                try (InputStream is = c.getInputStream()) {
                                    raf.seek(pos);
                                    int len;
                                    while (pos <= end && (len = is.read(buf, 0, (int) Math.min((long) buf.length, end - pos + 1))) != -1) {
                                        if (job.cancelled.get() || failed.get()) return;
                                        xor(buf, len);
                                        raf.write(buf, 0, len);
                                        pos += len;
                                        long totalNow = downloaded.addAndGet(len);
                                        int pct = (int) Math.min(99, (totalNow * 100L) / contentLength);
                                        long now = System.currentTimeMillis();
                                        long prev = lastEmit.get();
                                        if (now - prev >= 500 && lastEmit.compareAndSet(prev, now)) {
                                            String mb = String.format(Locale.US, "%.1f MB", totalNow / (1024.0 * 1024.0));
                                            String status = pct + "% \u2022 " + mb;
                                            postProgress(job, title, status, pct);
                                            if (!job.cancelled.get()) sendProgressBroadcast(classId, pct, status, "downloading");
                                        }
                                    }
                                }
                                if (pos > end) { chunkOk = true; attemptOk = true; }
                            } catch (Exception ignored) {
                                // is chunk ko pos se dobara try karenge
                            } finally {
                                if (c != null) {
                                    job.conns.remove(c);
                                    if (!attemptOk) { try { c.disconnect(); } catch (Exception ignored2) {} }
                                }
                            }
                            if (!chunkOk && !job.cancelled.get() && !failed.get()) {
                                try { Thread.sleep(400L * (attempt + 1)); } catch (InterruptedException ie) { return; }
                            }
                        }
                        if (!chunkOk) { failed.set(true); return; }
                    }
                } catch (Exception e) {
                    failed.set(true);
                }
            }));
        }

        for (Future<?> f : futures) {
            try { f.get(); } catch (Exception ignored) {}
        }
        pool.shutdownNow();

        if (job.cancelled.get() || failed.get() || downloaded.get() != contentLength) {
            outFile.delete();
            return false;
        }

        String sizeMb = String.format(Locale.US, "%.1f MB", contentLength / (1024.0 * 1024.0));
        File metaFile = new File(vaultRoot, classId + ".json");
        JSONObject meta = new JSONObject();
        meta.put("id", classId);
        meta.put("classId", classId);
        meta.put("type", "mp4");
        meta.put("title", title + " (" + qLabel + ")");
        meta.put("courseTitle", courseTitle != null ? courseTitle : "RoyalWorld");
        meta.put("chapter", chapterName != null ? chapterName : "Chapter");
        meta.put("lecNum", lecNum != null ? lecNum : "Lec");
        meta.put("sizeMb", sizeMb);
        FileOutputStream mFos = new FileOutputStream(metaFile);
        mFos.write(meta.toString().getBytes(StandardCharsets.UTF_8));
        mFos.close();

        notifyFinished("\u2705 Saved Offline: " + title, qLabel + " \u2022 " + sizeMb, true, classId.hashCode());
        sendProgressBroadcast(classId, 100, "Saved (" + sizeMb + ")", "done");
        return true;
    }

    private void streamMp4ConnectionToVault(Job job, HttpURLConnection initialConn, File vaultRoot, String title, String qLabel,
                                            String courseTitle, String chapterName, String lecNum) throws Exception {
        final String classId = job.classId;
        File outFile = new File(vaultRoot, classId + ".rwvid");
        if (outFile.exists()) outFile.delete();

        HttpURLConnection conn = initialConn;
        String streamUrl = conn.getURL() != null ? conn.getURL().toString() : "";
        long contentLength = conn.getContentLengthLong();
        boolean canResume = "bytes".equalsIgnoreCase(conn.getHeaderField("Accept-Ranges") != null ? conn.getHeaderField("Accept-Ranges").trim() : "");
        long total = 0;
        long lastUpdate = 0;
        int fakePct = 5;
        int retries = 0;
        final int maxRetries = 8;

        try {
            while (true) {
                if (job.cancelled.get()) { outFile.delete(); return; }
                boolean append = (total > 0);
                boolean interrupted = false;
                try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(outFile, append)) {
                    byte[] buf = new byte[IO_BUFFER];
                    int len;
                    while ((len = is.read(buf)) != -1) {
                        if (job.cancelled.get()) break;
                        xor(buf, len);
                        fos.write(buf, 0, len);
                        total += len;
                        long now = System.currentTimeMillis();
                        if (now - lastUpdate > 500) {
                            lastUpdate = now;
                            int pct;
                            if (contentLength > 0) {
                                pct = (int) Math.min(99, (total * 100L) / contentLength);
                            } else {
                                fakePct = Math.min(95, fakePct + 3);
                                pct = fakePct;
                            }
                            String mb = String.format(Locale.US, "%.1f MB", total / (1024.0 * 1024.0));
                            String status = contentLength > 0 ? (pct + "% \u2022 " + mb) : mb;
                            postProgress(job, title, status, pct);
                            if (!job.cancelled.get()) sendProgressBroadcast(classId, pct, status, "downloading");
                        }
                    }
                } catch (Exception streamErr) {
                    if (job.cancelled.get()) { outFile.delete(); return; }
                    if (total > 0 && canResume && (contentLength <= 0 || total < contentLength) && retries < maxRetries && !streamUrl.isEmpty()) {
                        interrupted = true;
                    } else {
                        throw streamErr;
                    }
                } finally {
                    job.conns.remove(conn);
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }

                if (job.cancelled.get()) { outFile.delete(); return; }
                if (!interrupted && (contentLength <= 0 || total >= contentLength)) break;

                if (canResume && retries < maxRetries && !streamUrl.isEmpty()) {
                    retries++;
                    try { Thread.sleep(1000L * Math.min(3, retries)); } catch (InterruptedException ie) { outFile.delete(); return; }
                    conn = openConnection(streamUrl, null, 25000, 60000);
                    conn.setRequestProperty("Range", "bytes=" + total + "-");
                    job.conns.add(conn);
                    int rCode = conn.getResponseCode();
                    if (rCode != 206) {
                        job.conns.remove(conn);
                        try { conn.disconnect(); } catch (Exception ignored) {}
                        throw new Exception("Resume failed (HTTP " + rCode + ")");
                    }
                    continue;
                }
                break;
            }
            if (total <= 0) {
                outFile.delete();
                throw new Exception("Empty video file");
            }
            if (contentLength > 0 && total < contentLength) {
                outFile.delete();
                throw new Exception("Network interrupted during download");
            }
        } catch (Exception e) {
            outFile.delete();
            if (job.cancelled.get()) return;
            throw e;
        }

        String sizeMb = String.format(Locale.US, "%.1f MB", total / (1024.0 * 1024.0));
        File metaFile = new File(vaultRoot, classId + ".json");
        JSONObject meta = new JSONObject();
        meta.put("id", classId);
        meta.put("classId", classId);          // was missing -> MP4 downloads never showed up as "offline"
        meta.put("type", "mp4");
        meta.put("title", title + " (" + qLabel + ")");
        meta.put("courseTitle", courseTitle != null ? courseTitle : "RoyalWorld");
        meta.put("chapter", chapterName != null ? chapterName : "Chapter");
        meta.put("lecNum", lecNum != null ? lecNum : "Lec");
        meta.put("sizeMb", sizeMb);
        FileOutputStream mFos = new FileOutputStream(metaFile);
        mFos.write(meta.toString().getBytes(StandardCharsets.UTF_8));
        mFos.close();

        notifyFinished("\u2705 Saved Offline: " + title, qLabel + " \u2022 " + sizeMb, true, classId.hashCode());
        sendProgressBroadcast(classId, 100, "Saved (" + sizeMb + ")", "done");
    }

    private HttpURLConnection openConnection(String urlStr, String referer, int connectMs, int readMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setInstanceFollowRedirects(true);
        if (referer != null && !referer.isEmpty()) {
            conn.setRequestProperty("Referer", referer);
            String orig = originOf(referer);
            if (orig != null && orig.endsWith("/")) {
                conn.setRequestProperty("Origin", orig.substring(0, orig.length() - 1));
            }
        }
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("User-Agent", UA);
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        return conn;
    }

    private String resolveRelativeUrl(String baseUrl, String rel) {
        if (rel == null) return "";
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel;
        try {
            return new URL(new URL(baseUrl), rel).toString();
        } catch (Exception e) {
            return baseUrl + rel;
        }
    }

    private String fetchFreshSignedEmbedUrl(String videoUuid) {
        try {
            String apiUrl = VERCEL_ORIGIN + "api/sign-video?videoId=" + videoUuid;
            String resp = fetchTextUrlWithReferer(apiUrl, VERCEL_ORIGIN);
            if (resp != null && resp.contains("http")) {
                JSONObject obj = new JSONObject(resp.trim());
                String u = obj.optString("url", "");
                if (u.startsWith("https://")) return u;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String[] mustFind(String[] r) throws Exception {
        if (r == null) throw new Exception("not found");
        return r;
    }

    /** Two independent routes race; whichever gives a valid playlist first wins (no more waiting on a slow API). */
    private String[] resolveBunnyHlsPlaylist(final String rawUrl, final String videoUuid, final String requestedQuality) {
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            List<Callable<String[]>> tasks = new ArrayList<>();
            tasks.add(() -> mustFind(resolveViaSignedEmbed(rawUrl, videoUuid, requestedQuality)));
            tasks.add(() -> mustFind(resolveViaDirectCdn(videoUuid, requestedQuality)));
            return ex.invokeAny(tasks, 45, TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        } finally {
            ex.shutdownNow();
        }
    }

    private String[] resolveViaSignedEmbed(String rawUrl, String videoUuid, String requestedQuality) {
        List<String> embedCandidates = new ArrayList<>();
        String freshSigned = fetchFreshSignedEmbedUrl(videoUuid);
        if (freshSigned != null) embedCandidates.add(freshSigned);
        if (rawUrl != null && rawUrl.contains("mediadelivery.net/")) {
            embedCandidates.add(rawUrl.replace("/play/", "/embed/"));
        }
        embedCandidates.add("https://player.mediadelivery.net/embed/808439/" + videoUuid);

        for (String embedUrl : embedCandidates) {
            try {
                String embedHtml = fetchTextUrlWithReferer(embedUrl, VERCEL_ORIGIN);
                if (embedHtml == null) continue;
                Matcher pm = Pattern.compile("(https://[^\"'\\s<>]+/playlist\\.m3u8[^\"'\\s<>]*)").matcher(embedHtml);
                if (pm.find()) {
                    String foundMaster = pm.group(1)
                        .replace("\\u0026", "&")
                        .replace("&amp;", "&")
                        .replace("\\/", "/");
                    String masterHtml = fetchTextUrlWithReferer(foundMaster, PLAYER_REFERER);
                    if (masterHtml != null && masterHtml.contains("#EXTM3U")) {
                        String[] picked = pickVariantFromMaster(masterHtml, foundMaster, requestedQuality, PLAYER_REFERER);
                        if (picked != null) return picked;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private String[] resolveViaDirectCdn(String videoUuid, String requestedQuality) {
        String baseRoot = "https://" + BUNNY_CDN_HOST + "/" + videoUuid + "/";

        String directMasterUrl = baseRoot + "playlist.m3u8";
        String master = fetchTextUrl(directMasterUrl);
        if (master != null && master.contains("#EXTM3U")) {
            String[] picked = pickVariantFromMaster(master, directMasterUrl, requestedQuality, PLAYER_REFERER);
            if (picked != null) return picked;
        }

        String[] tryQ = "720p".equals(requestedQuality)
            ? new String[]{"720p", "480p", "360p"}
            : new String[]{"480p", "360p", "720p"};
        for (String q : tryQ) {
            String subUrl = baseRoot + q + "/video.m3u8";
            String subText = fetchTextUrl(subUrl);
            if (subText != null && subText.contains("#EXTM3U")) {
                return new String[]{q, subText, subUrl};
            }
        }
        return null;
    }

    private String extractUuid(String rawUrl) {
        Pattern p = Pattern.compile("([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})");
        Matcher m = p.matcher(rawUrl);
        return m.find() ? m.group(1) : null;
    }

    private String[] pickVariantFromMaster(String master, String masterUrl, String requestedQuality, String referer) {
        String[] lines = master.split("\\r?\\n");
        List<String> variants = new ArrayList<>();
        for (String l : lines) {
            String t = l.trim();
            if (!t.isEmpty() && !t.startsWith("#") && t.contains(".m3u8")) variants.add(t);
        }
        String masterQuery = "";
        int qIdx = masterUrl.indexOf('?');
        if (qIdx > 0) masterQuery = masterUrl.substring(qIdx);

        String[] prefs = "720p".equals(requestedQuality)
            ? new String[]{"720p", "480p", "360p", "1080p", "240p"}
            : new String[]{"480p", "360p", "720p", "240p", "1080p"};
        for (String p : prefs) {
            for (String v : variants) {
                if (v.contains(p)) {
                    String subUrl = resolveRelativeUrl(masterUrl, v);
                    if (!subUrl.contains("?") && !masterQuery.isEmpty()) subUrl += masterQuery;
                    String subText = fetchTextUrlWithReferer(subUrl, referer);
                    if (subText != null && subText.contains("#EXTM3U")) {
                        return new String[]{p, subText, subUrl};
                    }
                }
            }
        }
        for (String v : variants) {
            String subUrl = resolveRelativeUrl(masterUrl, v);
            if (!subUrl.contains("?") && !masterQuery.isEmpty()) subUrl += masterQuery;
            String subText = fetchTextUrlWithReferer(subUrl, referer);
            if (subText != null && subText.contains("#EXTM3U")) {
                return new String[]{requestedQuality, subText, subUrl};
            }
        }
        return null;
    }

    private String fetchTextUrlWithReferer(String urlStr, String referer) {
        HttpURLConnection conn = null;
        try {
            conn = openConnection(urlStr, referer, 8000, 10000);
            int code = conn.getResponseCode();
            if ((code == 403 || code == 401) && referer != null) {
                conn.disconnect();
                conn = openConnection(urlStr, null, 8000, 10000);
                code = conn.getResponseCode();
            }
            if (code >= 400) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append("\n");
            br.close();
            return sb.toString();
        } catch (Exception e) {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
            return null;
        }
    }

    private String fetchTextUrl(String urlStr) {
        return fetchTextUrlWithReferer(urlStr, PLAYER_REFERER);
    }

    private long downloadAndEncryptWithRetry(Job job, String urlStr, File outFile, String referer) {
        String activeRef = referer;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (job.cancelled.get()) return -1;
            HttpURLConnection conn = null;
            boolean ok = false;
            try {
                conn = openConnection(urlStr, activeRef, 10000, 20000);
                job.conns.add(conn);
                int code = conn.getResponseCode();
                if ((code == 403 || code == 401) && activeRef != null) {
                    job.conns.remove(conn);
                    try { conn.disconnect(); } catch (Exception ignored) {}
                    activeRef = null;
                    conn = openConnection(urlStr, null, 10000, 20000);
                    job.conns.add(conn);
                    code = conn.getResponseCode();
                }
                if (code < 400) {
                    long total = 0;
                    try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(outFile)) {
                        byte[] buf = new byte[IO_BUFFER];
                        int len;
                        while ((len = is.read(buf)) != -1) {
                            if (job.cancelled.get()) { outFile.delete(); return -1; }
                            xor(buf, len);
                            fos.write(buf, 0, len);
                            total += len;
                        }
                    }
                    if (total > 0) { ok = true; return total; } // stream fully read -> socket goes back to keep-alive pool
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) {
                    job.conns.remove(conn);
                    if (!ok) try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
            if (job.cancelled.get()) return -1;
            try { Thread.sleep(250L * (attempt + 1)); } catch (InterruptedException ie) { return -1; }
        }
        return -1;
    }

    private void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}