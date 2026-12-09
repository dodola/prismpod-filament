package com.prismpod.filament;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Saved documents are identified by the system's durable read grants. */
final class WorkshopLibrary {
    enum Kind { MODEL, MOTION, MUSIC }

    record Entry(String name, String asset, Uri document) {
        static Entry builtIn(String name, String asset) { return new Entry(name, asset, null); }
        static Entry saved(String name, Uri uri) { return new Entry(name, null, uri); }
    }

    private static final String TAG = "PrismFilament";
    private final Context context;
    private final SharedPreferences preferences;
    private final ContentResolver resolver;
    private final Map<Kind, List<Entry>> builtIns = new EnumMap<>(Kind.class);

    WorkshopLibrary(Context context, String raki, String miku) {
        this.context = context.getApplicationContext();
        preferences = context.getSharedPreferences("prism-workshop", Context.MODE_PRIVATE);
        resolver = context.getContentResolver();
        List<Entry> models = new ArrayList<>();
        models.add(Entry.builtIn("Raki Kazuki", raki));
        models.add(Entry.builtIn("初音未来 V3", miku));
        builtIns.put(Kind.MODEL, models);
    }

    List<Entry> entries(Kind kind) {
        List<Entry> entries = saved(kind);
        entries.addAll(builtIns.computeIfAbsent(kind, key ->
                key == Kind.MOTION ? associatedMotions() : new ArrayList<>()));
        return entries;
    }

    boolean remember(Kind kind, Uri uri, String title) {
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException eviction) {
            Log.w(TAG, "Could not retain document read grant");
            return false;
        }
        List<Entry> documents = saved(kind);
        documents.removeIf(entry -> uri.equals(entry.document));
        documents.add(0, Entry.saved(title, uri));
        write(kind, documents);
        return true;
    }

    void forget(Kind kind, Entry selected) {
        if (selected.document == null) return;
        List<Entry> documents = saved(kind);
        documents.removeIf(entry -> selected.document.equals(entry.document));
        write(kind, documents);
        for (Kind other : Kind.values()) {
            if (saved(other).stream().anyMatch(entry -> selected.document.equals(entry.document))) return;
        }
        try {
            resolver.releasePersistableUriPermission(selected.document, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException alreadyRevoked) {
            Log.d(TAG, "Document read grant already revoked");
        }
    }

    private List<Entry> saved(Kind kind) {
        List<Entry> entries = new ArrayList<>();
        try {
            JSONArray items = new JSONArray(preferences.getString(kind.name(), "[]"));
            for (int index = 0; index < items.length(); index++) {
                JSONObject item = items.getJSONObject(index);
                Uri uri = Uri.parse(item.getString("uri"));
                if ("content".equals(uri.getScheme())) entries.add(Entry.saved(item.getString("name"), uri));
            }
        } catch (JSONException invalid) {
            Log.w(TAG, "Could not read workshop " + kind + " records", invalid);
        }
        return entries;
    }

    private void write(Kind kind, List<Entry> entries) {
        JSONArray items = new JSONArray();
        for (Entry entry : entries) {
            JSONObject item = new JSONObject();
            try {
                item.put("uri", entry.document.toString());
                item.put("name", entry.name);
                items.put(item);
            } catch (JSONException invalid) {
                throw new IllegalStateException("Could not save workshop document", invalid);
            }
        }
        preferences.edit().putString(kind.name(), items.toString()).apply();
    }

    private List<Entry> associatedMotions() {
        List<Entry> motions = new ArrayList<>();
        readCatalog("animate-dance", motions);
        readCatalog("animate-idle", motions);
        readCatalog("animate-companion", motions);
        return motions;
    }

    private void readCatalog(String folder, List<Entry> output) {
        String path = "motions/" + folder + "/";
        try (BufferedReader file = new BufferedReader(new InputStreamReader(
                context.getAssets().open(path + "catalog.json"), StandardCharsets.UTF_8))) {
            StringBuilder json = new StringBuilder();
            for (String line; (line = file.readLine()) != null;) json.append(line);
            JSONArray clips = new JSONObject(json.toString()).getJSONArray("clips");
            for (int index = 0; index < clips.length(); index++) {
                JSONObject clip = clips.getJSONObject(index);
                String fileName = clip.getString("file");
                if (fileName.matches("[a-z0-9_]+\\.vrma")) {
                    output.add(Entry.builtIn(clip.getString("name"), path + fileName));
                }
            }
        } catch (IOException | JSONException error) {
            Log.w(TAG, "Could not read motion catalog " + folder, error);
        }
    }
}
