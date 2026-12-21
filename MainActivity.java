package com.ruzaik.player;

import android.app.PictureInPictureParams;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.util.Rational;
import android.util.Size;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.BridgeActivity;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

public class MainActivity extends BridgeActivity {
  private static final int PICK = 77;
  private final List<Uri> uris = Collections.synchronizedList(new ArrayList<Uri>());
  private final Map<String, Integer> uriIdx = new HashMap<>();
  private final ExecutorService thumbPool = Executors.newSingleThreadExecutor();
  private final Set<Integer> thumbBusy = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
  private volatile String pendingJson = null;
  private volatile boolean isPlaying = false;

  private LibVLC libVLC;
  private MediaPlayer mp;
  private VLCVideoLayout vlcLayout;
  private ParcelFileDescriptor curPfd;
  private volatile boolean ended = false, buffering = false;
  private volatile String error = null;
  private int vw = 0, vh = 0;
  private float rate = 1f;
  private boolean muted = false;
  private volatile boolean autoPip = true, bgPlay = false, pauseNoisy = true;
  private volatile String decoder = "auto", audioLang = "", subLang = "";
  private volatile int boost = 100;
  private volatile long audioDelay = 0;

  private final BroadcastReceiver noisy = new BroadcastReceiver() {
    @Override public void onReceive(Context c, Intent i) {
      if (pauseNoisy && mp != null) { try { mp.pause(); } catch (Throwable e) { } }
    }
  };

  /* ---------- functions the web page calls as NativePlayer.xxx() ---------- */
  private class NativeApi {
    @JavascriptInterface public void scan() { runOnUiThread(() -> doScan()); }
    @JavascriptInterface public void setConfig(String json) {
      try {
        JSONObject o = new JSONObject(json);
        autoPip = o.optBoolean("autoPip", true);
        bgPlay = o.optBoolean("bgPlay", false);
        pauseNoisy = o.optBoolean("pauseNoisy", true);
        decoder = o.optString("decoder", "auto");
        boost = o.optInt("boost", 100);
        audioDelay = o.optLong("audioDelay", 0);
        audioLang = o.optString("audioLang", "");
        subLang = o.optString("subLang", "");
        runOnUiThread(() -> applyAudioCfg());
      } catch (Exception e) { }
    }
    @JavascriptInterface public void setZoom(final float z, final float x, final float y) {
      runOnUiThread(() -> {
        if (vlcLayout == null) return;
        vlcLayout.setScaleX(z); vlcLayout.setScaleY(z);
        vlcLayout.setTranslationX(x); vlcLayout.setTranslationY(y);
      });
    }
    @JavascriptInterface public void clearThumbs() {
      File[] fs = new File(getCacheDir(), "th").listFiles();
      if (fs != null) for (File f : fs) f.delete();
    }
    @JavascriptInterface public void thumb(final int id) { makeThumb(id); }
    @JavascriptInterface public void openSettings() {
      runOnUiThread(() -> {
        Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        i.setData(Uri.parse("package:" + getPackageName()));
        startActivity(i);
      });
    }
    @JavascriptInterface public String pending() { String s = pendingJson; pendingJson = null; return s == null ? "" : s; }
    @JavascriptInterface public void pick() { runOnUiThread(() -> pickFiles()); }
    @JavascriptInterface public String readText(int id) { return readTextFile(id); }
    @JavascriptInterface public void open(final int id) { runOnUiThread(() -> { if (id >= 0 && id < uris.size()) openUri(uris.get(id)); }); }
    @JavascriptInterface public void openUrl(final String url) { runOnUiThread(() -> openLink(url)); }
    @JavascriptInterface public void playPause() { try { if (mp != null) { if (mp.isPlaying()) mp.pause(); else mp.play(); } } catch (Throwable e) { } }
    @JavascriptInterface public void play() { try { if (mp != null) mp.play(); } catch (Throwable e) { } }
    @JavascriptInterface public void pause() { try { if (mp != null) mp.pause(); } catch (Throwable e) { } }
    @JavascriptInterface public void stop() { try { if (mp != null) mp.stop(); isPlaying = false; } catch (Throwable e) { } }
    @JavascriptInterface public void seek(long ms) { try { if (mp != null) { mp.setTime(Math.max(0, ms)); ended = false; } } catch (Throwable e) { } }
    @JavascriptInterface public void setRate(float r) { rate = r; try { if (mp != null) mp.setRate(r); } catch (Throwable e) { } }
    @JavascriptInterface public void mute(boolean m) { muted = m; try { if (mp != null) mp.setVolume(m ? 0 : boost); } catch (Throwable e) { } }
    @JavascriptInterface public void setScale(int n) { applyScale(n); }
    @JavascriptInterface public String tracks(String kind) { return listTracks(kind); }
    @JavascriptInterface public void setTrack(String kind, int id) { chooseTrack(kind, id); }
    @JavascriptInterface public String state() { return stateString(); }

