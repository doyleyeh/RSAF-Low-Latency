// SPDX-License-Identifier: MIT
package dev.yeh.rsaf.probe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContentResolver;
import android.database.Cursor;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

public class ReadProbe extends Instrumentation {
    private Bundle arguments;
    private ContentResolver resolver;
    private Uri tree;
    private String directoryId;
    private final TreeMap<String, Uri> images = new TreeMap<>();
    private Uri manifest, archive;
    private String stage = "open tree";
    private final byte[] buffer = new byte[65536];

    @Override public void onCreate(Bundle args) { super.onCreate(args); arguments = args; start(); }

    private void list() throws Exception {
        images.clear();
        manifest = archive = null;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directoryId);
        try (Cursor cursor = resolver.query(children, new String[]{Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (cursor == null) throw new IllegalStateException("listing unavailable");
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                if (name.matches("[0-9]{8}\\.png")) images.put(name, uri);
                else if (name.equals("rsaf-fixture.json")) manifest = uri;
                else if (name.equals("seek-test.zip")) archive = uri;
            }
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder();
        for (byte b : bytes) value.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
        return value.toString();
    }

    private JSONObject measure(String name, Uri uri, JSONObject expected) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        long begin = System.nanoTime(), size = 0, first;
        try (InputStream stream = resolver.openInputStream(uri)) {
            int one = stream.read();
            if (one < 0) throw new IllegalStateException("empty image");
            first = System.nanoTime() - begin;
            sha.update((byte) one);
            size++;
            int count;
            while ((count = stream.read(buffer)) != -1) { sha.update(buffer, 0, count); size += count; }
        }
        long elapsed = System.nanoTime() - begin;
        if (size != expected.getLong("bytes") || !hex(sha.digest()).equals(expected.getString("sha256")))
            throw new IllegalStateException("fixture checksum mismatch: " + name);
        return new JSONObject().put("page", name).put("first_ns", first).put("read_ns", elapsed);
    }

