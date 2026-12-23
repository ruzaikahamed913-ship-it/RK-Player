import os, shutil, zlib, struct

# ---------- 1. manifest: "Open with" + permission to list documents ----------
mp = 'android/app/src/main/AndroidManifest.xml'
m = open(mp, encoding='utf-8').read()
flt = '''        <intent-filter>
            <action android:name="android.intent.action.VIEW" />
            <category android:name="android.intent.category.DEFAULT" />
            <category android:name="android.intent.category.BROWSABLE" />
            <data android:scheme="content" />
            <data android:scheme="file" />
            <data android:mimeType="application/pdf" />
            <data android:mimeType="application/vnd.openxmlformats-officedocument.wordprocessingml.document" />
            <data android:mimeType="text/plain" />
        </intent-filter>
'''
if 'application/pdf' not in m:
    i = m.index('</activity>')
    m = m[:i] + flt + '    ' + m[i:]
if 'MANAGE_EXTERNAL_STORAGE' not in m:
    perms = '''    <uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" />
    <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" />
'''
    j = m.rindex('</manifest>')
    m = m[:j] + perms + m[j:]

# ---------- FileProvider (for the Share button) ----------
if 'fileprovider' not in m:
    prov = '''        <provider
            android:name="androidx.core.content.FileProvider"
            android:authorities="${applicationId}.fileprovider"
            android:exported="false"
            android:grantUriPermissions="true">
            <meta-data
                android:name="android.support.FILE_PROVIDER_PATHS"
                android:resource="@xml/file_paths" />
        </provider>
'''
    k = m.index('</application>')
    m = m[:k] + prov + m[k:]
open(mp, 'w', encoding='utf-8').write(m)

xdir = 'android/app/src/main/res/xml'
os.makedirs(xdir, exist_ok=True)
with open(xdir + '/file_paths.xml', 'w', encoding='utf-8') as f:
    f.write('<?xml version="1.0" encoding="utf-8"?>\n<paths>\n    <cache-path name="share" path="share/" />\n</paths>\n')

dst = 'android/app/src/main/java/com/ruzaik/reader/'
os.makedirs(dst, exist_ok=True)
shutil.copy('native/MainActivity.java', dst + 'MainActivity.java')
print('manifest + activity + fileprovider patched')

# ---------- Google mirror of Maven Central (avoids "429 Too Many Requests") ----------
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

# ---------- 2. App icon (blue square, white page) ----------
def glyph(u, v):
    W = (255, 255, 255, 255); B = (42, 109, 244, 255); G = (205, 215, 235, 255)
    if 0.30 <= u <= 0.70 and 0.20 <= v <= 0.80:
        if u > 0.58 and v < 0.32:
            return None if (u - 0.58) > (v - 0.20) else G
        for ly in (0.45, 0.55, 0.65):
            if abs(v - ly) < 0.012 and 0.36 <= u <= 0.64:
                return B
        return W
    return None

def legacy(u, v):
    return glyph(u, v) or (42, 109, 244, 255)

def rnd(u, v):
    if (u - .5) ** 2 + (v - .5) ** 2 > .25:
        return (0, 0, 0, 0)
    return legacy(u, v)

def fore(u, v):
    return glyph((u - .5) / .75 + .5, (v - .5) / .75 + .5) or (0, 0, 0, 0)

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
    open(res + 'values/ic_launcher_background.xml', 'w').write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">#2A6DF4</color>\n</resources>\n')
    print('icons done')
except Exception as e:
    print('icon step skipped:', e)
