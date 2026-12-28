package com.jaewon.foldersync.drive;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal Google Drive v3 REST client over HttpURLConnection.
 * Works in the drive.file scope: every query only ever sees files
 * this app created, so cross-checks here are authoritative for dedup.
 */
public final class DriveClient {

    private final String accessToken;

    public DriveClient(String accessToken) {
        this.accessToken = accessToken;
    }

    /** HTTP 401: the access token is no longer accepted (expired/revoked). */
    public static class AuthExpiredException extends IOException {
        public AuthExpiredException(String message) {
            super(message);
        }
    }

    /**
     * v1.4: HTTP 403 whose reason is auth-related (insufficient
     * permissions / scopes, authError, invalid credentials, ...).
     * Subclasses AuthExpiredException so every existing catch block
     * already drops the cached token and re-authorizes next tick —
     * in v1.3 a bare 403 fell through as a generic "동기화 오류: null"
     * and the dead token was retried forever.
     */
    public static final class AuthForbiddenException extends AuthExpiredException {
        public AuthForbiddenException(String message) {
            super(message);
        }
    }

    /** Auth-related 403 reasons reported by the Drive API. */
    private static final String[] AUTH_403_MARKERS = {
            "insufficientPermissions",
            "insufficientFilePermissions",
            "insufficientAuthenticationScopes",
            "authError",
            "invalidCredentials",
            "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
            "insufficient authentication scopes",
            "Insufficient Permission",
    };

    static boolean isAuthRelated403(String body) {
        if (body == null) return false;
        for (String marker : AUTH_403_MARKERS) {
            if (body.contains(marker)) return true;
        }
        return false;
    }

    /** Throws the right auth exception for 401 / auth-related 403. */
    private static void throwIfAuthError(int code, String where, String body)
            throws IOException {
        if (code == 401) {
            throw new AuthExpiredException(where + " HTTP 401: " + body);
        }
        if (code == 403 && isAuthRelated403(body)) {
            throw new AuthForbiddenException(where + " HTTP 403 (auth): " + body);
        }
    }

    public static final class DriveFile {
        public final String id;
        public final String name;
        public final String md5;
        public final long size;
        /** v2.0: Drive createdTime (epoch ms), -1 when not requested. */
        public final long createdTimeMs;
        /** v2.2.16: Drive trashed flag, false when not requested. */
        public final boolean trashed;

        DriveFile(String id, String name, String md5, long size) {
            this(id, name, md5, size, -1L, false);
        }

        DriveFile(String id, String name, String md5, long size, long createdTimeMs) {
            this(id, name, md5, size, createdTimeMs, false);
        }

        DriveFile(String id, String name, String md5, long size,
                  long createdTimeMs, boolean trashed) {
            this.id = id;
            this.name = name;
            this.md5 = md5;
            this.size = size;
            this.createdTimeMs = createdTimeMs;
            this.trashed = trashed;
        }
    }

    private static long parseCreatedTime(JSONObject f) {
        String raw = f.optString("createdTime", null);
        if (raw == null) return -1L;
        try {
            return java.time.Instant.parse(raw).toEpochMilli();
        } catch (Exception e) {
            return -1L;
        }
    }

    // ---------- folders ----------

    /** Find an app-owned folder by name, or null. */
    public String findFolder(String name) throws Exception {
        String q = "mimeType='application/vnd.google-apps.folder'"
                + " and trashed=false and name='" + escapeQ(name) + "'";
        JSONObject res = listFiles(q, "files(id,name)");
        JSONArray files = res.optJSONArray("files");
        if (files != null && files.length() > 0) {
            return files.getJSONObject(0).getString("id");
        }
        return null;
    }