    @JavascriptInterface public void immersive(final boolean on) { runOnUiThread(() -> applyImmersive(on)); }
    @JavascriptInterface public void orientation(final String m) {
      runOnUiThread(() -> {
        int o = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        if ("landscape".equals(m)) o = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        else if ("portrait".equals(m)) o = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        setRequestedOrientation(o);
      });
    }
    @JavascriptInterface public void keepOn(final boolean on) {
      runOnUiThread(() -> {
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      });
    }
    @JavascriptInterface public void setBrightness(final float b) {
      runOnUiThread(() -> {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = b;
        getWindow().setAttributes(lp);
      });
    }
    @JavascriptInterface public float getBrightness() {
      float b = getWindow().getAttributes().screenBrightness;
      if (b < 0) {
        try { b = android.provider.Settings.System.getInt(getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f; }
        catch (Exception e) { b = 0.5f; }
      }
      return b;
    }
    @JavascriptInterface public int maxVolume() { return audio().getStreamMaxVolume(AudioManager.STREAM_MUSIC); }
    @JavascriptInterface public int getVolume() { return audio().getStreamVolume(AudioManager.STREAM_MUSIC); }
    @JavascriptInterface public void setVolume(int v) { audio().setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); }
    @JavascriptInterface public void pip() { runOnUiThread(() -> enterPip()); }
  }

  private AudioManager audio() { return (AudioManager) getSystemService(Context.AUDIO_SERVICE); }

