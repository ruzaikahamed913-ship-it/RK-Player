import os, shutil, zlib, struct

# ---------- 1. manifest: "Open with" for video/audio + Picture-in-Picture ----------
mp = 'android/app/src/main/AndroidManifest.xml'
m = open(mp, encoding='utf-8').read()
flt = '''        <intent-filter>
            <action android:name="android.intent.action.VIEW" />
            <category android:name="android.intent.category.DEFAULT" />
            <category android:name="android.intent.category.BROWSABLE" />
            <data android:scheme="content" />
            <data android:scheme="file" />
            <data android:mimeType="video/*" />
            <data android:mimeType="audio/*" />
            <data android:mimeType="application/x-matroska" />
        </intent-filter>
'''
if 'video/*' not in m:
    i = m.index('</activity>')
    m = m[:i] + flt + '    ' + m[i:]
if 'supportsPictureInPicture' not in m:
    m = m.replace('<activity', '<activity android:supportsPictureInPicture="true"', 1)
if 'READ_MEDIA_VIDEO' not in m:
    perms = '''    <uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />
    <uses-permission android:name="android.permission.READ_MEDIA_AUDIO" />
    <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
'''
    j = m.rindex('</manifest>')
    m = m[:j] + perms + m[j:]
open(mp, 'w', encoding='utf-8').write(m)
dst = 'android/app/src/main/java/com/ruzaik/player/'
os.makedirs(dst, exist_ok=True)
shutil.copy('native/MainActivity.java', dst + 'MainActivity.java')
print('manifest + activity patched')

# ---------- VLC engine (plays MKV, AVI, FLV, HEVC, AC3, DTS ...) ----------
gp = 'android/app/build.gradle'
g = open(gp, encoding='utf-8').read()
if 'libvlc' not in g:
    g = g.replace('dependencies {', 'dependencies {\n    implementation "org.videolan.android:libvlc-all:3.6.0"', 1)
    g = g.replace('defaultConfig {', 'defaultConfig {\n        ndk { abiFilters "armeabi-v7a", "arm64-v8a" }', 1)
open(gp, 'w', encoding='utf-8').write(g)
print('vlc dependency added')

# ---------- use Google's mirror of Maven Central (avoids "429 Too Many Requests") ----------
init = """def MIRROR = "https://maven-central.storage-download.googleapis.com/maven2/"
def swap = { repos ->
  repos.configureEach { repo ->
    if (repo instanceof MavenArtifactRepository && repo.url.toString().startsWith("https://repo.maven.apache.org/maven2")) {
      repo.url = MIRROR
    }
  }
}
allprojects {
  swap(buildscript.repositories)
  swap(repositories)
}
"""
d = os.path.expanduser('~/.gradle/init.d')
os.makedirs(d, exist_ok=True)
open(os.path.join(d, 'mirror.gradle'), 'w').write(init)
print('maven mirror enabled')

# ---------- 2. app icon: orange play button on dark background ----------
def glyph(u, v):
    O = (249, 115, 22, 255); W = (255, 255, 255, 255)
    if (u - .5) ** 2 + (v - .5) ** 2 <= 0.27 ** 2:
        if 0.42 <= u <= 0.65 and abs(v - .5) <= 0.11 * (0.65 - u) / 0.23:
            return W
        return O
    return None

def legacy(u, v): return glyph(u, v) or (17, 24, 39, 255)
def rnd(u, v):
    if (u - .5) ** 2 + (v - .5) ** 2 > .25: return (0, 0, 0, 0)
    return legacy(u, v)
def fore(u, v): return glyph((u - .5) / .75 + .5, (v - .5) / .75 + .5) or (0, 0, 0, 0)

def write_png(path, size, fn):
    raw = bytearray()
    for y in range(size):
        raw.append(0)
        for x in range(size):
            raw += bytes(fn((x + .5) / size, (y + .5) / size))
    def ch(t, d):
        c = struct.pack('>I', len(d)) + t + d
        return c + struct.pack('>I', zlib.crc32(t + d) & 0xffffffff)
    open(path, 'wb').write(b'\x89PNG\r\n\x1a\n' + ch(b'IHDR', struct.pack('>IIBBBBB', size, size, 8, 6, 0, 0, 0)) + ch(b'IDAT', zlib.compress(bytes(raw), 9)) + ch(b'IEND', b''))

try:
    res = 'android/app/src/main/res/'
    for d, a, f in (('mdpi', 48, 108), ('hdpi', 72, 162), ('xhdpi', 96, 216), ('xxhdpi', 144, 324), ('xxxhdpi', 192, 432)):
        p = res + 'mipmap-' + d + '/'
        if os.path.isdir(p):
            write_png(p + 'ic_launcher.png', a, legacy)
            write_png(p + 'ic_launcher_round.png', a, rnd)
            write_png(p + 'ic_launcher_foreground.png', f, fore)
    os.makedirs(res + 'values', exist_ok=True)
    open(res + 'values/ic_launcher_background.xml', 'w').write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">#111827</color>\n</resources>\n')
    print('icons done')
except Exception as e:
    print('icon step skipped:', e)
