package com.fongmi.diagnostics;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Renders stored records into a single human-readable text file for manual sharing. */
public final class ErrorExport {

    private ErrorExport() {
    }

    public static void write(File out, List<ErrorRecord> records, HostInfo host, String device, long exportTime) throws IOException {
        if (out == null) throw new IOException("Missing export file");
        File parent = out.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw new IOException("Unable to create export directory");
        }
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(out, false), StandardCharsets.UTF_8)) {
            writer.write(format(records, host, device, exportTime));
        }
    }

    static String format(List<ErrorRecord> records, HostInfo host, String device, long exportTime) {
        StringBuilder out = new StringBuilder();
        out.append("FongMi TV diagnostics log\n");
        out.append("exported: ").append(ErrorRecord.formatTime(exportTime)).append('\n');
        out.append("app: ").append((host == null ? HostInfo.UNKNOWN : host).summary()).append('\n');
        out.append("device: ").append(device == null ? "" : device).append('\n');
        out.append("records: ").append(records == null ? 0 : records.size()).append('\n');
        out.append("------------------------------------------------------------\n\n");
        if (records != null) {
            for (ErrorRecord record : records) {
                if (record == null) continue;
                out.append(record.toText());
            }
        }
        return out.toString();
    }
}
