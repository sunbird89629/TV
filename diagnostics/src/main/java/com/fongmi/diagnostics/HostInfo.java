package com.fongmi.diagnostics;

/** Application metadata supplied by the host (the diagnostics module does not know app BuildConfig). */
public record HostInfo(String versionName, long versionCode, String flavor, String buildType) {

    public static final HostInfo UNKNOWN = new HostInfo("", -1L, "", "");

    public HostInfo {
        versionName = versionName == null ? "" : versionName;
        flavor = flavor == null ? "" : flavor;
        buildType = buildType == null ? "" : buildType;
    }

    String summary() {
        StringBuilder builder = new StringBuilder();
        builder.append(versionName.isEmpty() ? "?" : versionName);
        builder.append(" (").append(versionCode).append(')');
        if (!flavor.isEmpty()) builder.append(' ').append(flavor);
        if (!buildType.isEmpty()) builder.append(' ').append(buildType);
        return builder.toString();
    }
}
