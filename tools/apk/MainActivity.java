package io.github.harisonbd.pocketdocs;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.WebView;
import androidx.activity.OnBackPressedCallback;
import androidx.core.content.FileProvider;
import com.getcapacitor.BridgeActivity;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

// v18: the Pocket Docs Android app (copied from Label Check v2.49). The page is the website (capacitor.config.json,
// server.url). This class adds "PDNative" for 2 things an Android WebView cannot do:
// 1. saveFile: "Export" puts the file in the phone's Downloads folder (a WebView cannot download files).
// 2. Files from "Open with Pocket Docs" and from other apps' Share menu: they are copied to the app's cache folder,
//    then the page takes them with takeIncoming / readChunk / dropIncoming (in pieces, so big PDFs do not need one
//    huge string). The page asks "Add <name>?" for shared files, as on the website.
// 3. v22: beginFile / writeChunk / endFile / dropFile: the page gives a file in pieces (a big backup does not need one
//    huge string); then it is saved to Downloads, or Android's Share menu opens with it ("Share").
// Plus the phone's Back key goes one step back in the page, as in Label Check.
public class MainActivity extends BridgeActivity {
    private static final long MAX_FILE = 100L * 1024 * 1024;   // same limit as the page (100 MB)
    private static final int MAX_CHUNK = 4 * 1024 * 1024;
    private final Object lock = new Object();
    private final List<JSONObject> pending = new ArrayList<>(); // waiting for the page
    private final Map<String, File> files = new HashMap<>();    // id -> copy in the cache folder
    private final Map<String, File> outgoing = new HashMap<>(); // id -> file that the page is writing
    private final Map<String, String> outNames = new HashMap<>();
    private int counter = 0;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getBridge().getWebView().addJavascriptInterface(new Native(), "PDNative");
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView web = getBridge() == null ? null : getBridge().getWebView();
                if (web != null && web.canGoBack()) {
                    web.goBack();
                    return;
                }
                setEnabled(false);                          // first screen: Android's normal Back (leave the app)
                getOnBackPressedDispatcher().onBackPressed();
                setEnabled(true);
            }
        });
        clearDir(new File(getCacheDir(), "incoming"));     // copies left from an earlier start
        clearDir(new File(getCacheDir(), "outgoing"));
        if (savedInstanceState == null) receive(getIntent());
        setIntent(new Intent());                            // do not take the same file again
    }

    // The app is already open and gets a new "Open with" or "Share" (launchMode singleTask, see manifest.py).
    @Override
    public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        receive(intent);
    }

    private static void clearDir(File dir) {
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
    }

    private void receive(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        final List<Uri> uris = new ArrayList<>();
        final String via;
        String text = null;
        String title = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            via = "open";
            if (intent.getData() != null) uris.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            via = "share";
            if (Intent.ACTION_SEND.equals(action)) {
                Uri one = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (one != null) uris.add(one);
            } else {
                ArrayList<Uri> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (many != null) for (Uri u : many) if (u != null) uris.add(u);
            }
            ClipData clip = intent.getClipData();
            if (uris.isEmpty() && clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            }
            if (uris.isEmpty()) {
                CharSequence t = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                CharSequence s = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT);
                if (t != null) text = t.toString();
                if (s != null) title = s.toString();
            }
        } else {
            return;
        }
        final String sharedText = text;
        final String sharedTitle = title;
        if (uris.isEmpty() && (sharedText == null || sharedText.trim().isEmpty())) return;
        // Copy in the background: a big file must not stop the screen.
        new Thread(() -> {
            List<JSONObject> got = new ArrayList<>();
            for (Uri u : uris) got.add(copyIn(u, via));
            if (sharedText != null && !sharedText.trim().isEmpty()) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("via", via);
                    o.put("text", sharedText);
                    o.put("title", sharedTitle == null ? "" : sharedTitle);
                    got.add(o);
                } catch (Exception ignored) {
                }
            }
            synchronized (lock) {
                pending.addAll(got);
            }
            // If the page is ready, it takes the files now; if not, it takes them when it starts.
            runOnUiThread(() -> {
                WebView web = getBridge() == null ? null : getBridge().getWebView();
                if (web != null) web.evaluateJavascript("window.pdIncoming && window.pdIncoming()", null);
            });
        }).start();
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) name = c.getString(0);
        } catch (Exception ignored) {
        }
        if (name == null || name.trim().isEmpty()) name = uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) name = "shared";
        name = name.replaceAll("[\\\\/:*?\"<>|\\u0000-\\u001f]+", "_").trim();
        return name.isEmpty() ? "shared" : name;
    }

    private JSONObject copyIn(Uri uri, String via) {
        JSONObject o = new JSONObject();
        File out = null;
        try {
            o.put("via", via);
            o.put("name", displayName(uri));
            String mime = getContentResolver().getType(uri);
            o.put("mime", mime == null ? "" : mime);
            File dir = new File(getCacheDir(), "incoming");
            if (!dir.exists() && !dir.mkdirs()) throw new Exception("no cache folder");
            String id;
            synchronized (lock) {
                id = "f" + (++counter) + "-" + System.currentTimeMillis();
            }
            out = new File(dir, id);
            long size = 0;
            boolean tooBig = false;
            try (InputStream in = getContentResolver().openInputStream(uri); OutputStream os = new FileOutputStream(out)) {
                if (in == null) throw new Exception("no data");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    size += n;
                    if (size > MAX_FILE) {
                        tooBig = true;
                        break;
                    }
                    os.write(buf, 0, n);
                }
            }
            if (tooBig) {
                out.delete();
                o.put("error", "tooBig");
                return o;
            }
            o.put("id", id);
            o.put("size", size);
            synchronized (lock) {
                files.put(id, out);
            }
        } catch (Exception e) {
            if (out != null) out.delete();
            try {
                o.remove("id");
                o.put("error", "unreadable");
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    private static String cleanName(String name) {
        String safe = (name == null ? "" : name).replaceAll("[\\\\/:*?\"<>|\\u0000-\\u001f]+", "_").trim();
        if (safe.isEmpty() || safe.equals(".") || safe.equals("..")) return "document";
        if (safe.length() <= 80) return safe;                // a very long name can not be a file name
        int dot = safe.lastIndexOf('.');
        String ext = dot > 0 && safe.length() - dot <= 6 ? safe.substring(dot) : "";
        return safe.substring(0, 80 - ext.length()).trim() + ext;
    }

    // The type comes from the file ending, so Android keeps the name as it is (no extra ".txt").
    private static String typeOf(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (type == null && ext.equals("md")) type = "text/markdown";
        return type == null ? "application/octet-stream" : type;
    }

    private File newOutgoing(String id) throws Exception {
        File dir = new File(getCacheDir(), "outgoing");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("no cache folder");
        return new File(dir, id);
    }

    // Opens Android's Share menu with this file. The copy in cache/share stays until the next share.
    private boolean shareFile(File from, String name) {
        try {
            File dir = new File(getCacheDir(), "share");
            if (!dir.exists() && !dir.mkdirs()) return false;
            clearDir(dir);
            File file = new File(dir, name);
            if (!from.renameTo(file)) return false;
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(typeOf(name));
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.setClipData(ClipData.newRawUri(name, uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, name);
            runOnUiThread(() -> startActivity(chooser));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // Saves to Downloads (Android 10 and newer, no permission needed). Older Android: the share menu.
    private boolean saveToDownloads(File from, String name) {
        if (Build.VERSION.SDK_INT < 29) return shareFile(from, name);
        ContentResolver r = getContentResolver();
        Uri uri = null;
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, typeOf(name));
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return false;
            try (InputStream in = new FileInputStream(from); OutputStream out = r.openOutputStream(uri)) {
                if (out == null) throw new Exception("no output");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            r.update(uri, v, null, null);
            return true;
        } catch (Exception e) {
            if (uri != null) r.delete(uri, null, null);
            return false;
        }
    }

    public class Native {
        // Files from "Open with" / "Share" as JSON: [{via, name, mime, id, size} or {via, error} or {via, text, title}].
        @JavascriptInterface
        public String takeIncoming() {
            synchronized (lock) {
                JSONArray a = new JSONArray();
                for (JSONObject o : pending) a.put(o);
                pending.clear();
                return a.toString();
            }
        }

        // One piece of an incoming file, as base64 ("" = end or error). Only ids made above are read.
        @JavascriptInterface
        public String readChunk(String id, double offset, double length) {
            File f;
            synchronized (lock) {
                f = files.get(id);
            }
            long at = (long) offset;
            int len = (int) Math.min(Math.max(length, 0), MAX_CHUNK);
            if (f == null || at < 0 || len <= 0) return "";
            try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
                long total = r.length();
                if (at >= total) return "";
                byte[] buf = new byte[(int) Math.min(len, total - at)];
                r.seek(at);
                r.readFully(buf);
                return Base64.encodeToString(buf, Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        // The page has the file (or the user said Cancel): remove the copy.
        @JavascriptInterface
        public void dropIncoming(String id) {
            File f;
            synchronized (lock) {
                f = files.remove(id);
            }
            if (f != null) f.delete();
        }

        // A file from the page, in pieces: beginFile gives an id ("" = error), writeChunk adds base64 data,
        // endFile saves it to Downloads (share = false) or opens the Share menu (share = true).
        @JavascriptInterface
        public String beginFile(String name) {
            try {
                synchronized (lock) {
                    String id = "o" + (++counter) + "-" + System.currentTimeMillis();
                    File f = newOutgoing(id);
                    if (!f.createNewFile()) return "";
                    outgoing.put(id, f);
                    outNames.put(id, cleanName(name));
                    return id;
                }
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean writeChunk(String id, String base64) {
            File f;
            synchronized (lock) {
                f = outgoing.get(id);
            }
            if (f == null) return false;
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(Base64.decode(base64, Base64.DEFAULT));
                return true;
            } catch (Exception e) {
                return false;                               // for example: the phone is full
            }
        }

        @JavascriptInterface
        public boolean endFile(String id, boolean share) {
            File f;
            String name;
            synchronized (lock) {
                f = outgoing.remove(id);
                name = outNames.remove(id);
            }
            if (f == null) return false;
            boolean ok = share ? shareFile(f, name) : saveToDownloads(f, name);
            f.delete();
            return ok;
        }

        @JavascriptInterface
        public void dropFile(String id) {
            File f;
            synchronized (lock) {
                f = outgoing.remove(id);
                outNames.remove(id);
            }
            if (f != null) f.delete();
        }

        // "Export" as one string: a page from before v22 (still in the phone's cache) uses this.
        @JavascriptInterface
        public boolean saveFile(String name, String mime, String base64) {
            String id = beginFile(name);
            if (id.isEmpty()) return false;
            if (!writeChunk(id, base64)) {
                dropFile(id);
                return false;
            }
            return endFile(id, false);
        }
    }
}
