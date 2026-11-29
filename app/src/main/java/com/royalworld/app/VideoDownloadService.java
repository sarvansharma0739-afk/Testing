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
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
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

    private static final int SEGMENT_THREADS = 8;
    private static final int IO_BUFFER = 64 * 1024;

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
        try { System.setProperty("http.maxConnections", "16"); } catch (Throwable ignored) {}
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

            // Case A: Direct MP4 Link
            if (rawUrl.endsWith(".mp4") || rawUrl.contains(".mp4?")) {
                downloadDirectMp4(job, vaultRoot, title, requestedQuality, rawUrl, courseTitle, chapterName, lecNum);
                return;
            }

            // Case B: Bunny.net HLS (.m3u8)
            String videoUuid = extractUuid(rawUrl);
            if (videoUuid == null) {
                throw new Exception("Invalid Bunny video link");
            }

            // Step 1: resolve playlist (signed-embed route and direct-CDN route race in parallel -> fast start)
            String[] resolved = resolveBunnyHlsPlaylist(rawUrl, videoUuid, requestedQuality);
            if (job.cancelled.get()) return;
            if (resolved == null) {
                throw new Exception("Stream not reachable on Bunny CDN");
            }

            String activeQuality = resolved[0];
            String playlistText = resolved[1];
            String baseSegmentUrl = resolved[2];

            // Parse segments
            String[] lines = playlistText.split("\\r?\\n");
            List<String> segmentUrls = new ArrayList<>();
            List<String> playlistOutputLines = new ArrayList<>();
            int segIdx = 0;

            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                if (trimmed.startsWith("#")) {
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

            // Parallel segment download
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
                    long bytes = downloadAndEncryptWithRetry(job, segUrl, outSeg);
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

            // Write local index.m3u8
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

        } catch (Exception e) {
            if (job.cancelled.get()) return;
            String msg = e.getMessage() != null ? e.getMessage() : "Unknown error";
            notifyFinished("\u274C Download Failed: " + title, msg, false, classId.hashCode());
            sendProgressBroadcast(classId, 0, "Failed: " + msg, "error");
        }
    }

    private void downloadDirectMp4(Job job, File vaultRoot, String title, String qLabel, String mp4Url,
                                   String courseTitle, String chapterName, String lecNum) throws Exception {
        final String classId = job.classId;
        File outFile = new File(vaultRoot, classId + ".rwvid");
        HttpURLConnection conn = openConnection(mp4Url, PLAYER_REFERER, 12000, 30000);
        job.conns.add(conn);
        long total = 0;
        try {
            if (conn.getResponseCode() >= 400) throw new Exception("HTTP " + conn.getResponseCode());
            long contentLength = conn.getContentLengthLong();
            long lastUpdate = 0;
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(outFile)) {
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
                        int pct = contentLength > 0 ? (int) Math.min(99, (total * 100L) / contentLength) : 50;
                        String mb = String.format(Locale.US, "%.1f MB", total / (1024.0 * 1024.0));
                        String status = pct + "% \u2022 " + mb;
                        postProgress(job, title, status, pct);
                        if (!job.cancelled.get()) sendProgressBroadcast(classId, pct, status, "downloading");
                    }
                }
            }
            if (job.cancelled.get()) { outFile.delete(); return; }
            if (contentLength > 0 && total < contentLength) {
                outFile.delete();
                throw new Exception("Network interrupted during download");
            }
        } catch (Exception e) {
            outFile.delete();
            if (job.cancelled.get()) return; // sockets were force-closed by cancel
            throw e;
        } finally {
            job.conns.remove(conn);
            conn.disconnect();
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
        conn.setRequestProperty("Referer", referer);
        if (referer.endsWith("/")) conn.setRequestProperty("Origin", referer.substring(0, referer.length() - 1));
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
                        String[] picked = pickVariantFromMaster(masterHtml, foundMaster, requestedQuality);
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
            String[] picked = pickVariantFromMaster(master, directMasterUrl, requestedQuality);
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

    private String[] pickVariantFromMaster(String master, String masterUrl, String requestedQuality) {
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
                    String subText = fetchTextUrl(subUrl);
                    if (subText != null && subText.contains("#EXTM3U")) {
                        return new String[]{p, subText, subUrl};
                    }
                }
            }
        }
        for (String v : variants) {
            String subUrl = resolveRelativeUrl(masterUrl, v);
            if (!subUrl.contains("?") && !masterQuery.isEmpty()) subUrl += masterQuery;
            String subText = fetchTextUrl(subUrl);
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
            if (conn.getResponseCode() >= 400) return null;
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

    private long downloadAndEncryptWithRetry(Job job, String urlStr, File outFile) {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (job.cancelled.get()) return -1;
            HttpURLConnection conn = null;
            boolean ok = false;
            try {
                conn = openConnection(urlStr, PLAYER_REFERER, 10000, 20000);
                job.conns.add(conn);
                if (conn.getResponseCode() < 400) {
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
