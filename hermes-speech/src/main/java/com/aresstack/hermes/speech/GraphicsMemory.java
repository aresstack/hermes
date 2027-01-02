package com.aresstack.hermes.speech;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * How much memory of the graphics card is in use, as the NVIDIA driver's own tool says it, so that a program can
 * tell before it loads a model whether it fits, and afterwards how much it took at most.
 */
public final class GraphicsMemory {
    /** Bytes in use and bytes in all on the first graphics card. */
    public record Use(long used, long total) {
        public long free() {
            return total - used;
        }
    }

    private GraphicsMemory() {
    }

    /** What the card holds now; null where that cannot be told: no NVIDIA card, or its tool is not there. */
    public static Use now() {
        List<String> lines = run(5, "nvidia-smi", "--query-gpu=memory.used,memory.total",
                "--format=csv,noheader,nounits");
        if (lines.isEmpty()) return null;
        try {
            String[] parts = lines.get(0).split(",");
            return new Use(Long.parseLong(parts[0].strip()) << 20, Long.parseLong(parts[1].strip()) << 20);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * The programs that hold most of the card's memory, largest first, e.g. {@code whisper-server (3,8 GB)};
     * empty where Windows does not tell. The window manager is left out: what it is counted with is the other
     * programs' windows.
     */
    public static List<String> holders(int most) {
        List<String> holders = new ArrayList<>();
        if (!System.getProperty("os.name", "").startsWith("Windows")) return holders;
        String script = "Get-CimInstance Win32_PerfFormattedData_GPUPerformanceCounters_GPUProcessMemory | "
                + "Where-Object { $_.DedicatedUsage -gt 209715200 } | Sort-Object DedicatedUsage -Descending | "
                + "ForEach-Object { $id = if ($_.Name -match 'pid_(\\d+)') { [int]$Matches[1] } else { 0 }; "
                + "$p = Get-Process -Id $id -ErrorAction SilentlyContinue; "
                + "if ($p) { $p.ProcessName + ';' + $_.DedicatedUsage } }";
        for (String line : run(15, "powershell", "-NoProfile", "-NonInteractive", "-Command", script)) {
            String[] parts = line.strip().split(";");
            if (parts.length != 2 || parts[0].equalsIgnoreCase("dwm") || parts[0].equalsIgnoreCase("csrss")) continue;
            try {
                holders.add(parts[0] + " (" + gigabytes(Long.parseLong(parts[1])) + ")");
            } catch (NumberFormatException unreadable) {
                continue;
            }
            if (holders.size() >= most) break;
        }
        return holders;
    }

    /** Bytes as the user reads them, e.g. {@code 6,8 GB}. */
    public static String gigabytes(long bytes) {
        return String.format(Locale.GERMANY, "%.1f GB", bytes / (double) (1L << 30));
    }

    /** Looks at the card every two seconds until closed and keeps the most it saw. */
    public static final class Watch implements AutoCloseable {
        private final Use before = now();
        private volatile long peak = before == null ? -1 : before.used();
        private volatile boolean closed;

        public Watch() {
            if (before == null) return;
            Thread watcher = new Thread(() -> {
                while (!closed) {
                    try {
                        Thread.sleep(2_000);
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                    Use use = now();
                    if (use != null && use.used() > peak) peak = use.used();
                }
            }, "hermes-graphics-memory");
            watcher.setDaemon(true);
            watcher.start();
        }

        /** What the card held when the watching began; null where it cannot be told. */
        public Use before() {
            return before;
        }

        /** The most the card held since then, in bytes; -1 where it cannot be told. */
        public long peak() {
            return peak;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static List<String> run(int seconds, String... command) {
        List<String> lines = new ArrayList<>();
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
            Thread killer = new Thread(() -> {
                try {
                    if (!process.waitFor(seconds, TimeUnit.SECONDS)) process.destroyForcibly();
                } catch (InterruptedException interrupted) {
                    process.destroyForcibly();
                }
            }, "hermes-graphics-memory-wait");
            killer.setDaemon(true);
            killer.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.waitFor(seconds, TimeUnit.SECONDS) && process.exitValue() == 0) {
                for (String line : output.split("\\R")) if (!line.isBlank()) lines.add(line);
            }
        } catch (IOException notThere) {
            // No such tool on this machine.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return lines;
    }
}
