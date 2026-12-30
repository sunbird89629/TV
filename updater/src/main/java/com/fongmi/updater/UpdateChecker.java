package com.fongmi.updater;

import android.content.Context;

import androidx.annotation.Nullable;

import com.github.catvod.net.Download;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.PackageAbi;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

public final class UpdateChecker {

    public record Result(UpdatePackage update, String notes, @Nullable File cached) {
    }

    private UpdateChecker() {
    }

    @Nullable
    public static Result check(Context context, HostInfo host) throws IOException {
        String abi = PackageAbi.get().replace('-', '_');
        String filename = host.flavor() + "-" + abi + ".apk";
        String releasesJson = OkHttp.string(Github.getReleases());
        if (releasesJson == null || releasesJson.isEmpty()) return null;
        Github.Release release = Github.findUpdate(releasesJson, host.versionName(), filename);
        if (release == null) return null;
        String notes = "mobile".equals(host.flavor())
                ? Github.getMobileNotes(release.body())
                : Github.getNotes(release.body(), host.flavor());
        UpdatePackage update = new UpdatePackage(release.version(), release.url(), release.size(), release.digest());
        File cached = verifyCachedApk(context, update, host);
        return new Result(update, notes, cached);
    }

    @Nullable
    private static File verifyCachedApk(Context context, UpdatePackage update, HostInfo host) throws IOException {
        File file = update.file(UpdateCache.app(context));
        try (Closeable retained = Download.retain(file)) {
            if (!file.isFile()) return null;
            try {
                update.verifyApk(context, file, host);
                return file;
            } catch (IOException e) {
                Files.deleteIfExists(file.toPath());
                return null;
            }
        }
    }
}
