package com.altvos;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.net.Uri;
import android.os.Build;
import androidx.exifinterface.media.ExifInterface;
import android.opengl.GLUtils;
import android.widget.Toast;
import java.io.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
import static android.opengl.GLES20.*;

final class Wallpapers {
    static final int PICK = 93;
    static final int PERMISSION = 94;
    private static final int MAX_FILES = 12;
    private final LauncherActivity host;
    private final SharedPreferences prefs;
    private final WallpaperFrame frameCache;
    private final ExecutorService worker = new ThreadPoolExecutor(
            0, 2, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private int generation = 1, revision, width, loadingToken;
    private boolean importing, advance, closed;
    private volatile boolean paused = true;
    private long retry, deferUntil;
    private Future<?> activeTask;
    private Wallhaven.Cancel activeCancel;
    private Bitmap ready, softReady;
    private final ArrayList<String> history = new ArrayList<>();
    private int historyPos = -1;
    private String requestUrl;
    private boolean requestLocal;
    private final File prefetchFile;
    private Future<?> prefetchTask;
    private Wallhaven.Cancel prefetchCancel;
    private String prefetchUrl;
    private int prefetchSource = -1, prefetchCategory = -1, prefetchWidth = -1;
    final java.util.concurrent.atomic.AtomicBoolean changed = new java.util.concurrent.atomic.AtomicBoolean();

    Wallpapers(LauncherActivity host) {
        this.host = host;
        frameCache = new WallpaperFrame(host.getCacheDir());
        prefs = host.getPreferences(Activity.MODE_PRIVATE);
        String saved = prefs.getString("history", "");
        if (!saved.isEmpty()) {
            for (String entry : saved.split("\n")) if (!entry.isEmpty()) history.add(entry);
        }
        historyPos = prefs.getInt("historyPos", history.isEmpty() ? -1 : history.size() - 1);
        if (historyPos < -1 || historyPos >= history.size()) historyPos = history.isEmpty() ? -1 : history.size() - 1;
        prefetchFile = new File(host.getCacheDir(), "wallhaven-prefetch");
        prefetchFile.delete();
    }

    boolean enabled() { return prefs.getBoolean("wall", false); }
    int source() { return WallpaperPolicy.resolveSource(prefs.getInt("source", -1), prefs.getBoolean("local", false)); }
    boolean local() { return source() == WallpaperPolicy.SOURCE_LOCAL; }
    int value(String key) { return prefs.getInt(key, 0); }

    private void saveHistory() {
        StringBuilder out = new StringBuilder();
        for (String entry : history) {
            if (out.length() > 0) out.append('\n');
            out.append(entry);
        }
        prefs.edit().putString("history", out.toString()).putInt("historyPos", historyPos).apply();
    }

    synchronized String historyLabel() {
        return history.isEmpty() ? "" : (historyPos + 1) + "/" + history.size();
    }

    private void cancelPrefetch() {
        if (prefetchCancel != null) {
            Wallhaven.Cancel c = prefetchCancel;
            prefetchCancel = null;
            c.cancel();
        }
        if (prefetchTask != null) {
            prefetchTask.cancel(true);
            prefetchTask = null;
        }
    }

    private synchronized void clearPrefetch() {
        cancelPrefetch();
        prefetchUrl = null;
        prefetchSource = -1;
        prefetchCategory = -1;
        prefetchWidth = -1;
        if (prefetchFile.exists()) prefetchFile.delete();
    }

    private void schedulePrefetch(int src, int category, int width) {
        if (closed || paused || !enabled() || src == WallpaperPolicy.SOURCE_LOCAL) return;
        synchronized (this) {
            if (prefetchUrl != null && prefetchFile.exists()
                    && prefetchSource == src && prefetchCategory == category && prefetchWidth == width) return;
            if (prefetchTask != null && !prefetchTask.isDone()
                    && prefetchSource == src && prefetchCategory == category && prefetchWidth == width) return;
        }
        cancelPrefetch();
        File part = new File(host.getCacheDir(), "wallhaven-prefetch-part");
        part.delete();
        final Wallhaven.Cancel cancel = new Wallhaven.Cancel();
        synchronized (this) {
            prefetchCancel = cancel;
            prefetchSource = src;
            prefetchCategory = category;
            prefetchWidth = width;
            prefetchUrl = null;
        }
        prefetchTask = worker.submit(() -> {
            try {
                String path = Wallhaven.fetch(part, src, category, width, prefs.getString("lastWall", ""), cancel);
                synchronized (this) {
                    if (closed || paused || cancel.cancelled || prefetchCancel != cancel || !enabled()
                            || source() != src || (WallpaperPolicy.supportsCategory(src)
                            && WallpaperPolicy.clampCategory(value("category")) != category)) {
                        part.delete();
                        return;
                    }
                    if (part.renameTo(prefetchFile)) prefetchUrl = path;
                    else part.delete();
                }
            } catch (Exception | OutOfMemoryError error) {
                part.delete();
            } finally {
                synchronized (this) {
                    if (prefetchCancel == cancel) prefetchCancel = null;
                }
            }
        });
    }

    private synchronized boolean stepHistory(int delta) {
        int target = historyPos + delta;
        if (target < 0 || target >= history.size()) return false;
        String[] f = history.get(target).split("\\|", 4);
        if (f.length < 3) return false;
        SharedPreferences.Editor edit = prefs.edit();
        try {
            if ("l".equals(f[0])) {
                edit.putInt("source", WallpaperPolicy.SOURCE_LOCAL).putBoolean("local", true)
                        .putInt("bank", Integer.parseInt(f[1])).putInt("index", Integer.parseInt(f[2]))
                        .putBoolean("wall", true);
                requestUrl = null;
                requestLocal = true;
            } else if ("w".equals(f[0]) && f.length >= 4) {
                int src = Integer.parseInt(f[1]), category = Integer.parseInt(f[2]);
                edit.putInt("source", src).putBoolean("local", false)
                        .putInt("category", category).putString("lastWall", f[3])
                        .putInt("cachedSource", src).putInt("cachedCategory", category).putBoolean("wall", true);
                requestUrl = f[3];
                requestLocal = false;
            } else return false;
        } catch (NumberFormatException bad) { return false; }
        edit.apply();
        historyPos = target;
        saveHistory();
        invalidate(false, 0);
        return true;
    }

    private void message(String text) {
        host.runOnUiThread(() -> {
            if (!host.isDestroyed()) Toast.makeText(host, text, Toast.LENGTH_SHORT).show();
        });
    }

    private void pick() {
        host.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try { host.startActivityForResult(intent, PICK); return; }
            catch (ActivityNotFoundException missing) {
                try { host.startActivityForResult(intent.setAction(Intent.ACTION_GET_CONTENT), PICK); return; }
                catch (ActivityNotFoundException ignored) { }
            }
            pickBuiltIn();
        });
    }

    private void pickBuiltIn() {
        String permission = Build.VERSION.SDK_INT >= 33
                ? android.Manifest.permission.READ_MEDIA_IMAGES
                : android.Manifest.permission.READ_EXTERNAL_STORAGE;
        if (host.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            host.requestPermissions(new String[]{permission}, PERMISSION);
            return;
        }
        showLocalPicker();
    }

    synchronized void permissionResult(boolean granted) {
        if (granted) host.runOnUiThread(this::showLocalPicker);
        else message(Language.t("wall.need_manager"));
    }

    private void showLocalPicker() {
        final ArrayList<File> files = new ArrayList<>();
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (String dir : new String[]{"/sdcard/Download", "/sdcard/Pictures", "/sdcard/DCIM/Camera",
                "/sdcard/Movies", "/storage/emulated/0/Download", "/storage/emulated/0/Pictures"}) {
            File[] list = new File(dir).listFiles();
            if (list == null) continue;
            for (File file : list) {
                if (!file.isFile() || file.length() == 0) continue;
                String name = file.getName().toLowerCase(java.util.Locale.US);
                if (!(name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png")
                        || name.endsWith(".webp") || name.endsWith(".bmp"))) continue;
                String canonical;
                try { canonical = file.getCanonicalPath(); }
                catch (IOException missing) { canonical = file.getAbsolutePath(); }
                if (!seen.add(canonical)) continue;
                files.add(file);
            }
        }
        Collections.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        if (files.isEmpty()) {
            message(Language.t("wall.pick_empty"));
            return;
        }
        if (files.size() > 40) files.subList(40, files.size()).clear();
        String[] labels = new String[files.size()];
        for (int i = 0; i < files.size(); i++) labels[i] = files.get(i).getName();
        new AlertDialog.Builder(host)
                .setTitle(Language.t("settings.pick"))
                .setItems(labels, (dialog, which) -> importFiles(files.get(which)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void importFiles(File file) {
        if (file == null) return;
        if (local() && value("count") >= MAX_FILES) {
            message(Language.t("wall.open_failed"));
            return;
        }
        if (local() && value("count") > 0) {
            appendFile(file);
            return;
        }
        ArrayList<Uri> uris = new ArrayList<>();
        uris.add(Uri.fromFile(file));
        importUris(uris);
    }

    private synchronized void appendFile(File file) {
        if (importing || closed) return;
        importing = true;
        int target = displayWidth();
        Uri uri = Uri.fromFile(file);
        worker.execute(() -> {
            int bank = value("bank"), count = value("count");
            boolean ok = false;
            try {
                Bitmap image = decode(uri, target);
                try (FileOutputStream out = new FileOutputStream(photo(bank, count))) {
                    if (image.compress(Bitmap.CompressFormat.JPEG, 90, out)) {
                        count++;
                        ok = true;
                    }
                } finally { image.recycle(); }
            } catch (Exception | OutOfMemoryError ignored) { }
            synchronized (this) {
                importing = false;
                if (closed) return;
                if (!ok) { message(Language.t("wall.open_failed")); return; }
                prefs.edit().putInt("count", count)
                        .putInt("source", WallpaperPolicy.SOURCE_LOCAL).putBoolean("local", true)
                        .putBoolean("wall", true).apply();
                changed.set(true);
            }
            message(Language.t("wall.added", 1));
        });
    }

    synchronized boolean apply(String key, int direction) {
        if (!key.equals("prev") && !key.equals("forward") && !(key.equals("next") && direction != 0)) {
            requestUrl = null;
            requestLocal = false;
        }
        if (key.equals("source") || key.equals("category") || key.equals("enabled")) clearPrefetch();
        int step = direction < 0 ? -1 : 1;
        SharedPreferences.Editor edit = prefs.edit();
        switch (key) {
            case "pick": pick(); return true;
            case "enabled": edit.putBoolean("wall", !enabled()); break;
            case "source":
                int current = source();
                int nextSource = Math.floorMod(current + step, WallpaperPolicy.SOURCE_COUNT);
                if (nextSource == WallpaperPolicy.SOURCE_LOCAL && value("count") == 0) {
                    nextSource = Math.floorMod(nextSource + step, WallpaperPolicy.SOURCE_COUNT);
                }
                edit.putInt("source", nextSource)
                        .putBoolean("local", nextSource == WallpaperPolicy.SOURCE_LOCAL)
                        .putBoolean("wall", true);
                break;
            case "category":
                edit.putInt(key, Math.floorMod(WallpaperPolicy.clampCategory(value(key)) + step, WallpaperPolicy.CATEGORIES.length))
                        .putBoolean("wall", true);
                break;
            case "interval":
                edit.putInt(key, Math.floorMod(value(key) + step, WallpaperPolicy.PERIODS.length))
                        .putLong("since", System.currentTimeMillis()).apply();
                return true;
            case "dim":
                edit.putInt(key, Math.floorMod(value(key) + step, 6)).apply();
                return true;
            case "next":
                if (direction < 0) return stepHistory(-1);
                if (direction > 0) return stepHistory(1);
                edit.putBoolean("wall", true);
                break;
            case "prev": return stepHistory(-1);
            case "forward": return stepHistory(1);
            default: return false;
        }
        edit.apply();
        boolean next = key.equals("next") || key.equals("category") || (key.equals("source") && !local());
        long delayMs = (key.equals("source") || key.equals("category")) ? 650L : 0L;
        invalidate(next, delayMs);
        return true;
    }

    private void invalidate(boolean next) {
        invalidate(next, 0L);
    }

    private void invalidate(boolean next, long delayMs) {
        cancelPrefetch();
        generation++;
        retry = 0;
        deferUntil = delayMs > 0 ? System.currentTimeMillis() + delayMs : 0;
        advance = next;
        revision = 0;
        loadingToken = 0;
        if (activeCancel != null) {
            Wallhaven.Cancel c = activeCancel;
            activeCancel = null;
            c.cancel();
        }
        if (activeTask != null) {
            activeTask.cancel(true);
            activeTask = null;
        }
        discard();
    }

    private void discard() {
        if (ready != null) ready.recycle();
        if (softReady != null && softReady != ready) softReady.recycle();
        ready = softReady = null;
    }

    private File photo(int bank, int i) {
        return new File(host.getFilesDir(), "wall-" + bank + "-" + i + ".jpg");
    }

    synchronized void result(Intent data) {
        if (importing || closed) return;
        ArrayList<Uri> files = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip == null) files.add(data.getData());
        else for (int i = 0; i < Math.min(MAX_FILES, clip.getItemCount()); i++)
            files.add(clip.getItemAt(i).getUri());
        importUris(files);
    }

    private synchronized void importUris(ArrayList<Uri> files) {
        if (importing || closed) return;
        importing = true;
        int target = displayWidth();
        worker.execute(() -> {
            int bank = 1 - value("bank"), count = 0;
            for (Uri uri : files) {
                if (Thread.currentThread().isInterrupted()) return;
                if (uri == null || !("content".equals(uri.getScheme()) || "file".equals(uri.getScheme()))) continue;
                try {
                    Bitmap image = decode(uri, target);
                    try (FileOutputStream out = new FileOutputStream(photo(bank, count))) {
                        if (image.compress(Bitmap.CompressFormat.JPEG, 90, out)) count++;
                    } finally { image.recycle(); }
                } catch (Exception | OutOfMemoryError ignored) { }
            }
            synchronized (this) {
                importing = false;
                if (closed) return;
                if (count == 0) { message(Language.t("wall.open_failed")); return; }
                prefs.edit().putLong("album", System.currentTimeMillis()).putInt("bank", bank).putInt("count", count).putInt("index", 0)
                        .putInt("source", WallpaperPolicy.SOURCE_LOCAL).putBoolean("local", true).putBoolean("wall", true)
                        .putLong("since", System.currentTimeMillis()).apply();
                invalidate(false);
                changed.set(true);
            }
            for (int i = 0; i < MAX_FILES; i++) photo(1 - bank, i).delete();
            message(Language.t("wall.added", count));
        });
    }

    private int displayWidth() {
        android.util.DisplayMetrics m = host.getResources().getDisplayMetrics();
        return WallpaperPolicy.width(m.widthPixels, m.heightPixels);
    }

    private InputStream open(Uri uri) throws IOException {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) return new FileInputStream(uri.getPath());
        return host.getContentResolver().openInputStream(uri);
    }

    private Bitmap decode(Uri uri, int w) throws IOException {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        try (InputStream in = open(uri)) {
            BitmapFactory.decodeStream(in, null, opts);
        }
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try {
            if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                orientation = new ExifInterface(uri.getPath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
            } else if ("content".equals(uri.getScheme())) {
                try (InputStream in = open(uri)) {
                    if (in != null) orientation = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
                }
            }
        } catch (IOException ignored) { }
        opts.inJustDecodeBounds = false;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        opts.inSampleSize = WallpaperPolicy.sample(opts.outWidth, opts.outHeight, w);
        Bitmap src;
        try (InputStream in = open(uri)) {
            src = BitmapFactory.decodeStream(in, null, opts);
        }
        if (src == null) throw new IOException();
        int h = w * 9 / 16;
        if (orientation <= 1 && src.getWidth() == w && src.getHeight() == h && src.getConfig() == Bitmap.Config.RGB_565)
            return src;
        try {
            Bitmap dst = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
            Canvas canvas = new Canvas(dst);
            boolean swap = orientation >= 5 && orientation <= 8;
            float scale = Math.max((float) w / (swap ? src.getHeight() : src.getWidth()),
                    (float) h / (swap ? src.getWidth() : src.getHeight()));
            canvas.translate(w / 2f, h / 2f);
            canvas.scale(scale, scale);
            switch (orientation) {
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: canvas.scale(-1, 1); break;
                case ExifInterface.ORIENTATION_ROTATE_180: canvas.rotate(180); break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL: canvas.scale(1, -1); break;
                case ExifInterface.ORIENTATION_TRANSPOSE: canvas.rotate(90); canvas.scale(1, -1); break;
                case ExifInterface.ORIENTATION_ROTATE_90: canvas.rotate(90); break;
                case ExifInterface.ORIENTATION_TRANSVERSE: canvas.rotate(90); canvas.scale(-1, 1); break;
                case ExifInterface.ORIENTATION_ROTATE_270: canvas.rotate(-90); break;
            }
            canvas.drawBitmap(src, -src.getWidth()/2f, -src.getHeight()/2f, new Paint(Paint.FILTER_BITMAP_FLAG));
            return dst;
        } finally { src.recycle(); }
    }

    private String frameKey(int src, int index, int category, String path) {
        return (src == WallpaperPolicy.SOURCE_LOCAL
                ? "photo:" + prefs.getLong("album", 0) + ":" + index
                : "web:" + src + ":" + category + ":" + path) + ":b2";
    }

    // Two-pass separable box blur on the 64x36 thumbnail (<0.1ms) produces silky
    // tvOS-style Gaussian bokeh for both the grid background and frosted Dock glass.
    static Bitmap smoothSoft(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int[] a = new int[w * h];
        int[] b = new int[w * h];
        src.getPixels(a, 0, w, 0, 0, w, h);
        final int r = 2;
        final int span = r * 2 + 1;
        for (int pass = 0; pass < 2; pass++) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    int sr = 0, sg = 0, sb = 0;
                    for (int d = -r; d <= r; d++) {
                        int sx = Math.max(0, Math.min(w - 1, x + d));
                        int c = a[row + sx];
                        sr += (c >> 16) & 0xFF;
                        sg += (c >> 8) & 0xFF;
                        sb += c & 0xFF;
                    }
                    b[row + x] = 0xFF000000 | ((sr / span) << 16) | ((sg / span) << 8) | (sb / span);
                }
            }
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int sr = 0, sg = 0, sb = 0;
                    for (int d = -r; d <= r; d++) {
                        int sy = Math.max(0, Math.min(h - 1, y + d));
                        int c = b[sy * w + x];
                        sr += (c >> 16) & 0xFF;
                        sg += (c >> 8) & 0xFF;
                        sb += c & 0xFF;
                    }
                    a[y * w + x] = 0xFF000000 | ((sr / span) << 16) | ((sg / span) << 8) | (sb / span);
                }
            }
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(a, 0, w, 0, 0, w, h);
        return out;
    }

    private void load(int token, int w, boolean next, boolean fallback, boolean basic, Wallhaven.Cancel cancel) {
        File cache = new File(host.getCacheDir(), "wallhaven-current");
        File temp = new File(host.getCacheDir(), "wallhaven-part-" + token);
        Bitmap image = null;
        boolean failed = false;
        int src = source();
        int category = WallpaperPolicy.clampCategory(value("category")), index = value("index");
        boolean own = src == WallpaperPolicy.SOURCE_LOCAL;
        String path = null;
        String exactUrl;
        boolean exactLocal;
        boolean prefetchHit = false;
        String prefetchHitUrl = null;
        synchronized (this) {
            exactUrl = requestUrl;
            exactLocal = requestLocal;
            if (next && src != WallpaperPolicy.SOURCE_LOCAL && prefetchUrl != null
                    && prefetchFile.exists() && prefetchSource == src && prefetchCategory == category
                    && prefetchWidth == w && !prefetchUrl.equals(prefs.getString("lastWall", ""))
                    && prefetchFile.renameTo(temp)) {
                prefetchHit = true;
                prefetchHitUrl = prefetchUrl;
                prefetchUrl = null;
                prefetchSource = -1;
                prefetchCategory = -1;
                prefetchWidth = -1;
            }
        }
        try {
            if (own) {
                index = (index + (next ? 1 : 0)) % value("count");
                image = decode(Uri.fromFile(photo(value("bank"), index)), w);
            } else if (prefetchHit) {
                path = prefetchHitUrl;
                image = decode(Uri.fromFile(temp), w);
            } else if (exactUrl != null) {
                Wallhaven.fetchExact(temp, exactUrl, cancel);
                path = exactUrl;
                image = decode(Uri.fromFile(temp), w);
            } else if (!next && cache.exists() && src == prefs.getInt("cachedSource", WallpaperPolicy.SOURCE_WALLHAVEN)
                    && (!WallpaperPolicy.supportsCategory(src) || category == value("cachedCategory"))) {
                image = decode(Uri.fromFile(cache), w);
            } else {
                path = Wallhaven.fetch(temp, src, category, w, prefs.getString("lastWall", ""), cancel);
                image = decode(Uri.fromFile(temp), w);
            }
        } catch (Exception | OutOfMemoryError error) {
            if (!cancel.cancelled && !Thread.currentThread().isInterrupted()) {
                android.util.Log.w("altvOS", "Wallpaper load failed", error);
            }
            failed = true;
            if (!own && fallback && !cancel.cancelled && cache.exists()) {
                try { image = decode(Uri.fromFile(cache), w); }
                catch (Exception | OutOfMemoryError ignored) { cache.delete(); }
            }
        }
        // GLES 2 borrows the opaque 565 texture directly. Only the GLES 3
        // glass shader needs a second, reduced image.
        Bitmap blur = basic ? null : image;
        if (blur != null && !cancel.cancelled) {
            try {
                for (int size = 512; size >= 64; size /= 2) {
                    Bitmap smaller = Bitmap.createScaledBitmap(blur, size, size * 9 / 16, true);
                    if (blur != image && blur != smaller) blur.recycle();
                    blur = smaller;
                }
                Bitmap silky = smoothSoft(blur);
                if (blur != image) blur.recycle();
                blur = silky;
            } catch (OutOfMemoryError error) {
                if (blur != null && blur != image) blur.recycle();
                image.recycle();
                image = blur = null;
                failed = true;
            }
        }
        File prepared = null;
        if (!failed && !paused && !cancel.cancelled) {
            String key = frameKey(src, index, category, path != null ? path : prefs.getString("lastWall", ""));
            prepared = frameCache.prepare(image, blur, key);
        }
        boolean loaded = false;
        synchronized (this) {
            if (loadingToken == token) loadingToken = 0;
            if (activeCancel == cancel) activeCancel = null;
            if (closed || token != generation || paused || cancel.cancelled) {
                if (prepared != null) prepared.delete();
                if (blur != null && blur != image) blur.recycle();
                if (image != null) image.recycle();
            } else {
                if (failed) {
                    retry = System.currentTimeMillis() + 30000;
                    advance = true;
                    requestUrl = null;
                    requestLocal = false;
                    if (!own) message(Language.t("wall.load_failed"));
                } else {
                    SharedPreferences.Editor edit = prefs.edit();
                    if (own) edit.putInt("index", index);
                    else if (path != null && temp.renameTo(cache))
                        edit.putString("lastWall", path).putInt("cachedSource", src).putInt("cachedCategory", category);
                    else if (path != null) edit.putString("lastWall", path).remove("cachedSource").remove("cachedCategory");
                    frameCache.publish(prepared);
                    if (next || path != null) edit.putLong("since", System.currentTimeMillis());
                    edit.apply();
                    advance = false;
                    retry = 0;
                    boolean exact = exactUrl != null || exactLocal;
                    if (exact) {
                        requestUrl = null;
                        requestLocal = false;
                    } else {
                        String shown = own
                                ? "l|" + value("bank") + "|" + index
                                : "w|" + src + "|" + category + "|" + prefs.getString("lastWall", "");
                        if (historyPos >= 0 && historyPos < history.size() && history.get(historyPos).equals(shown)) {
                            // already at this entry
                        } else {
                            if (historyPos < history.size() - 1) history.subList(Math.max(0, historyPos + 1), history.size()).clear();
                            if (!history.isEmpty() && historyPos >= history.size()) historyPos = history.size() - 1;
                            history.add(shown);
                            if (history.size() > 60) history.remove(0);
                            historyPos = history.size() - 1;
                        }
                        saveHistory();
                    }
                    changed.set(true);
                    loaded = true;
                }
                ready = image;
                softReady = blur;
            }
        }
        temp.delete();
        if (loaded) schedulePrefetch(src, category, w);
    }

    private boolean due(long now) {
        return (!local() || value("count") > 1)
                && WallpaperPolicy.due(value("interval"), now - prefs.getLong("since", 0));
    }

    synchronized boolean needsFrame() {
        long now = System.currentTimeMillis();
        return enabled() && !paused && loadingToken != generation
                && (ready != null || now >= retry && now >= deferUntil && (advance || due(now)));
    }

    // Only the renderer touches GL. The worker publishes at most one decoded frame.
    synchronized int frame(int current, int w, int h, int art, int soft) {
        if (closed || paused || !enabled()) return 0;
        int target = WallpaperPolicy.width(w, h);
        if (width != target) {
            width = target;
            invalidate(advance);
        }
        if (ready != null) {
            int[] binding = new int[1];
            glGetIntegerv(GL_TEXTURE_BINDING_2D, binding, 0);
            try {
                glBindTexture(GL_TEXTURE_2D, art);
                GLUtils.texImage2D(GL_TEXTURE_2D, 0, ready, 0);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                if (soft != 0) {
                    glBindTexture(GL_TEXTURE_2D, soft);
                    GLUtils.texImage2D(GL_TEXTURE_2D, 0, softReady, 0);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                }
                revision = ++generation;
                return revision;
            } finally {
                glBindTexture(GL_TEXTURE_2D, binding[0]);
                discard();
            }
        }
        // The previous frame stays visible while a due rotation loads. Never
        // invalidate an in-flight worker by advancing its generation here.
        long now = System.currentTimeMillis();
        if (current < 0 && !advance && !due(now) && frameCache.restore(frameKey(source(), value("index"),
                WallpaperPolicy.clampCategory(value("category")), prefs.getString("lastWall", "")), target, art, soft)) {
            requestUrl = null;
            requestLocal = false;
            if (revision <= 0) revision = generation;
            return revision;
        }
        if (loadingToken == generation) return -1;
        if (now < deferUntil) return -1;
        if (now < retry && (current > 0 || !new File(host.getCacheDir(), "wallhaven-current").exists() || local())) return 0;
        boolean next = now >= retry && (advance || due(now));
        if (current == revision && !next) return current;
        int token = generation;
        loadingToken = token;
        Wallhaven.Cancel cancel = new Wallhaven.Cancel();
        activeCancel = cancel;
        activeTask = worker.submit(() -> load(token, target, next, current < 0, soft == 0, cancel));
        return -1;
    }

    synchronized void pause(boolean value) {
        paused = value;
        if (value) {
            cancelPrefetch();
            generation++;
            loadingToken = 0;
            if (activeCancel != null) {
                activeCancel.cancel();
                activeCancel = null;
            }
            if (activeTask != null) {
                activeTask.cancel(true);
                activeTask = null;
            }
            discard();
            frameCache.trimBuffer();
        }
    }

    synchronized void close() {
        closed = true;
        clearPrefetch();
        invalidate(false);
        worker.shutdownNow();
    }
}
