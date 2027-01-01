package app.sahajquranshikkha;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.webkit.PermissionRequest;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.widget.Toast;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * সহজ কুরআন শিক্ষা — lightweight WebView shell.
 * Audio/fonts are NOT bundled: first tap downloads to filesDir cache,
 * later plays are served locally (offline). Includes Hudhaify tilawat,
 * which the web preview could not cache (no CORS header).
 */
public class MainActivity extends Activity {

    private WebView webView;
    private File cacheDir;
    // Bulk "download all surahs" runs here so the page stays responsive.
    private final ExecutorService downloadPool = Executors.newFixedThreadPool(4);
    private long lastBackAt = 0;
    private Object backCallback; // OnBackInvokedCallback (API 33+), kept untyped for clarity

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Follow the phone's dark mode: values-night theme + this check make
        // WebView report prefers-color-scheme correctly. The page handles
        // its own dark theme, so force-dark/algorithmic darkening stay OFF.
        boolean night = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int chrome = night ? Color.parseColor("#0A161D") : Color.WHITE;
        // Initial bars follow the phone; the page then reports its own
        // resolved theme (system/light/dark setting) via AndroidBridge,
        // so a manual in-app dark theme also darkens the bars.
        applySystemBars(night);

        cacheDir = new File(getFilesDir(), "audio-cache");
        //noinspection ResultOfMethodCallIgnored
        cacheDir.mkdirs();

