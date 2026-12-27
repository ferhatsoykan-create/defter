package com.ferhat.defter;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

public class MainActivity extends Activity {
    private static final String START_URL = "https://appassets.androidplatform.net/assets/index.html";
    private static final int PICK_FILE = 1;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private File cameraFile;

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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
            .build();

        web = new WebView(this);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        setContentView(web);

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
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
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
                if (t.startsWith("image/") && getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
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

        @JavascriptInterface
        public synchronized boolean endFile() {
            if (out == null) return false;
            try {
                out.close();
            } catch (Exception e) {
                return false;
            } finally {
                out = null;
            }
            boolean ok = false;
            if (Build.VERSION.SDK_INT >= 29) {
                Uri u = null;
                try {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, outFile.getName());
                    cv.put(MediaStore.Downloads.MIME_TYPE, outMime);
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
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
            final boolean saved = ok;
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
