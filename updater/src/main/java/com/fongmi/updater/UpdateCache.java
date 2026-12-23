package com.fongmi.updater;

import android.content.Context;

import com.github.catvod.net.Download;
import com.github.catvod.utils.Path;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;

public final class UpdateCache {

    static final Pattern APP = Pattern.compile("update-[0-9a-f]{64}\\.apk");

    private UpdateCache() {
    }

    public static File app(Context context) throws IOException {
        File cache = context.getCacheDir();
        File directory = new File(cache, "downloads/app");
        File legacy = new File(cache, "updates");
        try (Closeable retained = Download.retain(directory, legacy)) {
            Files.createDirectories(directory.toPath());
            migratePackages(legacy, directory);
            Download.clearExpired(new File(legacy, ".downloads"));
            Download.clearExpired(new File(cache, ".downloads"));
            File[] files = legacy.listFiles();
            if (files != null && files.length == 0) Files.deleteIfExists(legacy.toPath());
        }
        return directory;
    }

    private static void migratePackages(File legacy, File directory) throws IOException {
        for (File file : Path.list(legacy)) {
            File target = new File(directory, file.getName());
            if (APP.matcher(file.getName()).matches() && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !target.exists()) Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        }
    }
}
