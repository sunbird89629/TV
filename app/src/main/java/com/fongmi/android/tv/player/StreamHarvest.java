package com.fongmi.android.tv.player;

import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.Map;

/**
 * 从 {@code webview://} 播放通道里采集到的真实媒体地址。
 *
 * <p>爬虫返回 {@code webview://<页面>} 时，客户端只能用 WebView 播。但页面自己会去拉 m3u8 ——
 * 那一次请求经过 WebView 的网络栈，可以被 {@code shouldInterceptRequest} 看到。
 * 采集下来之后，切不切原生播放器由上层决定；这里只负责「记住最近一次」。
 *
 * <p>约束：签名类地址有时效，这条记录随时可能失效，不要缓存复用。
 */
public final class StreamHarvest {

    public record Entry(String url, Map<String, String> headers, long at, long durationMs, String source) {

        public boolean isExpired() {
            return System.currentTimeMillis() - at > 120_000;
        }
    }

    private static volatile Entry last;

    private StreamHarvest() {
    }

    public static void put(String url, @Nullable Map<String, String> headers, long at, long durationMs) {
        last = new Entry(url, headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(headers), at, durationMs, "webview");
    }

    @Nullable
    public static Entry get() {
        return last;
    }

    public static void clear() {
        last = null;
    }
}