  /* ---------- VLC engine ---------- */
  private void ensurePlayer() throws Exception {
    if (mp != null) return;
    ArrayList<String> opts = new ArrayList<>();
    if (audioLang != null && !audioLang.isEmpty()) opts.add("--audio-language=" + audioLang);
    if (subLang != null && !subLang.isEmpty()) opts.add("--sub-language=" + subLang);
    libVLC = new LibVLC(this, opts);
    mp = new MediaPlayer(libVLC);
    vlcLayout = new VLCVideoLayout(this);
    vlcLayout.setBackgroundColor(Color.BLACK);
    WebView wv = getBridge().getWebView();
    ViewGroup parent = (ViewGroup) wv.getParent();
    parent.addView(vlcLayout, 0, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    wv.setBackgroundColor(Color.TRANSPARENT);
    for (Method m : MediaPlayer.class.getMethods()) {
      if (m.getName().equals("attachViews") && m.getParameterTypes().length == 4) {
        m.invoke(mp, vlcLayout, null, true, true);
        break;
      }
    }
    mp.setEventListener(new MediaPlayer.EventListener() {
      @Override public void onEvent(MediaPlayer.Event e) {
        switch (e.type) {
          case MediaPlayer.Event.Playing: ended = false; buffering = false; applyAudioCfg(); break;
          case MediaPlayer.Event.EndReached: ended = true; break;
          case MediaPlayer.Event.EncounteredError: error = "This file could not be played."; break;
          case MediaPlayer.Event.Buffering: buffering = e.getBuffering() < 100f; break;
          default: break;
        }
      }
    });
  }

  private void startMedia(Media m) {
    ended = false; buffering = false; error = null; vw = 0; vh = 0;
    m.setHWDecoderEnabled(!"sw".equals(decoder), "hwplus".equals(decoder));
    mp.setMedia(m);
    m.release();
    mp.play();
    try { mp.setRate(rate); } catch (Throwable e) { }
  }

  private void openUri(Uri uri) {
    try {
      ensurePlayer();
      ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
      if (curPfd != null) { try { curPfd.close(); } catch (Exception e) { } }
      curPfd = pfd;
      startMedia(new Media(libVLC, pfd.getFileDescriptor()));
    } catch (Throwable e) { error = "Player engine could not start: " + e.getClass().getSimpleName(); }
  }

  private void openLink(String url) {
    try {
      ensurePlayer();
      startMedia(new Media(libVLC, Uri.parse(url)));
    } catch (Throwable e) { error = "Could not open this link."; }
  }

  private void applyAudioCfg() {
    if (mp == null) return;
    try { if (!muted) mp.setVolume(boost); } catch (Throwable e) { }
    try { MediaPlayer.class.getMethod("setAudioDelay", long.class).invoke(mp, audioDelay * 1000L); } catch (Throwable e) { }
  }

  /* Back button: ask the page first (player -> folder list -> folders), exit only from the top screen */
  @Override
  public void onBackPressed() {
    WebView wv = getBridge() != null ? getBridge().getWebView() : null;
    if (wv == null) { finish(); return; }
    wv.evaluateJavascript("window.__back?window.__back():false", v -> {
      if (!"true".equals(v)) finish();
    });
  }

  private void applyScale(int n) {
    try {
      String[] names = {"SURFACE_BEST_FIT", "SURFACE_FIT_SCREEN", "SURFACE_FILL", "SURFACE_16_9", "SURFACE_4_3", "SURFACE_ORIGINAL"};
      Class<?> c = Class.forName("org.videolan.libvlc.MediaPlayer$ScaleType");
      Object val = null;
      for (Object o : c.getEnumConstants()) { if (o.toString().equals(names[n])) val = o; }
      if (val != null && mp != null) MediaPlayer.class.getMethod("setVideoScale", c).invoke(mp, val);
    } catch (Throwable e) { }
  }

  private String listTracks(String kind) {
    JSONArray out = new JSONArray();
    try {
      boolean audio = "audio".equals(kind);
      Object[] arr = (Object[]) MediaPlayer.class.getMethod(audio ? "getAudioTracks" : "getSpuTracks").invoke(mp);
      int cur = (Integer) MediaPlayer.class.getMethod(audio ? "getAudioTrack" : "getSpuTrack").invoke(mp);
      if (arr != null) {
        for (Object t : arr) {
          int id = t.getClass().getField("id").getInt(t);
          String name = String.valueOf(t.getClass().getField("name").get(t));
          out.put(new JSONObject().put("id", id).put("name", name).put("cur", id == cur));
        }
      }
    } catch (Throwable e) { }
    return out.toString();
  }

  private void chooseTrack(String kind, int id) {
    try { MediaPlayer.class.getMethod("audio".equals(kind) ? "setAudioTrack" : "setSpuTrack", int.class).invoke(mp, id); } catch (Throwable e) { }
  }

  private String stateString() {
    if (mp == null) return "0|0|0|0|0|0|" + (error == null ? "" : error) + "|0";
    try {
      boolean p = mp.isPlaying();
      isPlaying = p;
      if (vw == 0) {
        try {
          Object vt = MediaPlayer.class.getMethod("getCurrentVideoTrack").invoke(mp);
          if (vt != null) { vw = vt.getClass().getField("width").getInt(vt); vh = vt.getClass().getField("height").getInt(vt); }
        } catch (Throwable e) { }
      }
      return mp.getTime() + "|" + mp.getLength() + "|" + (p ? 1 : 0) + "|" + vw + "|" + vh + "|" + (ended ? 1 : 0) + "|" + (error == null ? "" : error) + "|" + (buffering ? 1 : 0);
    } catch (Throwable e) { return "0|0|0|0|0|0||0"; }
  }

  /* ---------- media library (folders list) ---------- */
  private void push(final String js) {
    runOnUiThread(() -> {
      if (getBridge() != null && getBridge().getWebView() != null) getBridge().getWebView().evaluateJavascript(js, null);
    });
  }

  private String[] perms() {
    if (Build.VERSION.SDK_INT >= 33) return new String[]{"android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO"};
    return new String[]{"android.permission.READ_EXTERNAL_STORAGE"};
  }

  private boolean has(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

  private void doScan() {
    final String[] p = perms();
    if (!has(p[0])) { ActivityCompat.requestPermissions(this, p, 91); return; }
    final boolean audioOk = p.length < 2 || has(p[1]);
    new Thread(() -> {
      try {
        JSONArray out = new JSONArray();
        queryInto(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "v", out);
        if (audioOk) queryInto(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "a", out);
        push("window.__library(" + out.toString() + ")");
      } catch (Exception e) { push("window.__library([])"); }
    }).start();
  }

  private void queryInto(Uri base, String type, JSONArray out) throws Exception {
    String[] cols = {"_id", "_display_name", "_size", "duration", "_data", "date_modified"};
    try (Cursor c = getContentResolver().query(base, cols, null, null, null)) {
      if (c == null) return;
      while (c.moveToNext()) {
        String name = c.getString(1);
        if (name == null) continue;
        String path = c.getString(4);
        int k = path == null ? -1 : path.lastIndexOf('/');
        String folder = k > 0 ? path.substring(0, k) : "Other";
        Uri u = ContentUris.withAppendedId(base, c.getLong(0));
        int id;
        synchronized (uris) {
          Integer have = uriIdx.get(u.toString());
          if (have == null) { have = uris.size(); uris.add(u); uriIdx.put(u.toString(), have); }
          id = have;
        }
        out.put(new JSONObject().put("id", id).put("n", name).put("s", c.getLong(2)).put("d", c.getLong(3)).put("f", folder).put("t", type).put("m", c.getLong(5)));
      }
    }
  }

  private void makeThumb(final int id) {
    if (!thumbBusy.add(id)) return;
    thumbPool.execute(() -> {
      try {
        Uri u = uris.get(id);
        File dir = new File(getCacheDir(), "th");
        dir.mkdirs();
        File f = new File(dir, "v" + ContentUris.parseId(u) + ".jpg");
        byte[] data = null;
        if (f.exists()) {
          data = new byte[(int) f.length()];
          try (FileInputStream fi = new FileInputStream(f)) {
            int off = 0, n;
            while (off < data.length && (n = fi.read(data, off, data.length - off)) > 0) off += n;
          }
        } else {
          Bitmap bm;
          if (Build.VERSION.SDK_INT >= 29) bm = getContentResolver().loadThumbnail(u, new Size(320, 180), null);
          else bm = MediaStore.Video.Thumbnails.getThumbnail(getContentResolver(), ContentUris.parseId(u), MediaStore.Video.Thumbnails.MINI_KIND, null);
          if (bm != null) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.JPEG, 75, bo);
            data = bo.toByteArray();
            try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(data); }
          }
        }
        if (data != null) push("window.__thumb(" + id + ",'data:image/jpeg;base64," + Base64.encodeToString(data, Base64.NO_WRAP) + "')");
      } catch (Exception e) { }
      thumbBusy.remove(id);
    });
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(code, permissions, results);
    if (code != 91) return;
    if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) doScan();
    else push("window.__perm&&window.__perm('denied')");
  }

  /* ---------- file picking ---------- */
  private void pickFiles() {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    i.addCategory(Intent.CATEGORY_OPENABLE);
    i.setType("*/*");
    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
    startActivityForResult(i, PICK);
  }

  @Override
  public void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req != PICK || res != RESULT_OK || data == null) return;
    List<Uri> picked = new ArrayList<>();
    if (data.getClipData() != null) {
      for (int i = 0; i < data.getClipData().getItemCount(); i++) picked.add(data.getClipData().getItemAt(i).getUri());
    } else if (data.getData() != null) picked.add(data.getData());
    try {
      JSONArray arr = new JSONArray();
      for (Uri u : picked) {
        int id;
        synchronized (uris) { id = uris.size(); uris.add(u); }
        arr.put(new JSONObject().put("id", id).put("name", displayName(u)).put("size", sizeOf(u)));
      }
      final String js = "window.__picked&&window.__picked(" + arr.toString() + ")";
      getBridge().getWebView().post(() -> getBridge().getWebView().evaluateJavascript(js, null));
    } catch (Exception e) { }
  }

  private String readTextFile(int id) {
    try (InputStream in = getContentResolver().openInputStream(uris.get(id))) {
      ByteArrayOutputStream bo = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n, total = 0;
      while ((n = in.read(buf)) > 0 && total < 5000000) { bo.write(buf, 0, n); total += n; }
      return new String(bo.toByteArray(), "UTF-8");
    } catch (Exception e) { return ""; }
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
      name = (p == null || p.isEmpty()) ? "Video" : p;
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

  /* ---------- window helpers ---------- */
  private void applyImmersive(boolean on) {
    WindowCompat.setDecorFitsSystemWindows(getWindow(), !on);
    WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
    if (c == null) return;
    if (on) {
      c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
      c.hide(WindowInsetsCompat.Type.systemBars());
    } else {
      c.show(WindowInsetsCompat.Type.systemBars());
    }
  }

  private void enterPip() {
    if (Build.VERSION.SDK_INT >= 26) {
      try { enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9)).build()); }
      catch (Exception e) { }
    }
  }

  @Override
  public void onUserLeaveHint() {
    super.onUserLeaveHint();
    if (isPlaying && autoPip) enterPip();
  }

  @Override
  public void onPictureInPictureModeChanged(boolean inPip, Configuration cfg) {
    super.onPictureInPictureModeChanged(inPip, cfg);
    runOnUiThread(() -> {
      if (getBridge() != null && getBridge().getWebView() != null)
        getBridge().getWebView().evaluateJavascript("window.__pip&&window.__pip(" + inPip + ")", null);
    });
  }

  @Override
  public void onStop() {
    super.onStop();
    boolean pip = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode();
    if (mp != null && !pip && !bgPlay) { try { mp.pause(); } catch (Throwable e) { } }
  }

  @Override
  public void onDestroy() {
    try { unregisterReceiver(noisy); } catch (Throwable e) { }
    try {
      if (mp != null) { mp.stop(); mp.detachViews(); mp.release(); }
      if (libVLC != null) libVLC.release();
    } catch (Throwable e) { }
    super.onDestroy();
  }

  @Override
  public void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    getBridge().getWebView().addJavascriptInterface(new NativeApi(), "NativePlayer");
    ContextCompat.registerReceiver(this, noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_EXPORTED);
    handle(getIntent());
  }

  @Override
  public void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    handle(intent);
  }

  /* a video was opened from the gallery / file manager ("Open with") */
  private void handle(Intent intent) {
    if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) return;
    try {
      Uri uri = intent.getData();
      int id;
      synchronized (uris) { id = uris.size(); uris.add(uri); }
      pendingJson = new JSONObject().put("id", id).put("name", displayName(uri)).put("size", sizeOf(uri)).toString();
      runOnUiThread(() -> {
        if (getBridge() != null && getBridge().getWebView() != null)
          getBridge().getWebView().evaluateJavascript("window.__checkNative&&window.__checkNative()", null);
      });
    } catch (Exception e) { }
  }
}
