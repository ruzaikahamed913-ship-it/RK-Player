package com.ruzaik.reader;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.FileProvider;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map.Entry;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends BridgeActivity {
  private static class Doc { File file; Uri uri; }

  private static final Set<String> EXT = new HashSet<>(Arrays.asList("pdf", "docx", "txt", "md"));
  private final List<Doc> docs = Collections.synchronizedList(new ArrayList<Doc>());
  private volatile String pendingJson = null;

  /* functions the web page calls as NativeDocs.xxx() */
  private class NativeApi {
    @JavascriptInterface public String pending() { String s = pendingJson; pendingJson = null; return s == null ? "" : s; }
    @JavascriptInterface public void scan() { runOnUiThread(() -> doScan()); }
    @JavascriptInterface public void askAccess() { runOnUiThread(() -> requestAccess()); }
    @JavascriptInterface public String roots() { return rootsJson(); }
    @JavascriptInterface public String listDirs(String path) { return listDirsJson(path); }
    @JavascriptInterface public boolean mkdir(String parent, String name) { return makeDir(parent, name); }
    @JavascriptInterface public String info(String pathsJson) { return infoJson(pathsJson); }
    @JavascriptInterface public void fileOp(final String mode, final String pathsJson, final String dest) {
      new Thread(() -> runFileOp(mode, pathsJson, dest)).start();
    }
    @JavascriptInterface public void shareDoc(final int id) { runOnUiThread(() -> shareExisting(id)); }
    @JavascriptInterface public void shareBegin(final String token, final String name) { shareStart(token, name); }
    @JavascriptInterface public void shareChunk(final String token, final String base64) { shareWrite(token, base64); }
    @JavascriptInterface public void shareFinish(final String token) { runOnUiThread(() -> shareEnd(token)); }
  }

  /* ---------- permission ---------- */
  private boolean hasAccess() {
    if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
    return checkSelfPermission("android.permission.READ_EXTERNAL_STORAGE") == PackageManager.PERMISSION_GRANTED;
  }

  private void requestAccess() {
    if (Build.VERSION.SDK_INT >= 30) {
      try {
        Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
        i.setData(Uri.parse("package:" + getPackageName()));
        startActivity(i);
      } catch (Exception e) {
        startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
      }
    } else {
      ActivityCompat.requestPermissions(this, new String[]{"android.permission.READ_EXTERNAL_STORAGE"}, 91);
    }
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(code, permissions, results);
    if (code != 91) return;
    if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) doScan();
    else push("window.__perm&&window.__perm('need')");
  }

  @Override
  public void onResume() {
    super.onResume();
    push("window.__resume&&window.__resume()");
  }

  private void push(final String js) {
    runOnUiThread(() -> {
      if (getBridge() != null && getBridge().getWebView() != null) getBridge().getWebView().evaluateJavascript(js, null);
    });
  }

  /* ---------- storage roots (internal + SD card), folder browsing, file ops ---------- */
  private String rootsJson() {
    JSONArray out = new JSONArray();
    try {
      out.put(new JSONObject().put("name", "Internal storage").put("path", Environment.getExternalStorageDirectory().getAbsolutePath()));
      StorageManager sm = (StorageManager) getSystemService(Context.STORAGE_SERVICE);
      for (StorageVolume v : sm.getStorageVolumes()) {
        if (v.isPrimary()) continue;
        File d = null;
        try { d = (File) StorageVolume.class.getMethod("getDirectory").invoke(v); } catch (Throwable e) { }
        if (d == null) continue;
        String name = v.getDescription(this);
        out.put(new JSONObject().put("name", name == null ? "SD card" : name).put("path", d.getAbsolutePath()));
      }
    } catch (Throwable e) { }
    return out.toString();
  }

  private String listDirsJson(String path) {
    JSONArray out = new JSONArray();
    try {
      File[] kids = new File(path).listFiles();
      if (kids != null) {
        Arrays.sort(kids, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File f : kids) if (f.isDirectory() && !f.getName().startsWith(".")) out.put(new JSONObject().put("n", f.getName()).put("p", f.getAbsolutePath()));
      }
    } catch (Throwable e) { }
    return out.toString();
  }

  private boolean makeDir(String parent, String name) {
    if (name == null || name.trim().isEmpty() || name.contains("/")) return false;
    return new File(parent, name.trim()).mkdirs();
  }

  private List<String> parsePaths(String json) {
    List<String> out = new ArrayList<>();
    try { JSONArray a = new JSONArray(json); for (int i = 0; i < a.length(); i++) out.add(a.getString(i)); } catch (Exception e) { }
    return out;
  }

  private String infoJson(String pathsJson) {
    long files = 0, bytes = 0;
    for (String p : parsePaths(pathsJson)) {
      long[] r = countTree(new File(p));
      files += r[0]; bytes += r[1];
    }
    try { return new JSONObject().put("files", files).put("bytes", bytes).toString(); } catch (Exception e) { return "{}"; }
  }

  private long[] countTree(File f) {
    long files = 0, bytes = 0;
    if (f.isDirectory()) {
      File[] kids = f.listFiles();
      if (kids != null) for (File k : kids) { long[] r = countTree(k); files += r[0]; bytes += r[1]; }
    } else { files = 1; bytes = f.length(); }
    return new long[]{files, bytes};
  }

  private File uniqueDest(File target) {
    if (!target.exists()) return target;
    String n = target.getName(), base = n, ext = "";
    int k = n.lastIndexOf('.');
    if (k > 0) { base = n.substring(0, k); ext = n.substring(k); }
    File parent = target.getParentFile();
    for (int i = 2; i < 1000; i++) {
      File t = new File(parent, base + " (" + i + ")" + ext);
      if (!t.exists()) return t;
    }
    return target;
  }

  private void copyTree(File src, File dst) throws Exception {
    if (src.isDirectory()) {
      dst.mkdirs();
      File[] kids = src.listFiles();
      if (kids != null) for (File k : kids) copyTree(k, new File(dst, k.getName()));
    } else {
      dst.getParentFile().mkdirs();
      Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private boolean deleteTree(File f) {
    if (f.isDirectory()) {
      File[] kids = f.listFiles();
      if (kids != null) for (File k : kids) deleteTree(k);
    }
    return f.delete();
  }

  private void runFileOp(String mode, String pathsJson, String dest) {
    int ok = 0, fail = 0; String lastErr = null;
    for (String p : parsePaths(pathsJson)) {
      try {
        File src = new File(p);
        if ("delete".equals(mode)) {
          if (deleteTree(src)) ok++; else fail++;
        } else {
          File target = uniqueDest(new File(dest, src.getName()));
          copyTree(src, target);
          if ("move".equals(mode)) deleteTree(src);
          ok++;
        }
      } catch (Throwable e) { fail++; lastErr = e.getClass().getSimpleName(); }
    }
    try {
      JSONObject r = new JSONObject().put("mode", mode).put("ok", ok).put("fail", fail);
      if (lastErr != null) r.put("err", lastErr);
      push("window.__opdone&&window.__opdone(" + r.toString() + ")");
    } catch (Exception e) { }
  }

  /* ---------- share a document (system chooser: WhatsApp, Gmail, Files, Bluetooth, etc.) ---------- */
  private final Map<String, File> shareTmp = new ConcurrentHashMap<>();
  private final Map<String, FileOutputStream> shareStreams = new ConcurrentHashMap<>();

  private String mimeFor(String name) {
    String n = name.toLowerCase(Locale.ROOT);
    if (n.endsWith(".pdf")) return "application/pdf";
    if (n.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    if (n.endsWith(".txt") || n.endsWith(".md")) return "text/plain";
    return "application/octet-stream";
  }

  private String sanitize(String name) {
    String n = name.replaceAll("[^A-Za-z0-9._\\- ]", "_");
    return n.isEmpty() ? "document" : n;
  }

  private void launchShare(File f, String mime) {
    try {
      Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
      Intent send = new Intent(Intent.ACTION_SEND);
      send.setType(mime);
      send.putExtra(Intent.EXTRA_STREAM, uri);
      send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
      startActivity(Intent.createChooser(send, "Share"));
    } catch (Exception e) { }
  }

  private void shareExisting(int id) {
    try {
      Doc d = docs.get(id);
      String name = d.file != null ? d.file.getName() : displayName(d.uri);
      File dir = new File(getCacheDir(), "share");
      dir.mkdirs();
      File out = new File(dir, sanitize(name));
      try (InputStream in = d.file != null ? new FileInputStream(d.file) : getContentResolver().openInputStream(d.uri);
           FileOutputStream os = new FileOutputStream(out)) {
        byte[] buf = new byte[65536];
        int n;
        while (in != null && (n = in.read(buf)) > 0) os.write(buf, 0, n);
      }
      launchShare(out, mimeFor(name));
    } catch (Exception e) { }
  }

  private void shareStart(String token, String name) {
    try {
      File dir = new File(getCacheDir(), "share");
      dir.mkdirs();
      File f = new File(dir, sanitize(name));
      shareTmp.put(token, f);
      shareStreams.put(token, new FileOutputStream(f));
    } catch (Exception e) { }
  }

  private void shareWrite(String token, String base64) {
    try {
      FileOutputStream fo = shareStreams.get(token);
      if (fo != null) fo.write(Base64.decode(base64, Base64.NO_WRAP));
    } catch (Exception e) { }
  }

  private void shareEnd(String token) {
    try {
      FileOutputStream fo = shareStreams.remove(token);
      if (fo != null) fo.close();
      File f = shareTmp.remove(token);
      if (f != null) launchShare(f, mimeFor(f.getName()));
    } catch (Exception e) { }
  }

  /* ---------- find documents on the phone ---------- */
  private void doScan() {
    if (!hasAccess()) { push("window.__perm&&window.__perm('need')"); return; }
    new Thread(() -> {
      JSONArray out = new JSONArray();
      try { walk(out); } catch (Throwable e) { }
      push("window.__library(" + out.toString() + ")");
    }).start();
  }

  private void walk(JSONArray out) throws Exception {
    ArrayDeque<File> stack = new ArrayDeque<>();
    stack.push(Environment.getExternalStorageDirectory());
    int count = 0;
    while (!stack.isEmpty() && count < 40000) {
      File dir = stack.pop();
      File[] kids = dir.listFiles();
      if (kids == null) continue;
      for (File f : kids) {
        String n = f.getName();
        if (n.startsWith(".")) continue;
        if (f.isDirectory()) { if (!"Android".equals(n)) stack.push(f); continue; }
        int k = n.lastIndexOf('.');
        if (k < 0) continue;
        String e = n.substring(k + 1).toLowerCase(Locale.ROOT);
        if (!EXT.contains(e)) continue;
        Doc d = new Doc();
        d.file = f;
        int id;
        synchronized (docs) { id = docs.size(); docs.add(d); }
        out.put(new JSONObject().put("id", id).put("n", n).put("s", f.length()).put("m", f.lastModified() / 1000).put("f", dir.getAbsolutePath()).put("e", e));
        count++;
      }
    }
  }

  /* ---------- hands a document to the page (no copying) ---------- */
  private class DocClient extends BridgeWebViewClient {
    DocClient(Bridge b) { super(b); }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
      Uri u = request.getUrl();
      if (u != null && "/_doc".equals(u.getPath())) {
        try {
          return serve(u);
        } catch (Exception e) {
          return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", new HashMap<String, String>(), new ByteArrayInputStream(new byte[0]));
        }
      }
      return super.shouldInterceptRequest(view, request);
    }
  }

  private WebResourceResponse serve(Uri u) throws Exception {
    Doc d = docs.get(Integer.parseInt(u.getQueryParameter("id")));
    InputStream in;
    long len = -1;
    if (d.file != null) { in = new FileInputStream(d.file); len = d.file.length(); }
    else { in = getContentResolver().openInputStream(d.uri); }
    Map<String, String> h = new HashMap<>();
    h.put("Access-Control-Allow-Origin", "*");
    if (len >= 0) h.put("Content-Length", String.valueOf(len));
    return new WebResourceResponse("application/octet-stream", null, 200, "OK", h, in);
  }

  /* ---------- back button: page decides (document -> list -> exit) ---------- */
  @Override
  public void onBackPressed() {
    WebView wv = getBridge() != null ? getBridge().getWebView() : null;
    if (wv == null) { finish(); return; }
    wv.evaluateJavascript("window.__back?window.__back():false", v -> {
      if (!"true".equals(v)) finish();
    });
  }

  @Override
  public void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    WebView wv = getBridge().getWebView();
    wv.addJavascriptInterface(new NativeApi(), "NativeDocs");
    wv.setWebViewClient(new DocClient(getBridge()));
    handle(getIntent());
  }

  @Override
  public void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    handle(intent);
  }

  private String displayName(Uri uri) {
    String name = null;
    try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
      if (c != null && c.moveToFirst()) {
        int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
        if (i >= 0) name = c.getString(i);
      }
    } catch (Exception e) { }
    if (name == null || name.isEmpty()) {
      String p = uri.getLastPathSegment();
      name = (p == null || p.isEmpty()) ? "file" : p;
    }
    if (!name.contains(".")) {
      String t = getContentResolver().getType(uri);
      if ("application/pdf".equals(t)) name += ".pdf";
      else if (t != null && t.contains("wordprocessingml")) name += ".docx";
      else if ("text/plain".equals(t)) name += ".txt";
    }
    return name;
  }

  private long sizeOf(Uri uri) {
    try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
      if (c != null && c.moveToFirst()) {
        int i = c.getColumnIndex(OpenableColumns.SIZE);
        if (i >= 0) return c.getLong(i);
      }
    } catch (Exception e) { }
    return 0;
  }

  /* a document was opened from another app ("Open with") */
  private void handle(Intent intent) {
    if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) return;
    try {
      Uri uri = intent.getData();
      Doc d = new Doc();
      d.uri = uri;
      int id;
      synchronized (docs) { id = docs.size(); docs.add(d); }
      pendingJson = new JSONObject().put("id", id).put("name", displayName(uri)).put("size", sizeOf(uri)).toString();
      push("window.__checkNative&&window.__checkNative()");
    } catch (Exception e) { }
  }
}
