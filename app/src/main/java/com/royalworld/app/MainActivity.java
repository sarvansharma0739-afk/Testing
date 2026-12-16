package com.royalworld.app;

import android.Manifest;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.content.pm.ActivityInfo;
import android.content.ContentValues;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.BufferedOutputStream;
import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends AppCompatActivity {
    private final AtomicBoolean isAppUpdating = new AtomicBoolean(false);
    private WebView webView;
    private static final byte XOR_KEY = (byte) 0x5A;
    private static final String SECRET_SALT = "RW_KING_2026_SECURE_KEY_9981";
    private static final String PUSH_CHANNEL_ID = "royalworld_push";
    private static final String BUNNY_LIBRARY_ID = "808439";
    // Optional: Paste your Bunny Token Key here if you want offline-independent video signing even when Vercel is off:
    private static final String BUNNY_TOKEN_KEY = "";
    private View customVideoView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private int localStreamPort = 0;
    private ServerSocket vaultServer;
    private final ExecutorService streamPool = Executors.newCachedThreadPool();
    private String pendingDeepLink = null;
    private boolean pageLoaded = false;
    private boolean pageRequested = false;

    private final BroadcastReceiver downloadProgressReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (VideoDownloadService.ACTION_PROGRESS.equals(intent.getAction()) && webView != null) {
                String cid = intent.getStringExtra(VideoDownloadService.EXTRA_CLASS_ID);
                int pct = intent.getIntExtra(VideoDownloadService.EXTRA_PERCENT, 0);
                String status = intent.getStringExtra(VideoDownloadService.EXTRA_STATUS);
                String state = intent.getStringExtra(VideoDownloadService.EXTRA_STATE);
                String js = "if(window.onDownloadProgress){ window.onDownloadProgress("
                    + JSONObject.quote(cid != null ? cid : "") + ","
                    + pct + ","
                    + JSONObject.quote(status != null ? status : "") + ","
                    + JSONObject.quote(state != null ? state : "") + "); }";
                runOnUiThread(() -> webView.evaluateJavascript(js, null));
            }
        }
    };


    private void enableHighestRefreshRate() {
        try {
            Display display = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ? getDisplay()
                : getWindowManager().getDefaultDisplay();
            if (display == null) return;
            Display.Mode current = display.getMode();
            Display.Mode bestMode = current;
            float maxRate = current != null ? current.getRefreshRate() : 60f;
            for (Display.Mode mode : display.getSupportedModes()) {
                boolean sameRes = (current == null)
                    || (mode.getPhysicalWidth() == current.getPhysicalWidth()
                        && mode.getPhysicalHeight() == current.getPhysicalHeight());
                if (sameRes && mode.getRefreshRate() > maxRate) {
                    maxRate = mode.getRefreshRate();
                    bestMode = mode;
                }
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            if (bestMode != null) {
                lp.preferredDisplayModeId = bestMode.getModeId();
                lp.preferredRefreshRate = maxRate;
                getWindow().setAttributes(lp);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 1. ANTI-PIRACY: Block Screenshots & Screen Recording
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setStatusBarColor(Color.parseColor("#080b12"));
        getWindow().setNavigationBarColor(Color.parseColor("#080b12"));
        enableHighestRefreshRate();

        // 2. ENVIRONMENT SECURITY CHECKS
        String securityIssue = checkSecurityEnvironment();
        if (securityIssue != null) {
            new AlertDialog.Builder(this)
                .setTitle("🛡️ Security Alert")
                .setMessage(securityIssue)
                .setCancelable(false)
                .setPositiveButton("Exit", (d, w) -> finishAffinity())
                .show();
            return;
        }

        // 3. Request Notification Permission on Android 13+ (Required for Download Progress & Push Notifications)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
            }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
            && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1002);
        }

        // 4. Safe Firebase Push Topic Subscription (Auto-activates when google-services.json is added)
        try {
            FirebaseMessaging.getInstance().subscribeToTopic("all_students");
        } catch (Throwable ignored) {}

        startLocalVaultStreamServer();

        webView = new WebView(this);
        // (no forced LAYER_TYPE_HARDWARE: it makes the whole WebView one giant texture -> slower scrolling / flicker)
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        webView.setBackgroundColor(Color.parseColor("#080b12"));
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setDatabaseEnabled(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(webView, true);
        } catch (Throwable ignored) {}

        webView.addJavascriptInterface(new RoyalBridge(), "AndroidBridge");
        webView.setDownloadListener((dlUrl, userAgent, contentDisposition, mimetype, contentLength) -> {
            // Block video downloads triggered from inside any web/HTML5 video player; users should use the Save Offline button.
            String mt = mimetype != null ? mimetype.toLowerCase(Locale.ROOT) : "";
            String uLower = dlUrl != null ? dlUrl.toLowerCase(Locale.ROOT) : "";
            if (mt.contains("pdf") || uLower.contains(".pdf")) {
                new RoyalBridge().downloadPdfToPhone(dlUrl, "RoyalWorld_Notes");
            } else {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Offline save ke liye lecture ka Save button use karein.", Toast.LENGTH_SHORT).show());
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customVideoView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customVideoView = view;
                customViewCallback = callback;
                FrameLayout decor = (FrameLayout) getWindow().getDecorView();
                decor.addView(customVideoView, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ));
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                );
            }

            @Override
            public void onHideCustomView() {
                if (customVideoView == null) return;
                FrameLayout decor = (FrameLayout) getWindow().getDecorView();
                decor.removeView(customVideoView);
                customVideoView = null;
                if (customViewCallback != null) customViewCallback.onCustomViewHidden();
                customViewCallback = null;
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrl(request.getUrl().toString());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleUrl(url);
            }

            private boolean isTrustedHost(String url) {
                try {
                    String host = Uri.parse(url).getHost();
                    if (host == null) return false;
                    host = host.toLowerCase(Locale.ROOT);
                    String[] trusted = {"127.0.0.1", "localhost", "royalworldofficial.vercel.app",
                        "mediadelivery.net", "b-cdn.net", "bunnycdn.com", "drive.google.com", "herokuapp.com", "onrender.com"};
                    for (String t : trusted) {
                        if (host.equals(t) || host.endsWith("." + t)) return true;
                    }
                } catch (Exception ignored) {}
                return false;
            }

            private boolean handleUrl(String url) {
                if (url == null) return false;
                if (url.startsWith("royalworld://")) {
                    handleDeepLinkUrl(url);
                    return true;
                }
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    if (isTrustedHost(url)) return false;
                    openInChromeBrowser(url);
                    return true;
                }
                if (url.startsWith("file:") || url.startsWith("about:") || url.startsWith("data:")
                    || url.startsWith("blob:") || url.startsWith("javascript:")) {
                    return false;
                }
                // tel:, mailto:, whatsapp:, tg:, intent: ... -> hand over to the system instead of a blank error page
                try {
                    Intent i = url.startsWith("intent:") ? Intent.parseUri(url, Intent.URI_INTENT_SCHEME) : new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception ignored) {}
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && url.startsWith("file:///android_asset/index.html")) {
                    pageLoaded = true;
                    deliverPendingDeepLink();
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    String u = request.getUrl().toString();
                    if (u.startsWith("http")) {
                        Toast.makeText(MainActivity.this, "\uD83C\uDF10 Page load nahi hua - internet check karke dobara try karein.", Toast.LENGTH_LONG).show();
                        view.post(() -> { if (view.canGoBack()) view.goBack(); });
                    }
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // WebView renderer crashed / was killed by low memory: rebuild the screen instead of crashing the app
                runOnUiThread(() -> recreate());
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                try {
                    String url = request.getUrl().toString();
                    if ("GET".equalsIgnoreCase(request.getMethod()) && (url.contains("mediadelivery.net/embed/") || url.contains("mediadelivery.net/play/"))) {
                        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                        conn.setInstanceFollowRedirects(true);
                        conn.setConnectTimeout(15000);
                        conn.setReadTimeout(15000);
                        conn.setRequestProperty("Referer", "https://royalworldofficial.vercel.app/");
                        conn.setRequestProperty("Origin", "https://royalworldofficial.vercel.app");
                        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
                        int code = conn.getResponseCode();
                        if (code >= 200 && code < 300) {
                            InputStream is = conn.getInputStream();
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            byte[] buf = new byte[8192];
                            int r;
                            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
                            is.close();
                            Map<String, String> headers = new HashMap<>();
                            headers.put("Cache-Control", "no-store");
                            return new WebResourceResponse("text/html", "UTF-8", code, "OK", headers, new ByteArrayInputStream(bos.toByteArray()));
                        }
                    }
                } catch (Exception ignored) {}
                return super.shouldInterceptRequest(view, request);
            }
        });

        // Register Live Download Progress Receiver
        IntentFilter filter = new IntentFilter(VideoDownloadService.ACTION_PROGRESS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(downloadProgressReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(downloadProgressReceiver, filter);
        }

        handleIntent(getIntent());
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { unregisterReceiver(downloadProgressReceiver); } catch (Exception ignored) {}
        try { if (vaultServer != null) vaultServer.close(); } catch (Exception ignored) {}
        streamPool.shutdownNow();
        if (webView != null) {
            try {
                android.view.ViewGroup parent = (android.view.ViewGroup) webView.getParent();
                if (parent != null) parent.removeView(webView);
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
    }

    private String checkSecurityEnvironment() {
        String[] rootPaths = {
            "/system/app/Superuser.apk", "/sbin/su", "/system/bin/su", "/system/xbin/su",
            "/data/local/xbin/su", "/data/local/bin/su", "/system/sd/xbin/su", "/sbin/magisk"
        };
        for (String path : rootPaths) {
            if (new File(path).exists()) {
                return "Rooted device detected! RoyalWorld cannot run on rooted devices to protect course content.";
            }
        }
        if ((Build.BRAND.startsWith("generic") && Build.DEVICE.startsWith("generic"))
            || Build.FINGERPRINT.startsWith("generic")
            || Build.FINGERPRINT.startsWith("unknown")
            || Build.HARDWARE.contains("goldfish")
            || Build.HARDWARE.contains("ranchu")
            || Build.MODEL.contains("google_sdk")
            || Build.MODEL.contains("Emulator")
            || Build.MODEL.contains("Android SDK built for x86")
            || Build.MANUFACTURER.contains("Genymotion")) {
            return "Emulator detected! Please install RoyalWorld on a real Android smartphone.";
        }
        String proxyHost = System.getProperty("http.proxyHost");
        String proxyPort = System.getProperty("http.proxyPort");
        if (proxyHost != null && !proxyHost.isEmpty() && proxyPort != null && !proxyPort.isEmpty()) {
            return "Network Proxy / Packet Sniffer detected! Please disable VPN/Proxy settings and restart the app.";
        }
        return null;
    }

    private HttpURLConnection openHttp(String url, int connectMs, int readMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
        return conn;
    }

    private void openInChromeBrowser(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Unable to open browser", Toast.LENGTH_SHORT).show();
        }
    }

    private void handleDeepLinkUrl(String url) {
        try {
            Uri uri = Uri.parse(url);
            String key = uri.getQueryParameter("key");
            String cid = uri.getQueryParameter("b");
            if (cid == null) cid = uri.getQueryParameter("unlock");
            final String js = "if(window.handleIncomingKeyFromDeepLink){ window.handleIncomingKeyFromDeepLink("
                + JSONObject.quote(key != null ? key : "") + ", "
                + JSONObject.quote(cid != null ? cid : "") + "); }";
            runOnUiThread(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
        } catch (Exception ignored) {}
    }

    /** A deep link that arrives before the page is ready is kept and delivered right after the page finishes loading. */
    private void deliverPendingDeepLink() {
        if (pendingDeepLink == null || !pageLoaded) return;
        String link = pendingDeepLink;
        pendingDeepLink = null;
        handleDeepLinkUrl(link);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (webView == null) return;
        if (intent != null && intent.getData() != null && "royalworld".equals(intent.getData().getScheme())) {
            pendingDeepLink = intent.getData().toString();
            deliverPendingDeepLink();
        }
        // Load the app only once. Re-loading on every notification tap / relaunch used to wipe the user's current screen.
        if (!pageRequested) {
            pageRequested = true;
            webView.loadUrl("file:///android_asset/index.html");
        }
    }

    private void startLocalVaultStreamServer() {
        try {
            // Loopback ONLY: before, any device on the same Wi-Fi could stream the decrypted vault videos.
            vaultServer = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            localStreamPort = vaultServer.getLocalPort();
        } catch (Exception e) {
            return;
        }
        final ServerSocket server = vaultServer;
        new Thread(() -> {
            try {
                while (!server.isClosed()) {
                    final Socket client = server.accept();
                    streamPool.execute(() -> handleStreamClient(client));
                }
            } catch (Exception ignored) {}
        }, "rw-vault-server").start();
    }

    private void handleStreamClient(Socket client) {
        try {
            client.setSoTimeout(20000);
            BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
            String reqLine = in.readLine();
            if (reqLine == null) {
                client.close();
                return;
            }
            // Read ALL request headers first: closing a socket with unread data triggers a TCP reset
            // that can truncate the video response (random "stuck / not playing" bug).
            String rangeHeader = null;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                if (line.regionMatches(true, 0, "range:", 0, 6)) rangeHeader = line.substring(6).trim();
            }

            OutputStream out = new BufferedOutputStream(client.getOutputStream(), 32 * 1024);
            if (reqLine.startsWith("OPTIONS ")) {
                out.write("HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\nAccess-Control-Allow-Headers: Range\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                client.close();
                return;
            }
            if (!reqLine.startsWith("GET ") && !reqLine.startsWith("HEAD ")) {
                client.close();
                return;
            }
            boolean isHead = reqLine.startsWith("HEAD ");
            String[] reqParts = reqLine.split(" ");
            if (reqParts.length < 2) {
                client.close();
                return;
            }
            String pathPart = reqParts[1].split("\\?")[0];
            File vaultDir = new File(getFilesDir(), "rw_vault");

            // Route 1: HLS Offline Vault (/hls/{classId}/index.m3u8 or seg_X.rwts)
            if (pathPart.startsWith("/hls/")) {
                String rel = pathPart.substring(5);
                File target = new File(vaultDir, rel);
                // path traversal guard
                if (rel.contains("..") || !target.getCanonicalPath().startsWith(vaultDir.getCanonicalPath() + File.separator)
                    || !target.exists() || !target.isFile()) {
                    out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    client.close();
                    return;
                }
                boolean isPlaylist = rel.endsWith(".m3u8");
                serveVaultFile(out, target, isPlaylist ? "application/vnd.apple.mpegurl" : "video/mp2t", rangeHeader, !isPlaylist, isHead);
                client.close();
                return;
            }

            // Route 2: Direct MP4 Vault (/{classId}.mp4)
            String classId = pathPart.replace("/", "").replace(".mp4", "");
            File vidFile = new File(vaultDir, classId + ".rwvid");
            if (classId.contains("..") || !vidFile.exists()) {
                out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                client.close();
                return;
            }
            serveVaultFile(out, vidFile, "video/mp4", rangeHeader, true, isHead);
            client.close();
        } catch (Exception ignored) {
            // player closed the connection (seek / pause) - perfectly normal
            try { client.close(); } catch (Exception ignored2) {}
        }
    }

    /** Serves a vault file with proper Range support; decode=true un-XORs the bytes on the fly. */
    private void serveVaultFile(OutputStream out, File file, String contentType, String rangeHeader, boolean decode, boolean isHead) throws Exception {
        long fileLen = file.length();
        long start = 0;
        long end = fileLen - 1;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.toLowerCase(Locale.ROOT).startsWith("bytes=")) {
            try {
                String spec = rangeHeader.substring(6).split(",")[0].trim();
                int dash = spec.indexOf('-');
                String a = spec.substring(0, dash).trim();
                String b = spec.substring(dash + 1).trim();
                if (a.isEmpty()) {
                    start = Math.max(0, fileLen - Long.parseLong(b));
                } else {
                    start = Long.parseLong(a);
                    if (!b.isEmpty()) end = Math.min(end, Long.parseLong(b));
                }
                partial = true;
            } catch (Exception e) {
                start = 0;
                end = fileLen - 1;
                partial = false;
            }
        }
        if (partial && (start >= fileLen || start > end)) {
            out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + fileLen + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return;
        }
        long contentLen = Math.max(0, end - start + 1);
        String headers = (partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n")
            + "Content-Type: " + contentType + "\r\n"
            + "Accept-Ranges: bytes\r\n"
            + "Access-Control-Allow-Origin: *\r\n"
            + "Content-Length: " + contentLen + "\r\n"
            + (partial ? "Content-Range: bytes " + start + "-" + end + "/" + fileLen + "\r\n" : "")
            + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        if (!isHead && contentLen > 0) {
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                raf.seek(start);
                byte[] buf = new byte[64 * 1024];
                long remaining = contentLen;
                while (remaining > 0) {
                    int read = raf.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (read < 0) break;
                    if (decode) {
                        for (int i = 0; i < read; i++) buf[i] = (byte) (buf[i] ^ XOR_KEY);
                    }
                    out.write(buf, 0, read);
                    remaining -= read;
                }
            }
        }
        out.flush();
    }

    @Override
    public void onBackPressed() {
        if (customVideoView != null) {
            if (customViewCallback != null) customViewCallback.onCustomViewHidden();
            return;
        }
        if (webView != null) {
            webView.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : 'exit'", value -> {
                if (value != null && value.contains("handled")) return;
                if (webView.canGoBack()) webView.goBack();
                else super.onBackPressed();
            });
            return;
        }
        super.onBackPressed();
    }

    public class RoyalBridge {
        @JavascriptInterface
        public String fetchSignedVideoUrl(String videoId) {
            if (videoId == null || !videoId.matches("^[a-zA-Z0-9-]+$")) return "";
            try {
                String apiUrl = "https://royalworldofficial.vercel.app/api/sign-video?videoId=" + videoId;
                HttpURLConnection conn = (HttpURLConnection) new URL(apiUrl).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Referer", "https://royalworldofficial.vercel.app/");
                conn.setRequestProperty("Origin", "https://royalworldofficial.vercel.app");
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
                if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();
                    JSONObject obj = new JSONObject(sb.toString());
                    String signed = obj.optString("url", "");
                    if (signed.startsWith("https://")) return signed;
                }
            } catch (Exception ignored) {}
            return "";
        }

        /** Non-blocking version: the result is pushed back to JS (window.__rwSignDone) so the UI never freezes. */
        @JavascriptInterface
        public void fetchSignedVideoUrlAsync(final String videoId, final String requestId) {
            streamPool.execute(() -> {
                String url = fetchSignedVideoUrl(videoId);
                final String js = "if(window.__rwSignDone){window.__rwSignDone("
                    + JSONObject.quote(requestId != null ? requestId : "") + ","
                    + JSONObject.quote(url != null ? url : "") + ");}";
                runOnUiThread(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
            });
        }

        @JavascriptInterface
        public String signBunnyVideo(String videoId) {
            if (BUNNY_TOKEN_KEY == null || BUNNY_TOKEN_KEY.trim().isEmpty()) return "";
            if (videoId == null || !videoId.matches("^[a-zA-Z0-9-]+$")) return "";
            try {
                long expires = (System.currentTimeMillis() / 1000L) + 7200L;
                String raw = BUNNY_TOKEN_KEY.trim() + videoId + expires;
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] hash = md.digest(raw.getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder();
                for (byte b : hash) hex.append(String.format("%02x", b));
                return "https://player.mediadelivery.net/embed/" + BUNNY_LIBRARY_ID + "/" + videoId + "?token=" + hex.toString() + "&expires=" + expires;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void setFullscreenOrientation(boolean landscape) {
            runOnUiThread(() -> setRequestedOrientation(
                landscape ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            ));
        }

        @JavascriptInterface
        public void downloadPdfToPhone(String rawUrl, String title) {
            if (rawUrl == null || rawUrl.trim().isEmpty()) return;
            final String safeTitle = (title != null && !title.trim().isEmpty() ? title.trim() : "RoyalWorld_Notes")
                .replaceAll("[^a-zA-Z0-9._\\- ]", "_").replaceAll("\\s+", "_");
            final String fileName = safeTitle.toLowerCase(Locale.ROOT).endsWith(".pdf") ? safeTitle : (safeTitle + ".pdf");

            emitPdfProgress(fileName, 5, "Connecting...", "downloading");
            streamPool.execute(() -> {
                Uri pendingUri = null;
                File legacyFile = null;
                OutputStream os = null;
                HttpURLConnection conn = null;
                try {
                    String dlUrl = rawUrl.trim();
                    String driveId = null;
                    java.util.regex.Matcher gm = java.util.regex.Pattern.compile("/file/d/([a-zA-Z0-9_-]+)").matcher(dlUrl);
                    if (gm.find()) {
                        driveId = gm.group(1);
                    } else if (dlUrl.contains("drive.google.com") && dlUrl.contains("id=")) {
                        java.util.regex.Matcher gm2 = java.util.regex.Pattern.compile("[?&]id=([a-zA-Z0-9_-]+)").matcher(dlUrl);
                        if (gm2.find()) driveId = gm2.group(1);
                    }
                    if (driveId != null) {
                        dlUrl = "https://drive.usercontent.google.com/download?id=" + driveId + "&export=download&confirm=t";
                    }

                    conn = openHttp(dlUrl, 12000, 20000);
                    int code = conn.getResponseCode();
                    if (code >= 400 && driveId != null) {
                        conn.disconnect();
                        conn = openHttp("https://drive.google.com/uc?export=download&confirm=t&id=" + driveId, 12000, 20000);
                        code = conn.getResponseCode();
                    }
                    if (code >= 400) throw new Exception("HTTP " + code);

                    String ctype = conn.getContentType();
                    if (ctype != null && ctype.toLowerCase(Locale.ROOT).contains("text/html") && driveId != null) {
                        // Google "can't scan for viruses" confirmation page -> follow its confirm form
                        InputStream his = conn.getInputStream();
                        ByteArrayOutputStream hbos = new ByteArrayOutputStream();
                        byte[] hbuf = new byte[8192];
                        int hr;
                        while ((hr = his.read(hbuf)) != -1 && hbos.size() < 262144) hbos.write(hbuf, 0, hr);
                        his.close();
                        conn.disconnect();
                        String html = new String(hbos.toByteArray(), StandardCharsets.UTF_8);
                        java.util.regex.Matcher um = java.util.regex.Pattern.compile("name=\"uuid\"\\s+value=\"([^\"]+)\"").matcher(html);
                        String confirmUrl = "https://drive.usercontent.google.com/download?id=" + driveId + "&export=download&confirm=t";
                        if (um.find()) confirmUrl += "&uuid=" + java.net.URLEncoder.encode(um.group(1), "UTF-8");
                        conn = openHttp(confirmUrl, 12000, 20000);
                        code = conn.getResponseCode();
                        if (code >= 400) throw new Exception("HTTP " + code);
                        ctype = conn.getContentType();
                    }
                    if (ctype != null && ctype.toLowerCase(Locale.ROOT).contains("text/html")) {
                        // Saving this would create a broken "PDF" (it is a web page) - tell the user instead
                        throw new Exception("File open nahi ho paayi (link private ya Drive limit). Link 'Anyone with the link' rakhein.");
                    }

                    long total = conn.getContentLengthLong();
                    InputStream is = conn.getInputStream();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                        cv.put(MediaStore.Downloads.MIME_TYPE, "application/pdf");
                        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RoyalWorld");
                        cv.put(MediaStore.MediaColumns.IS_PENDING, 1); // invisible until fully written -> no half PDFs
                        pendingUri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                        if (pendingUri == null) throw new Exception("Cannot create file in Downloads");
                        os = getContentResolver().openOutputStream(pendingUri);
                    } else {
                        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "RoyalWorld");
                        if (!dir.exists()) dir.mkdirs();
                        legacyFile = new File(dir, fileName);
                        os = new FileOutputStream(legacyFile);
                    }
                    if (os == null) throw new Exception("Cannot open output file");
                    os = new BufferedOutputStream(os, 64 * 1024);

                    byte[] buf = new byte[64 * 1024];
                    long downloaded = 0;
                    long lastEmitTime = 0;
                    int fakePct = 10;
                    int read;
                    while ((read = is.read(buf)) != -1) {
                        os.write(buf, 0, read);
                        downloaded += read;
                        long now = System.currentTimeMillis();
                        if (now - lastEmitTime >= 250) {
                            lastEmitTime = now;
                            int pct;
                            if (total > 0) {
                                pct = (int) Math.min(99, Math.max(5, (downloaded * 100L) / total));
                            } else {
                                fakePct = Math.min(95, fakePct + 6);
                                pct = fakePct;
                            }
                            String mb = String.format(Locale.US, "%.2f MB", downloaded / (1024.0 * 1024.0));
                            emitPdfProgress(fileName, pct, "Downloading (" + mb + ")...", "downloading");
                        }
                    }
                    os.flush();
                    os.close();
                    os = null;
                    is.close();
                    if (downloaded <= 0) throw new Exception("Empty file");
                    if (total > 0 && downloaded < total) throw new Exception("Network interrupted");

                    if (pendingUri != null) {
                        ContentValues done = new ContentValues();
                        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        getContentResolver().update(pendingUri, done, null, null);
                    }

                    String finalMb = String.format(Locale.US, "%.2f MB", downloaded / (1024.0 * 1024.0));
                    emitPdfProgress(fileName, 100, "Saved to Downloads/RoyalWorld (" + finalMb + ")", "done");
                } catch (Exception e) {
                    try { if (os != null) os.close(); } catch (Exception ignored) {}
                    // never leave a broken half-downloaded PDF behind
                    try { if (pendingUri != null) getContentResolver().delete(pendingUri, null, null); } catch (Exception ignored) {}
                    try { if (legacyFile != null) legacyFile.delete(); } catch (Exception ignored) {}
                    emitPdfProgress(fileName, 0, "Download failed: " + e.getMessage(), "error");
                } finally {
                    if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
                }
            });
        }

        private void emitPdfProgress(String name, int pct, String status, String state) {
            String js = "if(window.onPdfDownloadProgress){ window.onPdfDownloadProgress("
                + JSONObject.quote(name) + "," + pct + ","
                + JSONObject.quote(status) + "," + JSONObject.quote(state) + "); }";
            runOnUiThread(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
        }

        @JavascriptInterface
        public void openExternal(String url) {
            openInChromeBrowser(url);
        }

        @JavascriptInterface
        public int getAppVersionCode() {
            try {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    return (int) pi.getLongVersionCode();
                } else {
                    return pi.versionCode;
                }
            } catch (Exception e) {
                return 4;
            }
        }

        // Helper to push live APK update download progress to the in-app progress bar
        private void notifyAppUpdateProgress(int pct, String statusText, String state) {
            String safeStatus = (statusText == null ? "" : statusText)
                .replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").replace("\r", "");
            String safeState = (state == null ? "downloading" : state)
                .replace("\\", "\\\\").replace("'", "\\'");
            final String js = "if(window.onAppUpdateProgress){window.onAppUpdateProgress(" + pct + ",'" + safeStatus + "','" + safeState + "');}";
            runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript(js, null);
            });
        }

        // In-App APK Updater: Downloads new APK with live in-app + Notification progress bar & launches Android Installer
        @JavascriptInterface
        public void downloadAndInstallUpdate(String apkUrl) {
            if (apkUrl == null || apkUrl.trim().isEmpty()) return;
            if (!isAppUpdating.compareAndSet(false, true)) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "⏳ Update already downloading...", Toast.LENGTH_SHORT).show());
                return;
            }
            notifyAppUpdateProgress(0, "Connecting to update server...", "downloading");
            new Thread(() -> {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    NotificationChannel ch = new NotificationChannel("royalworld_updates", "App Updates", NotificationManager.IMPORTANCE_LOW);
                    nm.createNotificationChannel(ch);
                }
                int updNotifId = 5005;
                File outFile = new File(getExternalFilesDir(null), "RoyalWorld-Update.apk");
                HttpURLConnection conn = null;
                InputStream is = null;
                FileOutputStream fos = null;
                try {
                    String currentUrl = apkUrl.trim();
                    int redirectCount = 0;
                    while (redirectCount < 8) {
                        conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                        conn.setInstanceFollowRedirects(false);
                        conn.setConnectTimeout(20000);
                        conn.setReadTimeout(35000);
                        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36");
                        int code = conn.getResponseCode();
                        if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
                                || code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308) {
                            String loc = conn.getHeaderField("Location");
                            conn.disconnect();
                            if (loc == null || loc.isEmpty()) throw new Exception("Empty redirect");
                            currentUrl = new URL(new URL(currentUrl), loc).toString();
                            redirectCount++;
                            continue;
                        }
                        if (code >= 400) throw new Exception("HTTP " + code);
                        String ct = conn.getContentType() != null ? conn.getContentType().toLowerCase(Locale.ROOT) : "";
                        if (ct.contains("text/html") && currentUrl.contains("drive.google.com") && redirectCount < 6) {
                            // Handle Google Drive large-file virus-scan confirmation page
                            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                            StringBuilder sb = new StringBuilder();
                            String ln;
                            while ((ln = br.readLine()) != null && sb.length() < 120000) sb.append(ln);
                            br.close();
                            conn.disconnect();
                            String htmlBody = sb.toString();
                            java.util.regex.Matcher mId = java.util.regex.Pattern.compile("name=\"id\" value=\"([^\"]+)\"").matcher(htmlBody);
                            java.util.regex.Matcher mConf = java.util.regex.Pattern.compile("name=\"confirm\" value=\"([^\"]+)\"").matcher(htmlBody);
                            java.util.regex.Matcher mUuid = java.util.regex.Pattern.compile("name=\"uuid\" value=\"([^\"]+)\"").matcher(htmlBody);
                            if (mId.find()) {
                                String fid = mId.group(1);
                                String conf = mConf.find() ? mConf.group(1) : "t";
                                String nextUrl = "https://drive.usercontent.google.com/download?id=" + fid + "&export=download&confirm=" + conf;
                                if (mUuid.find()) nextUrl += "&uuid=" + mUuid.group(1);
                                currentUrl = nextUrl;
                                redirectCount++;
                                continue;
                            }
                            throw new Exception("Update link returned HTML instead of APK");
                        }
                        break;
                    }
                    if (conn == null) throw new Exception("Connection failed");

                    long totalLen = conn.getContentLengthLong();
                    if (outFile.exists()) outFile.delete();
                    is = conn.getInputStream();
                    fos = new FileOutputStream(outFile);
                    byte[] buf = new byte[65536];
                    int len;
                    long downloaded = 0;
                    long lastTick = 0;

                    while ((len = is.read(buf)) != -1) {
                        fos.write(buf, 0, len);
                        downloaded += len;
                        long now = System.currentTimeMillis();
                        if (now - lastTick >= 250) {
                            lastTick = now;
                            int pct = totalLen > 0 ? (int) Math.min(99, (downloaded * 100L) / totalLen) : -1;
                            double dlMb = downloaded / (1024.0 * 1024.0);
                            String statusText = totalLen > 0
                                ? String.format(Locale.US, "%.1f MB / %.1f MB downloaded", dlMb, totalLen / (1024.0 * 1024.0))
                                : String.format(Locale.US, "%.1f MB downloaded...", dlMb);
                            NotificationCompat.Builder b = new NotificationCompat.Builder(MainActivity.this, "royalworld_updates")
                                .setSmallIcon(android.R.drawable.stat_sys_download)
                                .setContentTitle("Updating RoyalWorld")
                                .setContentText(pct >= 0 ? (pct + "% • " + statusText) : statusText)
                                .setOnlyAlertOnce(true)
                                .setOngoing(true)
                                .setProgress(100, Math.max(0, pct), totalLen <= 0);
                            nm.notify(updNotifId, b.build());
                            notifyAppUpdateProgress(pct, statusText, "downloading");
                        }
                    }
                    fos.flush();
                    fos.close(); fos = null;
                    is.close(); is = null;
                    conn.disconnect(); conn = null;
                    nm.cancel(updNotifId);

                    if (outFile.length() < 100000) {
                        outFile.delete();
                        throw new Exception("Downloaded APK file is incomplete");
                    }

                    notifyAppUpdateProgress(100, "Download complete! Opening installer...", "done");

                    runOnUiThread(() -> {
                        try {
                            Uri apkUri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fileprovider", outFile);
                            Intent installIntent = new Intent(Intent.ACTION_VIEW);
                            installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive");
                            installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(installIntent);
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "Open Downloads to install update: " + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (Exception e) {
                    try { if (fos != null) fos.close(); } catch (Throwable ignored) {}
                    try { if (is != null) is.close(); } catch (Throwable ignored) {}
                    try { if (conn != null) conn.disconnect(); } catch (Throwable ignored) {}
                    try { if (outFile.exists()) outFile.delete(); } catch (Throwable ignored) {}
                    nm.cancel(updNotifId);
                    final String errMsg = e.getMessage() != null ? e.getMessage() : "Network error";
                    notifyAppUpdateProgress(0, "Download failed: " + errMsg, "error");
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "❌ Update download failed: " + errMsg, Toast.LENGTH_LONG).show());
                } finally {
                    isAppUpdating.set(false);
                }
            }).start();
        }

        // Instant Local Push Notification triggered from RoyalWorld-Admin.html via royal_data.enc
        @JavascriptInterface
        public void showLocalNotification(String noticeId, String title, String message) {
            if (noticeId == null || noticeId.isEmpty() || title == null || title.isEmpty()) return;
            android.content.SharedPreferences prefs = getSharedPreferences("rw_seen_notices", Context.MODE_PRIVATE);
            if (prefs.getBoolean(noticeId, false)) return;
            prefs.edit().putBoolean(noticeId, true).apply();

            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(PUSH_CHANNEL_ID, "RoyalWorld Announcements", NotificationManager.IMPORTANCE_HIGH);
                nm.createNotificationChannel(ch);
            }
            Intent intent = new Intent(MainActivity.this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
            NotificationCompat.Builder b = new NotificationCompat.Builder(MainActivity.this, PUSH_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi);
            nm.notify(noticeId.hashCode(), b.build());
        }

        @JavascriptInterface
        public String getDeviceId() {
            String androidId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
            return androidId != null ? androidId : "RW_DEVICE";
        }

        @JavascriptInterface
        public boolean verifyAccessKey(String inputKey) {
            if (inputKey == null) return false;
            String clean = inputKey.trim().toUpperCase(Locale.ROOT);
            String[] parts = clean.split("-");
            if (parts.length != 4 || !"RW".equals(parts[0])) return false;

            String tsHex = parts[1];
            String nonce = parts[2];
            String sig = parts[3];
            if (tsHex.length() != 8 || nonce.length() != 4 || sig.length() != 8) return false;

            try {
                android.content.SharedPreferences prefs = getSharedPreferences("rw_burned_keys", Context.MODE_PRIVATE);
                if (prefs.getBoolean(clean, false)) return false;

                long keyEpochSec = Long.parseLong(tsHex, 16);
                long nowSec = System.currentTimeMillis() / 1000L;
                if (nowSec - keyEpochSec > 900L || keyEpochSec - nowSec > 120L) return false;

                String devId = getDeviceId().toUpperCase(Locale.ROOT);
                String expectedSig = computeKeySignature(devId, tsHex, nonce);
                if (expectedSig.equals(sig)) {
                    prefs.edit().putBoolean(clean, true).apply();
                    return true;
                }
            } catch (Exception ignored) {}
            return false;
        }

        private String computeKeySignature(String devId, String tsHex, String nonce) throws Exception {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String payload = SECRET_SALT + ":" + devId + ":" + tsHex + ":" + nonce;
            byte[] hash = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 4; i++) hex.append(String.format("%02X", hash[i]));
            return hex.toString();
        }

        @JavascriptInterface
        public void downloadNoteToDevice(String url, String fileName) {
            try {
                DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                request.setTitle(fileName);
                request.setDescription("Downloading RoyalWorld PDF Notes...");
                request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName + ".pdf");
                DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                dm.enqueue(request);
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "📥 Downloading PDF to Phone Downloads...", Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                openExternal(url);
            }
        }

        @JavascriptInterface
        public void saveOfflineVideo(String classId, String title, String videoUrl) {
            saveOfflineVideoWithMeta(classId, title, videoUrl, "RoyalWorld Batch", "General", "Lec");
        }

        @JavascriptInterface
        public void saveOfflineVideoWithMeta(String classId, String title, String videoUrl, String courseTitle, String chapter, String lecNum) {
            if (videoUrl == null || videoUrl.trim().isEmpty()) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "⚠️ Video link not available.", Toast.LENGTH_SHORT).show());
                return;
            }
            String finalUrl = videoUrl.trim();
            if (finalUrl.contains("mediadelivery.net/")) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})").matcher(finalUrl);
                if (m.find()) {
                    String signed = signBunnyVideo(m.group(1));
                    if (signed != null && !signed.isEmpty()) finalUrl = signed;
                }
            }
            Intent intent = new Intent(MainActivity.this, VideoDownloadService.class);
            intent.setAction(VideoDownloadService.ACTION_START);
            intent.putExtra(VideoDownloadService.EXTRA_CLASS_ID, classId);
            intent.putExtra(VideoDownloadService.EXTRA_TITLE, title);
            intent.putExtra(VideoDownloadService.EXTRA_URL, finalUrl);
            intent.putExtra(VideoDownloadService.EXTRA_QUALITY, "480p");
            intent.putExtra(VideoDownloadService.EXTRA_COURSE, courseTitle != null ? courseTitle : "Course");
            intent.putExtra(VideoDownloadService.EXTRA_CHAPTER, chapter != null ? chapter : "Chapter");
            intent.putExtra(VideoDownloadService.EXTRA_LEC_NUM, lecNum != null ? lecNum : "Lec");
            ContextCompat.startForegroundService(MainActivity.this, intent);
        }

        @JavascriptInterface
        public void saveOfflineVideoWithQuality(String classId, String title, String videoUrl, String quality) {
            if (videoUrl == null || videoUrl.trim().isEmpty()) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "⚠️ Video link not available.", Toast.LENGTH_SHORT).show());
                return;
            }
            Intent intent = new Intent(MainActivity.this, VideoDownloadService.class);
            intent.setAction(VideoDownloadService.ACTION_START);
            intent.putExtra(VideoDownloadService.EXTRA_CLASS_ID, classId);
            intent.putExtra(VideoDownloadService.EXTRA_TITLE, title);
            intent.putExtra(VideoDownloadService.EXTRA_URL, videoUrl.trim());
            intent.putExtra(VideoDownloadService.EXTRA_QUALITY, quality);
            ContextCompat.startForegroundService(MainActivity.this, intent);
        }

        @JavascriptInterface
        public void cancelOfflineDownload(String classId) {
            Intent intent = new Intent(MainActivity.this, VideoDownloadService.class);
            intent.setAction(VideoDownloadService.ACTION_CANCEL);
            intent.putExtra(VideoDownloadService.EXTRA_CLASS_ID, classId);
            startService(intent);
        }

        @JavascriptInterface
        public String getLocalStreamUrl(String classId) {
            File hlsPlaylist = new File(new File(new File(getFilesDir(), "rw_vault"), classId), "index.m3u8");
            if (hlsPlaylist.exists()) {
                return "http://127.0.0.1:" + localStreamPort + "/hls/" + classId + "/index.m3u8";
            }
            return "http://127.0.0.1:" + localStreamPort + "/" + classId + ".mp4";
        }

        @JavascriptInterface
        public String getOfflineVideos() {
            JSONArray arr = new JSONArray();
            try {
                File privateDir = new File(getFilesDir(), "rw_vault");
                if (privateDir.exists()) {
                    File[] files = privateDir.listFiles((dir, name) -> name.endsWith(".json"));
                    if (files != null) {
                        for (File f : files) {
                            java.util.Scanner s = new java.util.Scanner(f).useDelimiter("\\A");
                            String content = s.hasNext() ? s.next() : "";
                            s.close();
                            JSONObject meta = new JSONObject(content);
                            if (!meta.has("classId")) meta.put("classId", meta.optString("id", ""));
                            arr.put(meta);
                        }
                    }
                }
            } catch (Exception ignored) {}
            return arr.toString();
        }

        @JavascriptInterface
        public void deleteOfflineVideo(String classId) {
            File privateDir = new File(getFilesDir(), "rw_vault");
            new File(privateDir, classId + ".rwvid").delete();
            new File(privateDir, classId + ".json").delete();
            File hlsDir = new File(privateDir, classId);
            if (hlsDir.exists() && hlsDir.isDirectory()) {
                File[] children = hlsDir.listFiles();
                if (children != null) {
                    for (File c : children) c.delete();
                }
                hlsDir.delete();
            }
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "🗑️ Deleted from Offline Vault", Toast.LENGTH_SHORT).show());
        }
    }
}