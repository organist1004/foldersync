package com.jaewon.foldersync;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;

import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.Scope;
import com.google.android.gms.tasks.Task;

import java.util.Collections;

/**
 * Google Drive authorization via the Identity AuthorizationClient.
 * Only the drive.file scope is requested: the app can see and manage
 * solely the files and folders it creates itself.
 */
public final class DriveAuth {

    public static final String SCOPE_DRIVE_FILE =
            "https://www.googleapis.com/auth/drive.file";

    public interface Callback {
        void onToken(String accessToken);
        void onNeedsResolution(IntentSender sender);
        void onError(Exception e);
    }

    private DriveAuth() {}

    /**
     * v1.5: the raw authorization Task, with no listeners attached.
     * Background callers await it on their own worker thread
     * (Tasks.await) so the result — and everything they do with the
     * token — stays off the main thread. The callback API below
     * registers listeners WITHOUT an executor, which makes the Play
     * services Tasks API deliver them on the main thread; that is fine
     * for MainActivity (its callbacks only log or hop to a background
     * executor) but was the v1.4 bug in WatcherService: onToken ran
     * the whole sync pass, including HttpURLConnection calls, on the
     * main thread and died with NetworkOnMainThreadException.
     */
    public static Task<AuthorizationResult> authorizeTask(Context context) {
        AuthorizationRequest request = AuthorizationRequest.builder()
                .setRequestedScopes(Collections.singletonList(new Scope(SCOPE_DRIVE_FILE)))
                .build();
        return Identity.getAuthorizationClient(context).authorize(request);
    }

    public static void authorize(Context context, Callback cb) {
        authorizeTask(context)
                .addOnSuccessListener(result -> {
                    if (result.hasResolution()) {
                        cb.onNeedsResolution(result.getPendingIntent().getIntentSender());
                    } else {
                        cb.onToken(result.getAccessToken());
                    }
                })
                .addOnFailureListener(cb::onError);
    }

    public static AuthorizationResult resultFromIntent(Context context, Intent data)
            throws Exception {
        return Identity.getAuthorizationClient(context)
                .getAuthorizationResultFromIntent(data);
    }
}
