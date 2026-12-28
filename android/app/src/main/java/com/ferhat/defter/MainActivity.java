package com.ferhat.defter;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

public class MainActivity extends Activity {
    private static final String START_URL = "https://appassets.androidplatform.net/assets/index.html";
    private static final int PICK_FILE = 1;
    private static final int ASK_WEB = 2;
    private static final int ASK_NOTIFY = 3;
    private static final int ASK_LISTEN = 4;
    private static final int KEEP_AUTO = 3;

    private WebView web;
    private FrameLayout root;
    private final InkReader inkReader = new InkReader();
    private volatile boolean fullscreen;
    private volatile float topDp;
    private ValueCallback<Uri[]> fileCallback;
    private File cameraFile;
    private PermissionRequest webRequest;
    private final LessonListener lesson = new LessonListener(this, this::hear);

    // Sayfadaki blob indirmelerini (PDF dışa aktarma) uygulamaya yönlendirir.
    private static final String BRIDGE_JS =
        "(function(){if(window.__defterBridge)return;window.__defterBridge=1;" +
        "var oc=HTMLAnchorElement.prototype.click;" +
        "HTMLAnchorElement.prototype.click=function(){" +
        " var h=this.href||'';" +
        " if(this.download&&(h.indexOf('blob:')===0||h.indexOf('data:')===0)){var n=this.download;" +
        "  fetch(h).then(function(r){return r.blob()}).then(function(b){var fr=new FileReader();" +
        "   fr.onload=function(){var s=String(fr.result);DefterApp.saveFile(n,b.type||'application/pdf',s.substring(s.indexOf(',')+1))};" +
        "   fr.readAsDataURL(b)});return}" +
        " return oc.apply(this,arguments)};})();";

