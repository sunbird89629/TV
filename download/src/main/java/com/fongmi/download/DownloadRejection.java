package com.fongmi.download;

/** Why a download cannot start. The download UI maps these to its own string resources. */
public enum DownloadRejection {
    UNAVAILABLE,
    NOT_RESOLVED,
    LIVE,
    DRM,
    UNSUPPORTED_SOURCE,
    UNSUPPORTED_MULTIPLE,
    UNSUPPORTED_FORMAT
}
