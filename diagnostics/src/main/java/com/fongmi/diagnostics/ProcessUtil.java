package com.fongmi.diagnostics;

import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Process;

import java.io.BufferedReader;
import java.io.FileReader;

final class ProcessUtil {

    private ProcessUtil() {
    }

    static boolean isMainProcess(Context context) {
        if (context == null) return false;
        String current = currentProcessName(context);
        return !current.isEmpty() && context.getPackageName().equals(current);
    }

    static String currentProcessName(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                String name = Application.getProcessName();
                if (name != null && !name.isEmpty()) return name;
            } catch (Throwable ignored) {
            }
        }
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/cmdline"))) {
            String line = reader.readLine();
            if (line != null) {
                int zero = line.indexOf('\0');
                if (zero >= 0) line = line.substring(0, zero);
                line = line.trim();
                if (!line.isEmpty()) return line;
            }
        } catch (Throwable ignored) {
        }
        if (context != null) {
            try {
                ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (manager != null) {
                    int pid = Process.myPid();
                    for (ActivityManager.RunningAppProcessInfo info : manager.getRunningAppProcesses()) {
                        if (info.pid == pid) return info.processName == null ? "" : info.processName;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }
}
