package com.ruzaik.player;

import android.app.PictureInPictureParams;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Rational;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.BridgeActivity;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

public class MainActivity extends BridgeActivity {
  private static final int PICK = 77;
  private final List<Uri> uris = new ArrayList<>();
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

  /* ---------- functions the web page calls as NativePlayer.xxx() ---------- */
  private class NativeApi {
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
    @JavascriptInterface public void mute(boolean m) { try { if (mp != null) mp.setVolume(m ? 0 : 100); } catch (Throwable e) { } }
    @JavascriptInterface public void setScale(int n) { applyScale(n); }
    @JavascriptInterface public String tracks(String kind) { return listTracks(kind); }
    @JavascriptInterface public void setTrack(String kind, int id) { chooseTrack(kind, id); }
    @JavascriptInterface public String state() { return stateString(); }

    @JavascriptInterface public void immersive(final boolean on) { runOnUiThread(() -> setImmersive(on)); }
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
    libVLC = new LibVLC(this, new ArrayList<String>());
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
          case MediaPlayer.Event.Playing: ended = false; buffering = false; break;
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
    m.setHWDecoderEnabled(true, false);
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

  /* ---------- file picking ---------- */
  private void pickFiles() {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    i.addCategory(Intent.CATEGORY_OPENABLE);
    i.setType("*/*");
    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
    startActivityForResult(i, PICK);
  }

  @Override
  protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req != PICK || res != RESULT_OK || data == null) return;
    List<Uri> picked = new ArrayList<>();
    if (data.getClipData() != null) {
      for (int i = 0; i < data.getClipData().getItemCount(); i++) picked.add(data.getClipData().getItemAt(i).getUri());
    } else if (data.getData() != null) picked.add(data.getData());
    try {
      JSONArray arr = new JSONArray();
      for (Uri u : picked) {
        int id = uris.size();
        uris.add(u);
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
  private void setImmersive(boolean on) {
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
  protected void onUserLeaveHint() {
    super.onUserLeaveHint();
    if (isPlaying) enterPip();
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
  protected void onStop() {
    super.onStop();
    boolean pip = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode();
    if (mp != null && !pip) { try { mp.pause(); } catch (Throwable e) { } }
  }

  @Override
  protected void onDestroy() {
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
    handle(getIntent());
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    handle(intent);
  }

  /* a video was opened from the gallery / file manager ("Open with") */
  private void handle(Intent intent) {
    if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) return;
    try {
      Uri uri = intent.getData();
      int id = uris.size();
      uris.add(uri);
      pendingJson = new JSONObject().put("id", id).put("name", displayName(uri)).put("size", sizeOf(uri)).toString();
      runOnUiThread(() -> {
        if (getBridge() != null && getBridge().getWebView() != null)
          getBridge().getWebView().evaluateJavascript("window.__checkNative&&window.__checkNative()", null);
      });
    } catch (Exception e) { }
  }
}