        webView = new WebView(this);
        webView.setBackgroundColor(chrome);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= 33) {
            // Page implements its own dark theme; never algorithmically darken it.
            settings.setAlgorithmicDarkeningAllowed(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                view.evaluateJavascript(BACK_SHIM_JS, null);
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (!isCacheable(url)) {
                    return null; // other requests pass through live
                }
                Map<String, String> headers = request.getRequestHeaders();
                String range = headers != null ? headers.get("Range") : null;
                try {
                    File cached = ensureCached(url);
                    if (cached == null) {
                        return null; // download failed: stream normally
                    }
                    return serveFile(cached, mimeFor(url), range);
                } catch (Exception e) {
                    return null;
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                // No microphone/camera features in the app (record-compare
                // was removed in v2.8); deny every capture request.
                request.deny();
            }
        });

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        setContentView(webView);
        registerBackCallback();

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl("file:///android_asset/index.html");
        }
    }

    /**
     * Match status/navigation bars to the page's resolved theme.
     * Dark: #0A161D bars with light icons. Light: white bars, dark icons.
     * Must be called on the UI thread.
     */
    private void applySystemBars(boolean dark) {
        // NOTE: deliberately uses only View systemUiVisibility flags, which
        // exist on every supported API level (minSdk 24). Referencing the
        // API 30 WindowInsetsController class here can fail class
        // verification on older Android versions even behind a version
        // guard, which would stop the app from opening at all.
        try {
            int chrome = dark ? Color.parseColor("#0A161D") : Color.WHITE;
            Window window = getWindow();
            window.setStatusBarColor(chrome);
            window.setNavigationBarColor(chrome);
            if (webView != null) {
                webView.setBackgroundColor(chrome);
            }
            View decor = window.getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (dark) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                } else {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (dark) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                } else {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            decor.setSystemUiVisibility(flags);
        } catch (Throwable ignored) {
            // Bar colours are cosmetic; never let them crash the app.
        }
    }

    /** Page -> native bridge: window.AndroidBridge.setDarkMode(boolean). */
    public class AndroidBridge {
        @JavascriptInterface
        public void setDarkMode(final boolean dark) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        applySystemBars(dark);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        /**
         * Bulk download (Settings > সব সূরা ডাউনলোড): fetch one ayah file
         * straight into the native cache on a background thread, then tell
         * the page via window.__nativeDlDone(callbackId, ok). Going through
         * native storage avoids a second copy in WebView Cache Storage.
         */
        @JavascriptInterface
        public void downloadAudio(final String url, final int callbackId) {
            downloadPool.execute(new Runnable() {
                @Override
                public void run() {
                    boolean ok = false;
                    try {
                        if (isCacheable(url)) {
                            File f = ensureCached(url);
                            ok = f != null && f.exists() && f.length() > 0;
                        }
                    } catch (Throwable ignored) {
                    }
                    final boolean result = ok;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (webView != null) {
                                    webView.evaluateJavascript(
                                            "window.__nativeDlDone&&__nativeDlDone("
                                                    + callbackId + "," + result + ")",
                                            null);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                }
            });
        }

        /** How many of prefix+1.mp3 .. prefix+total.mp3 are already cached. */
        @JavascriptInterface
        public int countCached(String prefix, int total) {
            int n = 0;
            try {
                for (int g = 1; g <= total; g++) {
                    File f = cacheFileFor(prefix + g + ".mp3");
                    if (f.exists() && f.length() > 0) n++;
                }
            } catch (Throwable ignored) {
            }
            return n;
        }

        /** Comma-separated global ayah numbers already cached for a prefix. */
        @JavascriptInterface
        public String cachedGlobals(String prefix, int total) {
            StringBuilder sb = new StringBuilder();
            try {
                for (int g = 1; g <= total; g++) {
                    File f = cacheFileFor(prefix + g + ".mp3");
                    if (f.exists() && f.length() > 0) {
                        if (sb.length() > 0) sb.append(',');
                        sb.append(g);
                    }
                }
            } catch (Throwable ignored) {
            }
            return sb.toString();
        }

        /** Delete one qari's bulk-downloaded ayahs; returns files removed. */
        @JavascriptInterface
        public int deleteCached(String prefix, int total) {
            int n = 0;
            try {
                for (int g = 1; g <= total; g++) {
                    File f = cacheFileFor(prefix + g + ".mp3");
                    if (f.exists() && f.delete()) n++;
                }
            } catch (Throwable ignored) {
            }
            return n;
        }

        /** "count,bytes" for everything in the native audio cache. */
        @JavascriptInterface
        public String audioCacheInfo() {
            long bytes = 0;
            int n = 0;
            try {
                File[] files = cacheDir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.isFile() && f.getName().endsWith(".bin")) {
                            n++;
                            bytes += f.length();
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return n + "," + bytes;
        }

        /** Clear the whole native audio cache; returns files removed. */
        @JavascriptInterface
        public int clearAudioCache() {
            int n = 0;
            try {
                File[] files = cacheDir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.isFile() && f.delete()) n++;
                    }
                }
            } catch (Throwable ignored) {
            }
            return n;
        }
    }

    private boolean isCacheable(String url) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            return false;
        }
        String lower = url.toLowerCase();
        String path = lower.split("\\?")[0];
        if (path.endsWith(".mp4")) {
            // kalima 6 recording (archive.org) - cached like the mp3s
            return lower.contains("archive.org");
        }
        if (path.endsWith(".mp3")) {
            return lower.contains("audio.qurancdn.com")
                    || lower.contains("cdn.islamic.network")
                    || lower.contains("inheritingquran.com")
                    || lower.contains("quranaudio.myislam.org")
                    || lower.contains("audio.opendua.org");
        }
        // Google Fonts (css + woff2) so the app looks right offline too
        if (lower.contains("fonts.googleapis.com") && path.contains("/css")) {
            return true;
        }
        if (lower.contains("fonts.gstatic.com") && path.endsWith(".woff2")) {
            return true;
        }
        return false;
    }

    private String mimeFor(String url) {
        String path = url.toLowerCase().split("\\?")[0];
        if (path.endsWith(".mp3")) return "audio/mpeg";
        if (path.endsWith(".mp4")) return "audio/mp4";
        if (path.endsWith(".woff2")) return "font/woff2";
        if (url.contains("fonts.googleapis.com")) return "text/css";
        return "application/octet-stream";
    }

    private File cacheFileFor(String url) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(url.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return new File(cacheDir, sb.toString() + ".bin");
    }

    /** Returns cached file, downloading it first if needed (intercept thread). */
    private File ensureCached(String url) throws Exception {
        File target = cacheFileFor(url);
        if (target.exists() && target.length() > 0) {
            return target;
        }
        File tmp = new File(cacheDir, target.getName() + ".tmp");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "SahajQuranShikkha/1.1 Android");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return null;
            }
            long expected = conn.getContentLengthLong();
            long written = 0;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    written += read;
                }
                out.flush();
            }
            if (written == 0 || (expected > 0 && written != expected)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return null;
            }
            if (!tmp.renameTo(target)) {
                // Another thread may have finished first; accept existing file.
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return target.exists() && target.length() > 0 ? target : null;
            }
            return target;
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private WebResourceResponse serveFile(File file, String mime, String range)
            throws IOException {
        long length = file.length();
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept-Ranges", "bytes");
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", "public, max-age=31536000");

        long start = 0;
        long end = length - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            try {
                String spec = range.substring(6).split(",")[0].trim();
                String[] parts = spec.split("-", -1);
                if (!parts[0].isEmpty()) {
                    start = Long.parseLong(parts[0]);
                }
                if (parts.length > 1 && !parts[1].isEmpty()) {
                    end = Long.parseLong(parts[1]);
                }
                if (start < 0) start = 0;
                if (end >= length) end = length - 1;
                if (start <= end) {
                    partial = true;
                } else {
                    start = 0;
                    end = length - 1;
                }
            } catch (NumberFormatException ignored) {
                start = 0;
                end = length - 1;
            }
        }

        long count = end - start + 1;
        InputStream body;
        if (partial) {
            FileInputStream fis = new FileInputStream(file);
            long skipped = 0;
            while (skipped < start) {
                long s = fis.skip(start - skipped);
                if (s <= 0) break;
                skipped += s;
            }
            body = new LimitedInputStream(fis, count);
            headers.put("Content-Range",
                    "bytes " + start + "-" + end + "/" + length);
            headers.put("Content-Length", String.valueOf(count));
            return new WebResourceResponse(
                    mime, null, 206, "Partial Content", headers, body);
        }
        headers.put("Content-Length", String.valueOf(length));
        body = new FileInputStream(file);
        return new WebResourceResponse(mime, null, 200, "OK", headers, body);
    }

    private static class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        LimitedInputStream(InputStream in, long limit) {
            this.in = in;
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int r = in.read();
            if (r != -1) remaining--;
            return r;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int r = in.read(b, off, toRead);
            if (r > 0) remaining -= r;
            return r;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /**
     * In-app back navigation: the injected JS shim tracks SPA view changes
     * (tabs/sections/settings/sheets). Back closes an open sheet/panel,
     * else returns to the previous view, else home. Only on home does back
     * exit — and only on a second press within 2 seconds (with a toast).
     * The exported asset stays untouched; the shim is injected at runtime
     * so future APK rebuilds from a fresh export keep working.
     */
    private void handleBackPress() {
        if (webView == null) {
            finish();
            return;
        }
        webView.evaluateJavascript(
                "window.__handleBack ? window.__handleBack() : false",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if ("true".equals(value)) {
                            lastBackAt = 0;
                            return;
                        }
                        long now = System.currentTimeMillis();
                        if (now - lastBackAt < 2000) {
                            finish();
                        } else {
                            lastBackAt = now;
                            Toast.makeText(MainActivity.this,
                                    "\u0986\u09ac\u09be\u09b0 \u099a\u09be\u09aa\u09b2\u09c7 \u09ac\u09c7\u09b0 \u09b9\u09ac\u09c7\u09a8",
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                });
    }

    @Override
    public void onBackPressed() {
        handleBackPress();
    }

    /** Android 13+ predictive back: onBackPressed may not be called. */
    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            android.window.OnBackInvokedCallback cb =
                    new android.window.OnBackInvokedCallback() {
                        @Override
                        public void onBackInvoked() {
                            handleBackPress();
                        }
                    };
            backCallback = cb;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        } catch (Exception ignored) {
            // fall back to onBackPressed
        }
    }

    private static final String BACK_SHIM_JS =
            "(function(){if(window.__backShim)return;window.__backShim=true;"
            + "function cur(){var a=document.querySelector('.view.active');"
            + "return a?a.id.replace('view-',''):'home';}"
            + "var stack=[{v:cur()}];var suppress=false;"
            + "var origGoto=window.goto;"
            + "if(typeof origGoto==='function'){window.goto=function(view,target,chapter){"
            + "var from=cur();"
            + "if(!suppress&&view&&view!==from){"
            + "var prev=stack[stack.length-2];"
            + "if(prev&&prev.v===view&&(prev.t||'')===(target||'')){stack.pop();}"
            + "else{stack.push({v:view,t:target||'',c:chapter});"
            + "if(stack.length>50)stack.shift();}}"
            + "return origGoto(view,target,chapter);};}"
            + "var origSub=window.switchSub;"
            + "if(typeof origSub==='function'){window.switchSub=function(name){"
            + "if(!suppress&&cur()==='path'){var top=stack[stack.length-1];"
            + "if(!top||top.v!=='path'||top.t!==name)"
            + "stack.push({v:'path',t:name,c:name==='letters'?0:1});}"
            + "return origSub(name);};}"
            + "window.__handleBack=function(){"
            + "var wp=document.getElementById('word-panel');"
            + "if(wp&&wp.innerHTML.trim()){wp.innerHTML='';return true;}"
            + "var lg=document.getElementById('letter-grid');"
            + "if(lg&&!lg.hidden){lg.hidden=true;"
            + "var b=document.getElementById('all-letters-btn');"
            + "if(b)b.setAttribute('aria-expanded','false');return true;}"
            + "var sheet=document.querySelector("
            + "'.settings-sheet:not([hidden]),.sheet-backdrop:not([hidden])');"
            + "if(sheet){var c=sheet.querySelector('.sheet-close');"
            + "if(c)c.click();else sheet.hidden=true;return true;}"
            + "if(stack.length>1){stack.pop();var prev=stack[stack.length-1];"
            + "suppress=true;try{window.goto(prev.v,prev.t||'',prev.c);}"
            + "finally{suppress=false;}return true;}"
            + "if(cur()!=='home'){suppress=true;"
            + "try{window.goto('home');}finally{suppress=false;}"
            + "stack=[{v:'home'}];return true;}"
            + "return false;};"
            + "})();";

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
