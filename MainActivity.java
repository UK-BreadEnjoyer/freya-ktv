package com.cameron.ktvhost;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLException;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.mapper.VideoFormat;
import com.yausername.youtubedl_android.mapper.VideoInfo;
import java.io.File;

import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Freya KTV shell: fullscreen landscape WebView (assets/index.html) plus a
 * tiny LAN HTTP server so guests can browse the catalogue and request songs
 * from their phones.
 *
 * JS bridge is exposed as window.KtvHost:
 *   getServerInfo()       -> JSON string {"ip","port","code","url"}
 *   getPendingRequests()  -> JSON string array of {"songId","name","ts"},
 *                            and clears the pending list
 *   setCatalogue(json)    -> catalogue JSON string served at GET /api/songs
 *   setFullscreen(bool)   -> immersive fullscreen on/off
 *   toast(msg)            -> native toast
 *   openInBrave(url)      -> ACTION_VIEW in com.brave.browser (fallback:
 *                            default browser). The WebView cannot use
 *                            Brave's ad-blocking, so YouTube embed ads may
 *                            show in-app; Brave plays on youtube.com.
 *
 * Guest server (port 8765):
 *   GET  /              -> assets/guest.html
 *   GET  /yt-embed.html -> official YouTube IFrame embed page (stream only,
 *                          no downloading). In the app the host page loads
 *                          it from https://com.cameron.ktvhost/yt-embed.html,
 *                          intercepted below and served from assets, so
 *                          YouTube receives the app ID as Referer identity
 *                          (its error 153 requirement) instead of a
 *                          file:// or 127.0.0.1 origin it rejects.
 *   GET  /api/songs     -> catalogue JSON (default "[]")
 *   GET  /api/ytsearch?code=&q= -> YouTube search metadata via public
 *                          Invidious/Piped instances (no API key needed);
 *                          403 on wrong code, 502 if all instances fail
 *   POST /api/queue     -> {"code","songId","name"} or
 *                          {"code","name","youtube":{"videoId","title",
 *                          "channel","duration"}}; 403 on wrong code,
 *                          400 on missing/invalid song, 200 {"ok":true}
 */
public class MainActivity extends Activity {

    private static final int PORT = 8765;
    private static final int FILE_CHOOSER_REQUEST = 1001;
    // YouTube embed identity: https:// + Android application ID, per
    // YouTube's Required Minimum Functionality (Referer identification).
    private static final String EMBED_HOST = "com.cameron.ktvhost";

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;

    private final String roomCode =
            String.format(Locale.US, "%04d", new SecureRandom().nextInt(10000));
    private volatile String catalogueJson = "[]";
    private final List<JSONObject> pendingRequests = new CopyOnWriteArrayList<>();

    private ServerSocket serverSocket;
    private Thread serverThread;
    private volatile boolean serverRunning = false;
    private volatile boolean ytdlReady = false;
    private volatile String ytdlInitError = null;
    private final ExecutorService ytdlExecutor = Executors.newSingleThreadExecutor();

    // ------------------------------------------------------------------ UI

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        // Host page is file://; the YouTube embed iframe is http://127.0.0.1.
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // YouTube embed may show "video unavailable" without third-party cookies.
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if ("https".equals(url.getScheme())
                        && EMBED_HOST.equals(url.getHost())
                        && "/yt-embed.html".equals(url.getPath())) {
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Cache-Control", "no-store");
                    headers.put("Referrer-Policy",
                            "strict-origin-when-cross-origin");
                    return new WebResourceResponse(
                            "text/html", "utf-8", 200, "OK", headers,
                            new ByteArrayInputStream(readAsset("yt-embed.html")
                                    .getBytes(StandardCharsets.UTF_8)));
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view,
                                                    WebResourceRequest request) {
                Uri url = request.getUrl();
                String scheme = url.getScheme();
                if (!request.isForMainFrame()
                        || "file".equals(scheme) || "about".equals(scheme)
                        || "data".equals(scheme) || "blob".equals(scheme)) {
                    return false;
                }
                if (("http".equals(scheme) || "https".equals(scheme))
                        && ("127.0.0.1".equals(url.getHost())
                            || "localhost".equals(url.getHost())
                            || EMBED_HOST.equals(url.getHost()))) {
                    return false;
                }
                // External links (e.g. youtube.com) open in Brave/browser,
                // never navigate the host page away.
                openInBrave(url.toString());
                return true;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                                             ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;

                // Accept whatever the page asked for; default to media + text
                // (audio/video songs, .lrc/.txt lyrics).
                String[] accept = params.getAcceptTypes();
                List<String> mimeTypes = new ArrayList<>();
                if (accept != null) {
                    for (String type : accept) {
                        if (type != null && type.contains("/")) {
                            mimeTypes.add(type.trim());
                        }
                    }
                }
                if (mimeTypes.isEmpty()) {
                    mimeTypes.add("audio/*");
                    mimeTypes.add("video/*");
                    mimeTypes.add("text/*");
                }

                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES,
                        mimeTypes.toArray(new String[0]));
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