    /** Aynı çözünürlükteki en yüksek yenileme hızını ister (Tab S10 Ultra'da 120 Hz). */
    private void fastestScreen() {
        Display d = getWindowManager().getDefaultDisplay();
        Display.Mode now = d.getMode(), best = now;
        for (Display.Mode m : d.getSupportedModes())
            if (m.getPhysicalWidth() == now.getPhysicalWidth() && m.getPhysicalHeight() == now.getPhysicalHeight()
                && m.getRefreshRate() > best.getRefreshRate() + 1) best = m;
        if (best == now) return;
        WindowManager.LayoutParams a = getWindow().getAttributes();
        a.preferredDisplayModeId = best.getModeId();
        getWindow().setAttributes(a);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
            .build();

        web = new WebView(this);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        // Kalem gecikmesi: hareketleri ekran karesini beklemeden sayfaya ilet, ekranı en yüksek hızında çalıştır.
        web.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN && e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS)
                v.requestUnbufferedDispatch(e);
            return false;
        });
        fastestScreen();
        root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        fullscreen = getPreferences(MODE_PRIVATE).getBoolean("fullscreen", false);
        setupInsets();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage + IndexedDB
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);

        web.addJavascriptInterface(new Bridge(), "DefterApp");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                return loader.shouldInterceptRequest(req.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                return true;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript(BRIDGE_JS, null);
                tellScreen();
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            // Ses kaydı ve kamera: yalnızca uygulamanın kendi sayfasına, yalnızca bu ikisi.
            @Override
            public void onPermissionRequest(final PermissionRequest req) {
                String[] perms = permsFor(req);
                if (perms == null || !"appassets.androidplatform.net".equals(req.getOrigin().getHost())) { req.deny(); return; }
                if (allGranted(perms)) {
                    req.grant(req.getResources());
                } else {
                    if (webRequest != null) webRequest.deny();
                    webRequest = req;
                    requestPermissions(perms, ASK_WEB);
                }
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest req) {
                if (webRequest == req) webRequest = null;
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                String[] types = params.getAcceptTypes();
                String t = (types != null && types.length > 0 && types[0] != null && !types[0].isEmpty()) ? types[0] : "*/*";
                if (t.startsWith(".")) t = t.equalsIgnoreCase(".pdf") ? "application/pdf" : "*/*";
                i.setType(t);
                Intent chooser = Intent.createChooser(i, "Dosya seç");
                cameraFile = null;
                // Kamera izni bildirildiği için izin verilmeden dış kamera açılamaz.
                if (t.startsWith("image/") && getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
                    && allGranted(new String[]{ Manifest.permission.CAMERA })) {
                    try {
                        chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{ cameraIntent() });
                    } catch (Exception e) {
                        cameraFile = null; // kamera seçeneği olmadan devam
                    }
                }
                try {
                    startActivityForResult(chooser, PICK_FILE);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(START_URL);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code == ASK_WEB && webRequest != null) {
            if (allGranted(perms) && perms.length > 0) webRequest.grant(webRequest.getResources());
            else webRequest.deny();
            webRequest = null;
        }
        if (code == ASK_LISTEN) {
            if (allGranted(new String[]{ Manifest.permission.RECORD_AUDIO })) lesson.start();
            else {
                hear("error", "Mikrofon izni verilmedi. Tablet ayarlarından Defter için mikrofona izin verin");
                hear("end", "");
            }
        }
    }

    /** Sayfanın istediği kaynakların Android izinleri; mikrofon ve kamera dışında bir şey istenirse null. */
    private static String[] permsFor(PermissionRequest req) {
        String[] res = req.getResources(), out = new String[res.length];
        for (int i = 0; i < res.length; i++) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res[i])) out[i] = Manifest.permission.RECORD_AUDIO;
            else if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res[i])) out[i] = Manifest.permission.CAMERA;
            else return null;
        }
        return out.length == 0 ? null : out;
    }

    private boolean allGranted(String[] perms) {
        for (String p : perms) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    /** Ders dinleme olaylarını sayfaya iletir. */
    private void hear(String kind, String data) {
        web.evaluateJavascript("window.defterHear&&defterHear(" + JSONObject.quote(kind) + "," + JSONObject.quote(data) + ")", null);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == PICK_FILE && fileCallback != null) {
            Uri[] r = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            // Kamera fotoğrafı data içinde değil, verdiğimiz dosyada gelir.
            if (r == null && resultCode == RESULT_OK && cameraFile != null && cameraFile.length() > 0)
                r = new Uri[]{ shareUri(cameraFile) };
            cameraFile = null;
            fileCallback.onReceiveValue(r);
            fileCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    /**
     * Android 15'te uygulama sistem çubuklarının altına kadar uzanır. Küçük ekranda sayfa saat ile
     * tablet tuşlarının arasında kalır; tam ekranda çubuklar gizlenir, üstteki boşluğu sayfa kendisi bırakır.
     */
    private void setupInsets() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            getWindow().setAttributes(lp);
        }
        getWindow().setStatusBarColor(0);
        getWindow().setNavigationBarColor(0);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        paintBars(getResources().getConfiguration());
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, in) -> {
            Insets bars = in.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = in.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(bars.left, fullscreen ? 0 : bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            topDp = bars.top / getResources().getDisplayMetrics().density;
            tellScreen();
            return WindowInsetsCompat.CONSUMED;
        });
        applyFullscreen();
    }

    private void applyFullscreen() {
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), root);
        c.setAppearanceLightStatusBars(false);
        c.setAppearanceLightNavigationBars(false);
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        if (fullscreen) c.hide(WindowInsetsCompat.Type.systemBars());
        else c.show(WindowInsetsCompat.Type.systemBars());
        ViewCompat.requestApplyInsets(root);
        tellScreen();
    }

    private void tellScreen() {
        web.evaluateJavascript("window.defterScreen&&defterScreen(" + fullscreen + "," + topDp + ")", null);
    }

    /** Çubukların arkası, sayfanın üst ve alt şeridiyle aynı renk olsun. */
    private void paintBars(Configuration cfg) {
        boolean dark = (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        root.setBackgroundColor(dark ? 0xFF0A1520 : 0xFF24496D);
    }

    @Override
    public void onConfigurationChanged(Configuration cfg) {
        super.onConfigurationChanged(cfg);
        paintBars(cfg);
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        // Klavye ya da paylaşım menüsünden dönünce çubuklar geri gelmiş olabilir.
        if (has && fullscreen) applyFullscreen();
    }

    private Uri shareUri(File f) {
        return FileProvider.getUriForFile(this, "com.ferhat.defter.files", f);
    }

    /** Önbellekteki klasörü boşaltıp döndürür; eski kopyalar yer kaplamasın. */
    private File cleanDir(String name) {
        File dir = new File(getCacheDir(), name);
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
        return dir;
    }

    private Intent cameraIntent() {
        cameraFile = new File(cleanDir("foto"), "foto-" + System.currentTimeMillis() + ".jpg");
        Uri u = shareUri(cameraFile);
        Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        cam.putExtra(MediaStore.EXTRA_OUTPUT, u);
        cam.setClipData(ClipData.newRawUri("", u));
        cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return cam;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Sayfanın kendi kaydetme kodu pagehide/visibilitychange ile çalışır; WebView'i de bildir.
        web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Uygulama görünmezken Android mikrofonu susturur; dinleme açık kalmış gibi durmasın.
        lesson.stop();
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    class Bridge {
        private File outFile;
        private String outMime;
        private OutputStream out;

        // Büyük dosyalar (yedek) parça parça gelir; tek seferde belleğe sığmayabilir.
        @JavascriptInterface
        public synchronized boolean beginFile(String name, String mime) {
            try {
                if (out != null) out.close();
                outFile = new File(cleanDir("yedek"), name.replaceAll("[\\\\/:*?\"<>|]", "_"));
                outMime = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
                out = new BufferedOutputStream(new FileOutputStream(outFile));
                return true;
            } catch (Exception e) {
                out = null;
                return false;
            }
        }

        @JavascriptInterface
        public synchronized boolean appendFile(String b64) {
            if (out == null) return false;
            try {
                out.write(Base64.decode(b64, Base64.DEFAULT));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        private boolean closeOut() {
            if (out == null) return false;
            try {
                out.close();
                return true;
            } catch (Exception e) {
                return false;
            } finally {
                out = null;
            }
        }

        /** Hazır dosyayı İndirilenler altına kopyalar (Android 10+). */
        private boolean toDownloads(String folder) {
            boolean ok = false;
            if (Build.VERSION.SDK_INT >= 29) {
                Uri u = null;
                try {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, outFile.getName());
                    cv.put(MediaStore.Downloads.MIME_TYPE, outMime);
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, folder);
                    u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (u != null) {
                        try (InputStream in = new FileInputStream(outFile);
                             OutputStream os = getContentResolver().openOutputStream(u)) {
                            byte[] buf = new byte[65536];
                            for (int n; (n = in.read(buf)) > 0; ) os.write(buf, 0, n);
                        }
                        ok = true;
                    }
                } catch (Exception e) {
                    // Yarım kalan dosya sağlam yedek sanılmasın.
                    if (u != null) try { getContentResolver().delete(u, null, null); } catch (Exception ignored) {}
                }
            }
            return ok;
        }

        // Otomatik yedek: sessizce İndirilenler/Defter klasörüne, en yeni KEEP_AUTO dosya kalır.
        @JavascriptInterface
        public synchronized boolean endAuto() {
            if (!closeOut()) return false;
            boolean ok = false;
            if (Build.VERSION.SDK_INT >= 29) {
                ok = toDownloads(Environment.DIRECTORY_DOWNLOADS + "/Defter");
                if (ok) pruneAuto();
            } else {
                File dir = getExternalFilesDir("yedek");
                if (dir != null) {
                    File to = new File(dir, outFile.getName());
                    try (InputStream in = new FileInputStream(outFile); OutputStream os = new FileOutputStream(to)) {
                        byte[] buf = new byte[65536];
                        for (int n; (n = in.read(buf)) > 0; ) os.write(buf, 0, n);
                        ok = true;
                    } catch (Exception e) {
                        to.delete();
                    }
                    File[] all = ok ? dir.listFiles() : null;
                    if (all != null) {
                        java.util.Arrays.sort(all, (a, b) -> b.getName().compareTo(a.getName()));
                        for (int i = KEEP_AUTO; i < all.length; i++) all[i].delete();
                    }
                }
            }
            outFile.delete();
            return ok;
        }

        private void pruneAuto() {
            if (Build.VERSION.SDK_INT < 29) return;
            Uri base = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            // Android burada yalnızca bu uygulamanın kendi dosyalarını gösterir ve sildirir.
            try (Cursor c = getContentResolver().query(base, new String[]{ MediaStore.Downloads._ID },
                    MediaStore.Downloads.DISPLAY_NAME + " LIKE ?", new String[]{ "defter-otomatik-%.defter" },
                    MediaStore.Downloads.DISPLAY_NAME + " DESC")) {
                for (int i = 0; c != null && c.moveToNext(); i++)
                    if (i >= KEEP_AUTO) getContentResolver().delete(ContentUris.withAppendedId(base, c.getLong(0)), null, null);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void recognizeInk(final int id, final String json) {
            runOnUiThread(() -> inkReader.read(json, (kind, data) -> web.evaluateJavascript(
                "window.defterInk(" + id + "," + JSONObject.quote(kind) + "," + JSONObject.quote(data) + ")", null)));
        }

        @JavascriptInterface
        public void listenStart() {
            runOnUiThread(() -> {
                String[] mic = { Manifest.permission.RECORD_AUDIO };
                if (allGranted(mic)) lesson.start();
                else requestPermissions(mic, ASK_LISTEN);
            });
        }

        @JavascriptInterface
        public void listenStop() {
            runOnUiThread(lesson::stop);
        }

        @JavascriptInterface
        public String screenState() {
            return (fullscreen ? "1," : "0,") + topDp;
        }

        @JavascriptInterface
        public void setFullscreen(final boolean on) {
            runOnUiThread(() -> {
                fullscreen = on;
                getPreferences(MODE_PRIVATE).edit().putBoolean("fullscreen", on).apply();
                applyFullscreen();
            });
        }

        @JavascriptInterface
        public void keepScreen(final boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void setReminders(String json) {
            Reminders.save(MainActivity.this, json);
        }

        @JavascriptInterface
        public boolean canNotify() {
            return getSystemService(NotificationManager.class).areNotificationsEnabled();
        }

        @JavascriptInterface
        public void askNotify() {
            if (Build.VERSION.SDK_INT >= 33 && !canNotify())
                runOnUiThread(() -> requestPermissions(new String[]{ Manifest.permission.POST_NOTIFICATIONS }, ASK_NOTIFY));
        }

        @JavascriptInterface
        public synchronized boolean endFile() {
            if (!closeOut()) return false;
            final boolean saved = toDownloads(Environment.DIRECTORY_DOWNLOADS);
            final File f = outFile;
            final String mime = outMime;
            runOnUiThread(() -> {
                if (saved) Toast.makeText(MainActivity.this, f.getName() + " İndirilenler klasörüne kaydedildi", Toast.LENGTH_LONG).show();
                try {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType(mime);
                    send.putExtra(Intent.EXTRA_STREAM, shareUri(f));
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(send, f.getName()));
                } catch (Exception e) {
                    if (!saved) Toast.makeText(MainActivity.this, "Dosya kaydedilemedi: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
            return saved || Build.VERSION.SDK_INT < 29;
        }

        @JavascriptInterface
        public void saveFile(final String name, final String mime, final String b64) {
            runOnUiThread(() -> {
                try {
                    byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                    String fname = (name == null || name.isEmpty()) ? "defter.pdf" : name;
                    String type = (mime == null || mime.isEmpty()) ? "application/pdf" : mime;
                    boolean saved = false;

                    // Android 10+: İndirilenler klasörüne kaydet.
                    if (Build.VERSION.SDK_INT >= 29) {
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.Downloads.DISPLAY_NAME, fname);
                        cv.put(MediaStore.Downloads.MIME_TYPE, type);
                        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                        Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                        if (u != null) {
                            try (OutputStream os = getContentResolver().openOutputStream(u)) {
                                os.write(bytes);
                                saved = true;
                            }
                        }
                    }

                    // Paylaş menüsü (Drive, WhatsApp, Dosyalar, ...).
                    File dir = new File(getCacheDir(), "pdf");
                    dir.mkdirs();
                    File f = new File(dir, fname);
                    try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(bytes); }
                    Uri share = FileProvider.getUriForFile(MainActivity.this, "com.ferhat.defter.files", f);
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType(type);
                    send.putExtra(Intent.EXTRA_STREAM, share);
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(send, fname));

                    if (saved) Toast.makeText(MainActivity.this, fname + " İndirilenler klasörüne kaydedildi", Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "PDF kaydedilemedi: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }
    }
}