    /**
     * v2.2: EVERY app-owned folder with this exact name. Two devices
     * that each ran find-or-create before the other's folder appeared
     * in a listing end up with distinct same-named folders; callers
     * keeping shared state inside (receipt tags) must read across
     * all of them, not just the first match findFolder returns.
     */
    public List<DriveFile> listFoldersByName(String name) throws Exception {
        String q = "mimeType='application/vnd.google-apps.folder'"
                + " and trashed=false and name='" + escapeQ(name) + "'";
        JSONObject res = listFiles(q, "files(id,name)");
        List<DriveFile> out = new ArrayList<>();
        JSONArray files = res.optJSONArray("files");
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.getJSONObject(i);
                out.add(new DriveFile(
                        f.getString("id"),
                        f.optString("name"),
                        null, -1));
            }
        }
        return out;
    }

    public String createFolder(String name) throws Exception {
        return createFolder(name, null);
    }

    /**
     * v2.3.1: create an app-owned folder at Drive root (parentId == null/empty)
     * or inside an app-owned parent folder.
     */
    public String createFolder(String name, String parentId) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("name", name);
        meta.put("mimeType", "application/vnd.google-apps.folder");
        if (parentId != null && !parentId.isEmpty()) {
            JSONArray parents = new JSONArray();
            parents.put(parentId);
            meta.put("parents", parents);
        }
        JSONObject res = jsonRequest("POST",
                "https://www.googleapis.com/drive/v3/files",
                meta.toString());
        return res.getString("id");
    }

    /** Find-or-create the destination folder; returns its Drive id. */
    public String ensureFolder(String name) throws Exception {
        String id = findFolder(name);
        if (id == null) id = createFolder(name);
        return id;
    }

    /**
     * v2.0.1: every folder this app can see (drive.file scope — the
     * folders it created), for the 보내기/받기 folder pickers.
     */
    public List<DriveFile> listFolders() throws Exception {
        String q = "mimeType='application/vnd.google-apps.folder'"
                + " and trashed=false";
        JSONObject res = listFiles(q, "files(id,name)");
        List<DriveFile> out = new ArrayList<>();
        JSONArray files = res.optJSONArray("files");
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.getJSONObject(i);
                out.add(new DriveFile(
                        f.getString("id"),
                        f.optString("name"),
                        null, -1));
            }
        }
        return out;
    }

    // ---------- files ----------

    /** All non-trashed files with this exact name inside the folder. */
    public List<DriveFile> listByName(String folderId, String name) throws Exception {
        String q = "trashed=false and '" + folderId + "' in parents"
                + " and name='" + escapeQ(name) + "'";
        JSONObject res = listFiles(q, "files(id,name,md5Checksum,size)");
        List<DriveFile> out = new ArrayList<>();
        JSONArray files = res.optJSONArray("files");
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.getJSONObject(i);
                out.add(new DriveFile(
                        f.getString("id"),
                        f.optString("name"),
                        f.optString("md5Checksum", null),
                        f.optLong("size", -1)));
            }
        }
        return out;
    }

    /**
     * v2.0 (받기): all non-folder files directly inside a folder,
     * oldest first, with createdTime for the retention rule.
     */
    public List<DriveFile> listChildren(String folderId) throws Exception {
        String q = "trashed=false and '" + folderId + "' in parents"
                + " and mimeType!='application/vnd.google-apps.folder'";
        String url = "https://www.googleapis.com/drive/v3/files?q="
                + URLEncoder.encode(q, "UTF-8")
                + "&fields=" + URLEncoder.encode(
                        "files(id,name,md5Checksum,size,createdTime)", "UTF-8")
                + "&orderBy=createdTime&pageSize=100&spaces=drive";
        HttpURLConnection c = open("GET", url);
        int code = c.getResponseCode();
        String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        throwIfAuthError(code, "listChildren", body);
        if (code >= 400) throw new IOException("listChildren HTTP " + code + ": " + body);
        JSONObject res = new JSONObject(body);
        List<DriveFile> out = new ArrayList<>();
        JSONArray files = res.optJSONArray("files");
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.getJSONObject(i);
                out.add(new DriveFile(
                        f.getString("id"),
                        f.optString("name"),
                        f.optString("md5Checksum", null),
                        f.optLong("size", -1),
                        parseCreatedTime(f)));
            }
        }
        return out;
    }

    /** v2.0 (받기): stream a file's bytes to out; returns the byte count. */
    public long downloadTo(String fileId, OutputStream out) throws Exception {
        HttpURLConnection c = open("GET",
                "https://www.googleapis.com/drive/v3/files/" + fileId + "?alt=media");
        int code = c.getResponseCode();
        if (code >= 400) {
            String body = readAll(c.getErrorStream());
            throwIfAuthError(code, "download", body);
            throw new IOException("download HTTP " + code + ": " + body);
        }
        long total = 0;
        try (InputStream in = c.getInputStream()) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                total += n;
            }
        }
        out.flush();
        return total;
    }

    /** v2.0: delete a file. A 404 counts as already gone. */
    public void deleteFile(String fileId) throws Exception {
        HttpURLConnection c = open("DELETE",
                "https://www.googleapis.com/drive/v3/files/" + fileId);
        int code = c.getResponseCode();
        if (code == 404 || code == 204 || code == 200) return;
        String body = readAll(c.getErrorStream());
        throwIfAuthError(code, "delete", body);
        throw new IOException("delete HTTP " + code + ": " + body);
    }

    /** Metadata for one file, or null when it no longer exists (404). */
    public DriveFile getFile(String fileId) throws Exception {
        HttpURLConnection c = open("GET",
                "https://www.googleapis.com/drive/v3/files/" + fileId
                        + "?fields=id,name,md5Checksum,size,trashed");
        int code = c.getResponseCode();
        if (code == 404) return null;
        String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        throwIfAuthError(code, "getFile", body);
        if (code >= 400) throw new IOException("getFile HTTP " + code + ": " + body);
        JSONObject f = new JSONObject(body);
        return new DriveFile(f.getString("id"), f.optString("name"),
                f.optString("md5Checksum", null), f.optLong("size", -1),
                -1L, f.optBoolean("trashed", false));
    }

    /**
     * v2.2.16: live folder/file display-name lookup
     * (files.get?fields=id,name,trashed). Returns null on HTTP 404.
     */
    public DriveFile getFileMeta(String fileId) throws Exception {
        HttpURLConnection c = open("GET",
                "https://www.googleapis.com/drive/v3/files/" + fileId
                        + "?fields=id,name,trashed");
        int code = c.getResponseCode();
        if (code == 404) return null;
        String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        throwIfAuthError(code, "getFileMeta", body);
        if (code >= 400) throw new IOException("getFileMeta HTTP " + code + ": " + body);
        JSONObject f = new JSONObject(body);
        return new DriveFile(f.getString("id"), f.optString("name", null),
                null, -1L, -1L, f.optBoolean("trashed", false));
    }

    /**
     * Resumable upload of a stream with known length.
     * Returns the created file id; callers must verify md5 via getFile.
     */
    public String upload(String folderId, String name, String mimeType,
                         long length, InputStream in) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("name", name);
        JSONArray parents = new JSONArray();
        parents.put(folderId);
        meta.put("parents", parents);

        HttpURLConnection init = open("POST",
                "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable");
        init.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        init.setRequestProperty("X-Upload-Content-Type", mimeType);
        init.setRequestProperty("X-Upload-Content-Length", Long.toString(length));
        init.setDoOutput(true);
        try (OutputStream os = init.getOutputStream()) {
            os.write(meta.toString().getBytes(StandardCharsets.UTF_8));
        }
        int initCode = init.getResponseCode();
        if (initCode != 200) {
            String errBody = readAll(init.getErrorStream());
            throwIfAuthError(initCode, "upload init", errBody);
            throw new IOException("upload init HTTP " + initCode + ": " + errBody);
        }
        String session = init.getHeaderField("Location");
        if (session == null) throw new IOException("upload init: no session URL");

        HttpURLConnection put = (HttpURLConnection) new URL(session).openConnection();
        put.setRequestMethod("PUT");
        put.setDoOutput(true);
        put.setFixedLengthStreamingMode(length);
        put.setRequestProperty("Content-Length", Long.toString(length));
        try (OutputStream os = put.getOutputStream()) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
        }
        int putCode = put.getResponseCode();
        String body = readAll(putCode >= 400 ? put.getErrorStream() : put.getInputStream());
        throwIfAuthError(putCode, "upload put", body);
        if (putCode != 200 && putCode != 201) {
            throw new IOException("upload put HTTP " + putCode + ": " + body);
        }
        return new JSONObject(body).getString("id");
    }

    /**
     * v2.3.0 Stage 2: resumable upload that immediately requests server
     * metadata (id, name, md5Checksum, size, trashed) in the PUT response.
     */
    public DriveFile uploadWithMeta(String folderId, String name, String mimeType,
                                    long length, InputStream in) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("name", name);
        JSONArray parents = new JSONArray();
        parents.put(folderId);
        meta.put("parents", parents);

        HttpURLConnection init = open("POST",
                "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable"
                        + "&fields=id,name,md5Checksum,size,trashed");
        init.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        init.setRequestProperty("X-Upload-Content-Type", mimeType);
        init.setRequestProperty("X-Upload-Content-Length", Long.toString(length));
        init.setDoOutput(true);
        try (OutputStream os = init.getOutputStream()) {
            os.write(meta.toString().getBytes(StandardCharsets.UTF_8));
        }
        int initCode = init.getResponseCode();
        if (initCode != 200) {
            String errBody = readAll(init.getErrorStream());
            throwIfAuthError(initCode, "uploadWithMeta init", errBody);
            throw new IOException("uploadWithMeta init HTTP " + initCode + ": " + errBody);
        }
        String session = init.getHeaderField("Location");
        if (session == null) throw new IOException("uploadWithMeta init: no session URL");

        HttpURLConnection put = (HttpURLConnection) new URL(session).openConnection();
        put.setRequestMethod("PUT");
        put.setDoOutput(true);
        put.setFixedLengthStreamingMode(length);
        put.setRequestProperty("Content-Length", Long.toString(length));
        try (OutputStream os = put.getOutputStream()) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
            os.flush();
        }
        int putCode = put.getResponseCode();
        String body = readAll(putCode >= 400 ? put.getErrorStream() : put.getInputStream());
        throwIfAuthError(putCode, "uploadWithMeta put", body);
        if (putCode != 200 && putCode != 201) {
            throw new IOException("uploadWithMeta put HTTP " + putCode + ": " + body);
        }
        JSONObject f = new JSONObject(body);
        return new DriveFile(
                f.getString("id"),
                f.optString("name", name),
                f.optString("md5Checksum", null),
                f.optLong("size", -1),
                -1L,
                f.optBoolean("trashed", false));
    }

    // ---------- plumbing ----------

    private JSONObject listFiles(String q, String fields) throws Exception {
        String url = "https://www.googleapis.com/drive/v3/files?q="
                + URLEncoder.encode(q, "UTF-8")
                + "&fields=" + URLEncoder.encode(fields, "UTF-8")
                + "&spaces=drive";
        HttpURLConnection c = open("GET", url);
        int code = c.getResponseCode();
        String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        throwIfAuthError(code, "list", body);
        if (code >= 400) throw new IOException("list HTTP " + code + ": " + body);
        return new JSONObject(body);
    }

    private JSONObject jsonRequest(String method, String url, String jsonBody)
            throws Exception {
        HttpURLConnection c = open(method, url);
        c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        if (jsonBody != null) {
            c.setDoOutput(true);
            try (OutputStream os = c.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        throwIfAuthError(code, method, body);
        if (code >= 400) throw new IOException(method + " HTTP " + code + ": " + body);
        return new JSONObject(body);
    }

    private HttpURLConnection open(String method, String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + accessToken);
        c.setConnectTimeout(30_000);
        c.setReadTimeout(120_000);
        return c;
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toString("UTF-8");
    }

    private static String escapeQ(String s) {
        return s.replace("\\", "\\\\").replace("'", "\\'");
    }
}