                try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    filePathCallback = null;
                    callback.onReceiveValue(null);
                    Toast.makeText(MainActivity.this,
                            "No file picker available", Toast.LENGTH_SHORT).show();
                }
                return true;
            }
        });

        webView.addJavascriptInterface(new Bridge(), "KtvHost");
        webView.loadUrl("file:///android_asset/index.html");

        setFullscreen(true);
        // Initialize on-device yt-dlp + FFmpeg engine in background thread
        new Thread(() -> {
            try {
                YoutubeDL.getInstance().init(getApplicationContext());
                FFmpeg.getInstance().init(getApplicationContext());
                ytdlReady = true;
            } catch (YoutubeDLException e) {
                ytdlInitError = e.getMessage();
            }
        }).start();

        startServer();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != FILE_CHOOSER_REQUEST || filePathCallback == null) {
            return;
        }
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                results = new Uri[count];
                for (int i = 0; i < count; i++) {
                    results[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        filePathCallback.onReceiveValue(results);
        filePathCallback = null;
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        stopServer();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private void setFullscreen(final boolean fullscreen) {
        runOnUiThread(() -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController controller =
                        getWindow().getInsetsController();
                if (controller != null) {
                    if (fullscreen) {
                        controller.hide(WindowInsets.Type.systemBars());
                        controller.setSystemBarsBehavior(
                                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    } else {
                        controller.show(WindowInsets.Type.systemBars());
                    }
                }
            } else {
                int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                if (fullscreen) {
                    flags |= View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
                }
                getWindow().getDecorView().setSystemUiVisibility(flags);
            }
        });
    }

    // -------------------------------------------------------------- Bridge

    private class Bridge {

        /** {"ip":"192.168.1.20","port":8765,"code":"1234","url":"http://.../?code=1234"} */
        @JavascriptInterface
        public String getServerInfo() {
            try {
                String ip = getLanIp();
                JSONObject info = new JSONObject();
                info.put("ip", ip);
                info.put("port", PORT);
                info.put("code", roomCode);
                info.put("url", "http://" + ip + ":" + PORT + "/?code=" + roomCode);
                return info.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        /** JSON array of queued guest requests; clears the pending list. */
        @JavascriptInterface
        public String getPendingRequests() {
            JSONArray array = new JSONArray();
            for (JSONObject request : pendingRequests) {
                array.put(request);
            }
            pendingRequests.clear();
            return array.toString();
        }

        /** Catalogue JSON string served verbatim at GET /api/songs. */
        @JavascriptInterface
        public void setCatalogue(String json) {
            catalogueJson = (json == null || json.trim().isEmpty()) ? "[]" : json;
        }

        @JavascriptInterface
        public void setFullscreen(boolean fullscreen) {
            MainActivity.this.setFullscreen(fullscreen);
        }

        @JavascriptInterface
        public void toast(String message) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    message == null ? "" : message, Toast.LENGTH_SHORT).show());
        }

        /**
         * Open a URL in Brave (com.brave.browser) so its Shields/ad-blocking
         * apply - the in-app WebView cannot use them. Falls back to the
         * default browser with a toast if Brave is not installed.
         * Only http/https URLs are accepted.
         */

        @JavascriptInterface
        public String ytGetStatus() {
            try {
                JSONObject o = new JSONObject();
                o.put("ready", ytdlReady);
                o.put("error", ytdlInitError == null ? JSONObject.NULL : ytdlInitError);
                return o.toString();
            } catch (Exception e) {
                return "{\"ready\":false,\"error\":\"status_err\"}";
            }
        }

        @JavascriptInterface
        public void ytFetchInfo(final String url) {
            ytdlExecutor.execute(() -> {
                JSONObject res = new JSONObject();
                try {
                    if (!ytdlReady) {
                        throw new Exception(ytdlInitError != null ? ytdlInitError : "Engine still initializing, try again in a moment.");
                    }
                    YoutubeDLRequest req = new YoutubeDLRequest(url);
                    VideoInfo info = YoutubeDL.getInstance().getInfo(req);
                    res.put("ok", true);
                    res.put("title", info.getTitle() != null ? info.getTitle() : "Untitled");
                    JSONArray formatsArr = new JSONArray();
                    if (info.getFormats() != null) {
                        for (VideoFormat vf : info.getFormats()) {
                            String ext = vf.getExt();
                            if (ext == null || (!ext.equals("mp4") && !ext.equals("m4a") && !ext.equals("webm"))) continue;
                            long sizeBytes = vf.getFileSize();
                            if (sizeBytes <= 0) sizeBytes = vf.getFileSizeApproximate();
                            if (sizeBytes <= 0) continue;
                            boolean hasV = vf.getVcodec() != null && !vf.getVcodec().equals("none");
                            boolean hasA = vf.getAcodec() != null && !vf.getAcodec().equals("none");
                            JSONObject f = new JSONObject();
                            f.put("format_id", vf.getFormatId());
                            f.put("ext", ext);
                            f.put("resolution", vf.getResolution() != null ? vf.getResolution() : "audio only");
                            f.put("kind", (hasV && hasA) ? "video+audio" : (hasV ? "video" : "audio"));
                            f.put("size_mb", Math.round((sizeBytes / (1024.0 * 1024.0)) * 10.0) / 10.0);
                            formatsArr.put(f);
                        }
                    }
                    res.put("formats", formatsArr);
                } catch (Exception e) {
                    try {
                        res.put("ok", false);
                        res.put("error", e.getMessage() != null ? e.getMessage() : "Failed to fetch video info");
                    } catch (Exception ignored) {}
                }
                final String payload = res.toString();
                runOnUiThread(() -> webView.evaluateJavascript(
                    "window.onYtInfo && window.onYtInfo(" + payload + ");", null));
            });
        }

        @JavascriptInterface
        public void ytDownload(final String url, final String formatId) {
            ytdlExecutor.execute(() -> {
                JSONObject res = new JSONObject();
                try {
                    if (!ytdlReady) {
                        throw new Exception("Engine still initializing.");
                    }
                    File outDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "FreyaKTV");
                    if (!outDir.exists()) outDir.mkdirs();
                    YoutubeDLRequest req = new YoutubeDLRequest(url);
                    req.addOption("--no-mtime");
                    req.addOption("-f", formatId + "+bestaudio/best");
                    req.addOption("--merge-output-format", "mp4");
                    req.addOption("-o", outDir.getAbsolutePath() + "/%(title)s_%(format_id)s.%(ext)s");
                    YoutubeDL.getInstance().execute(req, (progress, etaInSeconds, line) -> {
                        final int pct = Math.round(progress);
                        final long eta = etaInSeconds;
                        runOnUiThread(() -> webView.evaluateJavascript(
                            "window.onYtProgress && window.onYtProgress(" + pct + "," + eta + ");", null));
                        return kotlin.Unit.INSTANCE;
                    });
                    res.put("ok", true);
                    res.put("folder", outDir.getAbsolutePath());
                } catch (Exception e) {
                    try {
                        res.put("ok", false);
                        res.put("error", e.getMessage() != null ? e.getMessage() : "Download failed");
                    } catch (Exception ignored) {}
                }
                final String payload = res.toString();
                runOnUiThread(() -> webView.evaluateJavascript(
                    "window.onYtDone && window.onYtDone(" + payload + ");", null));
            });
        }

        @JavascriptInterface
        public void ytUpdateEngine() {
            ytdlExecutor.execute(() -> {
                String msg;
                try {
                    YoutubeDL.UpdateStatus status = YoutubeDL.getInstance().updateYoutubeDL(getApplicationContext(), YoutubeDL.UpdateChannel.STABLE);
                    msg = "yt-dlp update: " + String.valueOf(status);
                } catch (Exception e) {
                    msg = "Update failed: " + e.getMessage();
                }
                final String finalMsg = msg;
                runOnUiThread(() -> Toast.makeText(MainActivity.this, finalMsg, Toast.LENGTH_LONG).show());
            });
        }

        @JavascriptInterface
        public void openInBrave(String url) {
            MainActivity.this.openInBrave(url);
        }
    }

    private void openInBrave(String url) {
        if (url == null) {
            return;
        }
        Uri uri = Uri.parse(url.trim());
        String scheme = uri.getScheme();
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            return;
        }
        runOnUiThread(() -> {
            Intent brave = new Intent(Intent.ACTION_VIEW, uri);
            brave.setPackage("com.brave.browser");
            brave.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(brave);
            } catch (ActivityNotFoundException e) {
                Toast.makeText(MainActivity.this,
                        "Brave not installed - opening default browser",
                        Toast.LENGTH_SHORT).show();
                try {
                    Intent fallback = new Intent(Intent.ACTION_VIEW, uri);
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(fallback);
                } catch (ActivityNotFoundException ignored) {
                    Toast.makeText(MainActivity.this,
                            "No browser available", Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    // --------------------------------------------------------- LAN address

    private String getLanIp() {
        String fallback = null;
        try {
            List<NetworkInterface> interfaces =
                    Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface iface : interfaces) {
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                for (InetAddress address :
                        Collections.list(iface.getInetAddresses())) {
                    if (address instanceof Inet4Address
                            && !address.isLoopbackAddress()) {
                        String ip = address.getHostAddress();
                        if (address.isSiteLocalAddress()) {
                            // Prefer Wi-Fi / Ethernet style interfaces.
                            String name = iface.getName().toLowerCase(Locale.US);
                            if (name.startsWith("wlan") || name.startsWith("eth")
                                    || name.startsWith("ap")) {
                                return ip;
                            }
                            if (fallback == null) {
                                fallback = ip;
                            }
                        } else if (fallback == null) {
                            fallback = ip;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // fall through to fallback
        }
        return fallback != null ? fallback : "127.0.0.1";
    }

    // ---------------------------------------------------------- HTTP server

    private void startServer() {
        serverRunning = true;
        serverThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(PORT);
                while (serverRunning) {
                    Socket client = serverSocket.accept();
                    new Thread(() -> handleClient(client)).start();
                }
            } catch (IOException e) {
                if (serverRunning) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            "Guest server failed to start on port " + PORT,
                            Toast.LENGTH_LONG).show());
                }
            }
        }, "ktv-guest-server");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void stopServer() {
        serverRunning = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
        }
    }

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(10000);
            InputStream in = client.getInputStream();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));

            String requestLine = reader.readLine();
            if (requestLine == null) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                send(client, 400, "application/json", "{\"ok\":false,\"error\":\"bad request\"}");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String path = parts[1];
            String query = "";
            int queryIndex = path.indexOf('?');
            if (queryIndex >= 0) {
                query = path.substring(queryIndex + 1);
                path = path.substring(0, queryIndex);
            }

            int contentLength = 0;
            String header;
            while ((header = reader.readLine()) != null && !header.isEmpty()) {
                int colon = header.indexOf(':');
                if (colon > 0 && header.substring(0, colon).trim()
                        .equalsIgnoreCase("Content-Length")) {
                    try {
                        contentLength = Integer.parseInt(
                                header.substring(colon + 1).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            String body = "";
            if (contentLength > 0) {
                char[] buffer = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = reader.read(buffer, read, contentLength - read);
                    if (n < 0) {
                        break;
                    }
                    read += n;
                }
                body = new String(buffer, 0, read);
            }

            if ("OPTIONS".equals(method)) {
                send(client, 204, "text/plain", "");
            } else if ("GET".equals(method)
                    && ("/".equals(path) || "/index.html".equals(path))) {
                send(client, 200, "text/html; charset=utf-8", readAsset("guest.html"));
            } else if ("GET".equals(method) && "/yt-embed.html".equals(path)) {
                send(client, 200, "text/html; charset=utf-8", readAsset("yt-embed.html"));
            } else if ("GET".equals(method) && "/api/ytsearch".equals(path)) {
                handleYtSearch(client, query);
            } else if ("GET".equals(method) && "/api/songs".equals(path)) {
                send(client, 200, "application/json; charset=utf-8", catalogueJson);
            } else if ("POST".equals(method) && "/api/queue".equals(path)) {
                handleQueue(client, body);
            } else {
                send(client, 404, "application/json", "{\"ok\":false,\"error\":\"not found\"}");
            }
        } catch (Exception ignored) {
            // Client went away or sent garbage; nothing to do.
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handleQueue(Socket client, String body) throws IOException {
        JSONObject payload;
        try {
            payload = new JSONObject(body);
        } catch (Exception e) {
            send(client, 400, "application/json",
                    "{\"ok\":false,\"error\":\"invalid json\"}");
            return;
        }

        String code = payload.optString("code", "").trim();
        if (!roomCode.equals(code)) {
            send(client, 403, "application/json",
                    "{\"ok\":false,\"error\":\"wrong code\"}");
            return;
        }
        JSONObject youtube = payload.optJSONObject("youtube");
        boolean hasSongId = payload.has("songId") && !payload.isNull("songId")
                && !payload.optString("songId", "").trim().isEmpty();
        if (youtube == null && !hasSongId) {
            send(client, 400, "application/json",
                    "{\"ok\":false,\"error\":\"missing songId\"}");
            return;
        }

        try {
            JSONObject request = new JSONObject();
            if (youtube != null) {
                String videoId = youtube.optString("videoId", "").trim();
                if (!videoId.matches("[A-Za-z0-9_-]{11}")) {
                    send(client, 400, "application/json",
                            "{\"ok\":false,\"error\":\"invalid videoId\"}");
                    return;
                }
                JSONObject yt = new JSONObject();
                yt.put("videoId", videoId);
                yt.put("title", cap(youtube.optString("title", "").trim(), 200));
                yt.put("channel", cap(youtube.optString("channel", "").trim(), 100));
                yt.put("duration", Math.max(0, youtube.optInt("duration", 0)));
                request.put("youtube", yt);
            } else {
                request.put("songId", payload.get("songId")); // keep original type
            }
            request.put("name", cap(payload.optString("name", "").trim(), 40));
            request.put("ts", System.currentTimeMillis());
            pendingRequests.add(request);
        } catch (Exception e) {
            send(client, 400, "application/json",
                    "{\"ok\":false,\"error\":\"invalid request\"}");
            return;
        }
        send(client, 200, "application/json", "{\"ok\":true}");
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    // ------------------------------------------------- YouTube search proxy
    // Metadata only, via public Invidious/Piped instances - no API key and
    // no downloading. Playback is always the official YouTube embed.

    // Public instances die/bot-block often; race a spread, proven one first
    // (api.piped.private.coffee returned 肆無忌憚 results 27 Dec 2026).
    private static final String[][] YT_INSTANCES = {
            {"piped", "https://api.piped.private.coffee"},
            {"piped", "https://pipedapi.ducks.party"},
            {"piped", "https://pipedapi.leptons.xyz"},
            {"piped", "https://pipedapi.drgns.space"},
            {"piped", "https://pipedapi.reallyaweso.me"},
            {"invidious", "https://yt.chocolatemoo53.com"},
            {"invidious", "https://yewtu.be"},
            {"invidious", "https://invidious.f5.si"},
            {"invidious", "https://inv.nadeko.net"},
            {"invidious", "https://invidious.nerdvpn.de"},
            {"invidious", "https://invidious.jing.rocks"},
            {"invidious", "https://yt.artemislena.eu"},
    };

    private void handleYtSearch(Socket client, String query) throws IOException {
        Map<String, String> params = new HashMap<>();
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    params.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } catch (Exception ignored) {
                }
            }
        }
        if (!roomCode.equals(params.getOrDefault("code", "").trim())) {
            send(client, 403, "application/json",
                    "{\"ok\":false,\"error\":\"wrong code\"}");
            return;
        }
        String q = cap(params.getOrDefault("q", "").trim(), 100);
        if (q.isEmpty()) {
            send(client, 400, "application/json",
                    "{\"ok\":false,\"error\":\"missing q\"}");
            return;
        }
        JSONObject result = searchYouTube(q);
        if (result == null) {
            send(client, 502, "application/json",
                    "{\"ok\":false,\"error\":\"search unavailable\"}");
        } else {
            send(client, 200, "application/json; charset=utf-8", result.toString());
        }
    }

    /** Race all instances; first non-empty normalised result wins. */
    private JSONObject searchYouTube(String q) {
        ExecutorService pool = Executors.newFixedThreadPool(YT_INSTANCES.length);
        try {
            List<Future<JSONObject>> futures = new ArrayList<>();
            for (String[] inst : YT_INSTANCES) {
                final String kind = inst[0];
                final String base = inst[1];
                futures.add(pool.submit(() -> fetchYtInstance(kind, base, q)));
            }
            long deadline = System.currentTimeMillis() + 15000;
            while (System.currentTimeMillis() < deadline) {
                boolean anyRunning = false;
                for (Future<JSONObject> f : futures) {
                    if (f.isDone()) {
                        try {
                            JSONObject r = f.get();
                            if (r != null) {
                                return r;
                            }
                        } catch (Exception ignored) {
                        }
                    } else {
                        anyRunning = true;
                    }
                }
                if (!anyRunning) {
                    break;
                }
                Thread.sleep(150);
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            pool.shutdownNow();
        }
    }

    private JSONObject fetchYtInstance(String kind, String base, String q) {
        try {
            String encoded = URLEncoder.encode(q, "UTF-8");
            String url = "invidious".equals(kind)
                    ? base + "/api/v1/search?q=" + encoded + "&type=video"
                    : base + "/search?q=" + encoded + "&filter=videos";
            String body = httpGet(url);
            if (body == null) {
                return null;
            }
            JSONArray items;
            if ("invidious".equals(kind)) {
                items = new JSONArray(body);
            } else {
                items = new JSONObject(body).optJSONArray("items");
                if (items == null) {
                    return null;
                }
            }
            JSONArray results = new JSONArray();
            List<String> seen = new ArrayList<>();
            for (int i = 0; i < items.length() && results.length() < 20; i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) {
                    continue;
                }
                String type = it.optString("type", "");
                if (!type.isEmpty() && !"video".equals(type) && !"stream".equals(type)) {
                    continue;
                }
                String videoId = it.optString("videoId", "");
                if (videoId.isEmpty()) {
                    String itemUrl = it.optString("url", "");
                    int v = itemUrl.indexOf("v=");
                    if (v >= 0) {
                        videoId = itemUrl.substring(v + 2);
                        int amp = videoId.indexOf('&');
                        if (amp >= 0) {
                            videoId = videoId.substring(0, amp);
                        }
                    }
                }
                if (!videoId.matches("[A-Za-z0-9_-]{11}") || seen.contains(videoId)) {
                    continue;
                }
                String title = it.optString("title", "").trim();
                if (title.isEmpty()) {
                    continue;
                }
                seen.add(videoId);
                JSONObject r = new JSONObject();
                r.put("videoId", videoId);
                r.put("title", cap(title, 200));
                String channel = it.optString("author", "");
                if (channel.isEmpty()) {
                    channel = it.optString("uploaderName", "");
                }
                r.put("channel", cap(channel.trim(), 100));
                int duration = it.optInt("lengthSeconds", 0);
                if (duration == 0) {
                    duration = it.optInt("duration", 0);
                }
                r.put("duration", Math.max(0, duration));
                r.put("thumbnail",
                        "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg");
                results.put(r);
            }
            if (results.length() == 0) {
                return null;
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("source", base.replace("https://", ""));
            out.put("results", results);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private String httpGet(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", "FreyaKTV/1.6");
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() != 200) {
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    if (out.size() > 2_000_000) {
                        return null;
                    }
                }
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (IOException e) {
            return "<!DOCTYPE html><html><body style=\"background:#000;color:#fff;"
                    + "font-family:sans-serif\"><h1>Freya KTV</h1>"
                    + "<p>Guest page missing.</p></body></html>";
        }
    }

    private void send(Socket client, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason;
        switch (status) {
            case 200: reason = "OK"; break;
            case 204: reason = "No Content"; break;
            case 400: reason = "Bad Request"; break;
            case 403: reason = "Forbidden"; break;
            case 404: reason = "Not Found"; break;
            case 502: reason = "Bad Gateway"; break;
            default: reason = "Error"; break;
        }
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        OutputStream out = client.getOutputStream();
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }
}