    private void checkMapping(Map.Entry<String, Uri> entry, JSONObject expected) throws Exception {
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(entry.getValue(), "r");
             FileInputStream file = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            int size = file.available();
            if (size != expected.getJSONObject(entry.getKey()).getLong("bytes")) throw new IllegalStateException("incorrect descriptor length");
            ByteBuffer mapped = file.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, size);
            android.graphics.Bitmap decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(mapped));
            if (decoded.getWidth() != 512 || decoded.getHeight() <= 0) throw new IllegalStateException("decode dimensions");
            decoded.recycle();
        }
    }

    private void uploadFixture(Bundle result) throws Exception {
        stage = "check upload fixture";
        list();
        if (manifest == null || images.isEmpty()) throw new IllegalStateException("select a seeded test directory");
        byte[] payload = new byte[1024 * 1024];
        new java.util.Random(44831).nextBytes(payload);
        String name = "rsaf-upload-" + UUID.randomUUID() + ".bin";
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, directoryId);
        stage = "write and sync";
        long begin = System.nanoTime();
        Uri created = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name);
        if (created == null) throw new IllegalStateException("create failed");
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(created, "wt");
             FileOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
            out.write(payload);
            out.getFD().sync();
        }
        result.putString("local_ms", Long.toString((System.nanoTime() - begin) / 1000000));
        stage = "immediate readback";
        MessageDigest digest = MessageDigest.getInstance("MD5");
        try (InputStream in = resolver.openInputStream(created)) {
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
        }
        String md5 = hex(digest.digest());
        if (!md5.equals(hex(MessageDigest.getInstance("MD5").digest(payload)))) throw new IllegalStateException("readback mismatch");
        result.putString("name", name);
        result.putString("md5", md5);
        result.putString("result", "PASS");
    }

    private void seedCorpus(Context context, Bundle result) throws Exception {
        String id = arguments.getString("fixture", "");
        if (!id.matches("fixture-[a-f0-9]{32}")) throw new IllegalArgumentException("invalid staging ID");
        File source = new File(context.getFilesDir(), id);
        File manifestFile = new File(source, "rsaf-fixture.json");
        JSONObject data;
        try (java.util.Scanner scan = new java.util.Scanner(manifestFile, "UTF-8")) {
            data = new JSONObject(scan.useDelimiter("\\A").next());
        }
        JSONObject pages = data.getJSONObject("images");
        int count = pages.length();
        if (count != 100 && count != 500 && count != 1000) throw new IllegalArgumentException("unexpected corpus size");
        String name = "RSAF-bench-" + count + "-" + id.substring(8, 20);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, directoryId);
        Uri child = DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, name);
        if (child == null) throw new IllegalStateException("cannot create isolated test directory");
        for (int n = 1; n <= count; n++) {
            String page = String.format(java.util.Locale.ROOT, "%08d.png", n);
            seedFile(new File(source, page), child, "image/png", pages.getJSONObject(page));
        }
        seedFile(new File(source, "seek-test.zip"), child, "application/zip", data.getJSONObject("archive"));
        seedFile(manifestFile, child, "application/json", null);
        if (!context.getSharedPreferences("probe", 0).edit()
                .putString("directoryId", DocumentsContract.getDocumentId(child)).commit()) {
            throw new IllegalStateException("could not remember test subfolder");
        }
        result.putString("folder", name);
        result.putString("result", "PASS");
    }

    private void seedFile(File source, Uri directory, String mime, JSONObject expected) throws Exception {
        Uri target = DocumentsContract.createDocument(resolver, directory, mime, source.getName());
        if (target == null) throw new IllegalStateException("cannot create fixture file");
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        long size = 0;
        try (InputStream input = new FileInputStream(source);
             ParcelFileDescriptor fd = resolver.openFileDescriptor(target, "wt");
             FileOutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
            int n;
            while ((n = input.read(buffer)) != -1) {
                output.write(buffer, 0, n);
                hash.update(buffer, 0, n);
                size += n;
            }
            if (expected != null && (size != expected.getLong("bytes") || !hex(hash.digest()).equals(expected.getString("sha256"))))
                throw new IllegalStateException("staged fixture checksum mismatch");
            output.getFD().sync();
        }
    }

    @Override public void onStart() {
        Bundle out = new Bundle();
        Context context = getTargetContext();
        try {
            resolver = context.getContentResolver();
            String saved = context.getSharedPreferences("probe", 0).getString("tree", null);
            if (saved == null) throw new IllegalStateException("Select the fixture folder in RSAF benchmark first");
            tree = Uri.parse(saved);
            directoryId = context.getSharedPreferences("probe", 0).getString("directoryId", DocumentsContract.getTreeDocumentId(tree));
            if ("seed".equals(arguments.getString("operation"))) {
                stage = "seed synthetic directory";
                seedCorpus(context, out);
                finish(Activity.RESULT_OK, out);
                return;
            }
            if ("upload".equals(arguments.getString("operation"))) {
                uploadFixture(out);
                finish(Activity.RESULT_OK, out);
                return;
            }
            int repeats = Integer.parseInt(arguments.getString("passes", "2"));
            if (repeats < 1 || repeats > 10) throw new IllegalArgumentException("passes must be 1 through 10");
            JSONArray listings = new JSONArray(), passes = new JSONArray();
            stage = "list images";
            for (int i = 0; i < 5; i++) {
                long start = System.nanoTime();
                list();
                listings.put(System.nanoTime() - start);
            }
            if (manifest == null || archive == null) throw new IllegalStateException("Select a generated fixture folder");
            stage = "read manifest";
            JSONObject expected;
            String manifestHash;
            try (java.util.Scanner in = new java.util.Scanner(resolver.openInputStream(manifest), "UTF-8")) {
                String text = in.useDelimiter("\\A").next();
                manifestHash = hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
                expected = new JSONObject(text).getJSONObject("images");
            }
            if (images.size() != expected.length() || images.isEmpty()) throw new IllegalStateException("incomplete listing");
            stage = "hash images";
            for (int pass = 0; pass < repeats; pass++) {
                JSONArray records = new JSONArray();
                for (Map.Entry<String, Uri> entry : images.entrySet())
                    records.put(measure(entry.getKey(), entry.getValue(), expected.getJSONObject(entry.getKey())));
                passes.put(records);
            }
            stage = "map and decode";
            checkMapping(images.firstEntry(), expected);
            checkMapping(images.lastEntry(), expected);
            stage = "seek archive";
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(archive, "r");
                 FileInputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                FileChannel channel = stream.getChannel();
                channel.position(channel.size() - 22);
                byte[] end = new byte[4];
                new java.io.DataInputStream(stream).readFully(end);
                if (!Arrays.equals(end, new byte[]{80, 75, 5, 6})) throw new IllegalStateException("archive seek");
            }
            JSONObject report = new JSONObject().put("schema", 1).put("authority", tree.getAuthority())
                .put("android_api", android.os.Build.VERSION.SDK_INT).put("device_model", android.os.Build.MODEL)
                .put("fixture_manifest_sha256", manifestHash).put("images", images.size())
                .put("list_ns", listings).put("passes", passes).put("map_decode", true).put("zip_seek", true);
            try (FileOutputStream file = context.openFileOutput("result.json", Context.MODE_PRIVATE)) {
                file.write(report.toString().getBytes(StandardCharsets.UTF_8)); file.getFD().sync();
            }
            out.putString("result", "PASS");
            finish(Activity.RESULT_OK, out);
        } catch (Exception failure) {
            String detail = failure.getClass() == IllegalStateException.class ? failure.getMessage() : "";
            out.putString("result", "FAIL " + stage + " / " + failure.getClass().getSimpleName() + " / " + detail);
            finish(Activity.RESULT_CANCELED, out);
        }
    }
}
