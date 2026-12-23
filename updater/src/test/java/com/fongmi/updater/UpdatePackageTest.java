package com.fongmi.updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.io.IOException;

public class UpdatePackageTest {

    private static final String URL = "https://github.com/sunbird89629/TV/releases/download/v8.0.10/mobile-arm64_v8a.apk";

    private static UpdatePackage update() {
        return new UpdatePackage("8.0.10", URL, 1024, "");
    }

    @Test
    public void rejectsInvalidFields() {
        assertThrows(IllegalArgumentException.class, () -> new UpdatePackage(null, URL, 1024, ""));
        assertThrows(IllegalArgumentException.class, () -> new UpdatePackage("", URL, 1024, ""));
        assertThrows(IllegalArgumentException.class, () -> new UpdatePackage("8.0.10", null, 1024, ""));
        assertThrows(IllegalArgumentException.class, () -> new UpdatePackage("8.0.10", "", 1024, ""));
        assertThrows(IllegalArgumentException.class, () -> new UpdatePackage("8.0.10", URL, 0, ""));
        assertThrows(IllegalArgumentException.class, () -> new UpdatePackage("8.0.10", URL, -1, ""));
        assertThrows(IllegalArgumentException.class, () -> new UpdatePackage("8.0.10", URL, 1024, "8b2a"));
        assertThrows(IllegalArgumentException.class, () -> new UpdatePackage("8.0.10", URL, 1024, "sha256:xyz"));
    }

    @Test
    public void normalizesNullDigest() {
        UpdatePackage update = new UpdatePackage("8.0.10", URL, 1024, null);
        assertEquals("", update.digest());
    }

    @Test
    public void verifyPackageAcceptsMatchingApk() throws IOException {
        HostInfo host = new HostInfo("com.fongmi.android.tv", "8.0.9", 809, "mobile");
        update().verifyPackage(host, "com.fongmi.android.tv", "8.0.10", 810);
    }

    @Test
    public void verifyPackageRejectsWrongPackageOrVersion() {
        HostInfo host = new HostInfo("com.fongmi.android.tv", "8.0.9", 809, "mobile");

        assertThrows(IOException.class, () -> update().verifyPackage(host, "com.other.app", "8.0.10", 810));
        assertThrows(IOException.class, () -> update().verifyPackage(host, "com.fongmi.android.tv", "8.0.11", 810));
        assertThrows(IOException.class, () -> update().verifyPackage(host, "com.fongmi.android.tv", "8.0.10", 809));
    }
}
