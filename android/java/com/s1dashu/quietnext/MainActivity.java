package com.s1dashu.quietnext;

import android.app.Activity;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.content.Intent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.net.Uri;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONObject;

/**
 * QuietNext for Android: the same Rust/GPUI application, compiled for wasm32
 * and drawn on a canvas, hosted in a full-screen WebView. Assets are served
 * from a virtual https origin (`appassets.local`) so WebAssembly streaming,
 * ES modules and IndexedDB all behave like a normal secure page.
 */
public class MainActivity extends Activity {
    private static final String ORIGIN = "https://appassets.local/";
    private WebView web;
    private InputMethodManager imm;
    private long lastShowKeyboardAt = 0L;
    // Cloud sync: the page's HTTP requests run here. A WebView's fetch would be
    // blocked by CORS; doing them natively both works and keeps credentials in
    // the page's own request headers.
    private final ExecutorService httpPool = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<Integer, byte[]> httpResults = new ConcurrentHashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#f4f5f4"));
        getWindow().setNavigationBarColor(Color.parseColor("#f4f5f4"));

        imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#f4f5f4"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setTextZoom(100);
        if (Build.VERSION.SDK_INT >= 26) {
            s.setSafeBrowsingEnabled(false);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            s.setForceDark(WebSettings.FORCE_DARK_OFF);
        }

