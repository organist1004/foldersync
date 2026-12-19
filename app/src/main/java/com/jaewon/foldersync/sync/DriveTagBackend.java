package com.jaewon.foldersync.sync;

import com.jaewon.foldersync.drive.DriveClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * v2.2: production {@link ApiTagStore.Backend} over the Drive REST
 * API (drive.file scope — the tag folder and tag files are created
 * by this app, so the API sees them against live server state).
 * Auth rejections are translated to {@link ApiTagStore.AuthException}
 * so the receive engine can tell "token died, clear the cache and
 * defer cleanup" apart from an ordinary transient failure.
 */
final class DriveTagBackend implements ApiTagStore.Backend {

    private final DriveClient drive;

    DriveTagBackend(DriveClient drive) {
        this.drive = drive;
    }

    @Override
    public List<String> findTagFolders() throws Exception {
        try {
            List<String> out = new ArrayList<>();
            for (DriveClient.DriveFile f : drive.listFoldersByName(
                    ReceiveEngine.RECEIPTS_FOLDER_NAME)) {
                out.add(f.id);
            }
            return out;
        } catch (DriveClient.AuthExpiredException e) {
            throw auth(e);
        }
    }

    @Override
    public String createTagFolder() throws Exception {
        try {
            return drive.createFolder(ReceiveEngine.RECEIPTS_FOLDER_NAME);
        } catch (DriveClient.AuthExpiredException e) {
            throw auth(e);
        }
    }

    @Override
    public List<ApiTagStore.Entry> listTagFiles(String folderId)
            throws Exception {
        try {
            List<ApiTagStore.Entry> out = new ArrayList<>();
            for (DriveClient.DriveFile f : drive.listChildren(folderId)) {
                out.add(new ApiTagStore.Entry(folderId, f.id, f.name));
            }
            return out;
        } catch (DriveClient.AuthExpiredException e) {
            throw auth(e);
        }
    }

    @Override
    public String downloadText(String fileId) throws Exception {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            drive.downloadTo(fileId, bos);
            return bos.toString("UTF-8");
        } catch (DriveClient.AuthExpiredException e) {
            throw auth(e);
        }
    }

    @Override
    public String uploadText(String folderId, String name, String content)
            throws Exception {
        try {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            return drive.upload(folderId, name, "text/plain",
                    bytes.length, new ByteArrayInputStream(bytes));
        } catch (DriveClient.AuthExpiredException e) {
            throw auth(e);
        }
    }

    @Override
    public void deleteFile(String fileId) throws Exception {
        try {
            drive.deleteFile(fileId);
        } catch (DriveClient.AuthExpiredException e) {
            throw auth(e);
        }
    }

    private static ApiTagStore.AuthException auth(
            DriveClient.AuthExpiredException e) {
        return new ApiTagStore.AuthException(e.getMessage(), e);
    }
}