        // The page asks for the soft keyboard when a field gains focus. Android
        // suppresses the IME while a hardware keyboard is attached (emulators,
        // tablets), which is why tapping a field showed a caret but no keyboard.
        web.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void showKeyboard() {
                runOnUiThread(() -> {
                    // A single tap can ask for the keyboard twice (focus change
                    // and pointer up). Repeating SHOW_FORCED that quickly can
                    // wedge some IMEs, so coalesce the requests.
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastShowKeyboardAt < 300L) return;
                    lastShowKeyboardAt = now;
                    if (!web.hasFocus()) web.requestFocus();
                    imm.showSoftInput(web, InputMethodManager.SHOW_FORCED);
                });
            }

            @JavascriptInterface
            public void hideKeyboard() {
                runOnUiThread(() -> {
                    lastShowKeyboardAt = 0L;
                    imm.hideSoftInputFromWindow(web.getWindowToken(), 0);
                });
            }

            @JavascriptInterface
            public void httpRequest(int id, String method, String url, String headersJson, String bodyB64) {
                httpPool.execute(() -> {
                    try {
                        int status = performHttp(id, method, url, headersJson, bodyB64);
                        runOnUiThread(() -> web.evaluateJavascript(
                                "window.__qnHttpDone(" + id + "," + status + ",null)", null));
                    } catch (Exception e) {
                        String msg = JSONObject.quote(String.valueOf(e));
                        runOnUiThread(() -> web.evaluateJavascript(
                                "window.__qnHttpDone(" + id + ",0," + msg + ")", null));
                    }
                });
            }

            @JavascriptInterface
            public int httpResultLength(int id) {
                byte[] b = httpResults.get(id);
                return b == null ? 0 : b.length;
            }

            @JavascriptInterface
            public String httpResultChunk(int id, int offset, int len) {
                byte[] b = httpResults.get(id);
                if (b == null || offset < 0 || offset >= b.length) return "";
                int n = Math.min(len, b.length - offset);
                byte[] part = java.util.Arrays.copyOfRange(b, offset, offset + n);
                return android.util.Base64.encodeToString(part, android.util.Base64.NO_WRAP);
            }

            @JavascriptInterface
            public void httpResultFree(int id) {
                httpResults.remove(id);
            }
        }, "QuietHost");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && "appassets.local".equals(uri.getHost())) return false;
                if (uri != null) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Exception ignored) {}
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null || !"appassets.local".equals(uri.getHost())) return null;
                String path = uri.getPath();
                if (path == null || path.isEmpty() || path.equals("/")) path = "/index.html";
                String name = path.substring(1);
                try {
                    AssetManager assets = getAssets();
                    InputStream in = assets.open(name);
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Cache-Control", "no-store");
                    // Serve wasm uncompressed so instantiateStreaming keeps working.
                    if (name.endsWith(".wasm")) headers.put("Content-Encoding", "identity");
                    return new WebResourceResponse(mime(name), "utf-8", 200, "OK", headers, in);
                } catch (IOException e) {
                    return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null,
                            new ByteArrayInputStream(("not found: " + name).getBytes()));
                }
            }
        });

        // Android 15 (targetSdk 35) draws edge to edge whether or not the
        // window asks it to, and a phone's status bar / notch then covers the
        // app's own header. Frame the WebView inside the system bars instead:
        // the window keeps painting the background under them.
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#f4f5f4"));
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                return insets;
            });
            root.requestApplyInsets();
        }

        setContentView(root);
        // The app opens its sidebar on a rightward swipe from the left edge.
        // On gesture navigation that edge belongs to the system back gesture,
        // so keep a strip there for the page instead of the system.
        if (Build.VERSION.SDK_INT >= 29) {
            web.post(() -> {
                int w = (int) (48 * getResources().getDisplayMetrics().density);
                web.setSystemGestureExclusionRects(
                        java.util.Collections.singletonList(new android.graphics.Rect(0, 0, w, web.getHeight())));
            });
        }
        // Physical keyboards (emulators, tablets with a keyboard) send keys to
        // the focused view only; without this the page never sees them.
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.requestFocus();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        web.loadUrl(ORIGIN + "index.html");
    }

    /** One page HTTP request; the body is stored by id for chunked reads. */
    private int performHttp(int id, String method, String url, String headersJson, String bodyB64) throws Exception {
        URL u = new URL(url);
        JSONObject headers = new JSONObject(headersJson == null ? "{}" : headersJson);
        if ("MKCOL".equalsIgnoreCase(method)) return rawRequest(id, method, u, headers);

        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(20000);
        c.setReadTimeout(180000);
        c.setInstanceFollowRedirects(true);
        for (Iterator<String> it = headers.keys(); it.hasNext();) {
            String k = it.next();
            c.setRequestProperty(k, headers.optString(k));
        }
        byte[] body = (bodyB64 == null || bodyB64.isEmpty())
                ? null : android.util.Base64.decode(bodyB64, android.util.Base64.DEFAULT);
        if (body != null) {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) { os.write(body); }
        }
        int status = c.getResponseCode();
        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
        httpResults.put(id, readAll(in));
        c.disconnect();
        return status;
    }

    /** MKCOL is not one of HttpURLConnection's methods: speak HTTP/1.1 directly. */
    private int rawRequest(int id, String method, URL u, JSONObject headers) throws Exception {
        boolean tls = "https".equalsIgnoreCase(u.getProtocol());
        int port = u.getPort() != -1 ? u.getPort() : (tls ? 443 : 80);
        Socket socket;
        if (tls) {
            SSLSocket s = (SSLSocket) SSLSocketFactory.getDefault().createSocket(u.getHost(), port);
            SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            s.setSSLParameters(p);
            s.startHandshake();
            socket = s;
        } else {
            socket = new Socket(u.getHost(), port);
        }
        socket.setSoTimeout(30000);
        try {
            String path = u.getFile();
            if (path == null || path.isEmpty()) path = "/";
            StringBuilder req = new StringBuilder();
            req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(u.getHost());
            if ((tls && port != 443) || (!tls && port != 80)) req.append(':').append(port);
            req.append("\r\n");
            for (Iterator<String> it = headers.keys(); it.hasNext();) {
                String k = it.next();
                if ("Host".equalsIgnoreCase(k) || "Content-Length".equalsIgnoreCase(k)) continue;
                req.append(k).append(": ").append(headers.optString(k)).append("\r\n");
            }
            req.append("Content-Length: 0\r\nConnection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(req.toString().getBytes(StandardCharsets.UTF_8));
            os.flush();

            StringBuilder line = new StringBuilder();
            InputStream in = socket.getInputStream();
            int ch;
            while ((ch = in.read()) != -1 && ch != '\n' && line.length() < 200) {
                if (ch != '\r') line.append((char) ch);
            }
            httpResults.put(id, new byte[0]);
            String[] parts = line.toString().split(" ");
            return parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
        } finally {
            socket.close();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private static String mime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".html")) return "text/html";
        if (n.endsWith(".js") || n.endsWith(".mjs")) return "application/javascript";
        if (n.endsWith(".wasm")) return "application/wasm";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".css")) return "text/css";
        if (n.endsWith(".ttf")) return "font/ttf";
        if (n.endsWith(".otf")) return "font/otf";
        if (n.endsWith(".woff")) return "font/woff";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
