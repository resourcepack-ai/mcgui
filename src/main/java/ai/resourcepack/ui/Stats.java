package ai.resourcepack.ui;

import ai.resourcepack.ui.chat.Messages;
import ai.resourcepack.ui.framework.platform.Platform;
import ai.resourcepack.ui.framework.TickMeter;
import ai.resourcepack.ui.framework.api.Cpu;
import ai.resourcepack.ui.html.HoverAhead;
import ai.resourcepack.ui.html.RenderBudget;
import org.bukkit.Bukkit;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ForkJoinPool;

/**
 * {@code /mcgui stats}: what the plugin costs the server right now. The server thread's share each tick, the pictures
 * drawn (how long each waited for a thread and took), what is on screen, the plugin's threads and how long it took to
 * start. {@code /mcgui stats json} gives the same as one line of JSON, which the bench reads.
 */
final class Stats {
    private Stats() {}

    static List<String> lines(MCGUIPlugin plugin) {
        TickMeter.Summary t = plugin.framework().meter().summary(Platform.tick());
        int[] c = plugin.screens().counts();
        Renders r = plugin.renderers();
        ForkJoinPool pool = Cpu.pool();
        List<String> out = new ArrayList<>();
        out.add(Messages.get("stats.screens", "walls", c[0], "sessions", c[1], "players", c[2], "megabytes", Messages.fixed(plugin.framework().bytesSent() / 1e6, 1)));
        out.add(Messages.get("stats.server-thread", "ticks", t.ticks(), "mean", Messages.fixed(t.meanMicros(), 1), "high", Messages.fixed(t.p99Micros(), 1),
                "most", Messages.fixed(t.maxMicros(), 1), "bytes", Messages.fixed(t.meanBytes(), 0)));
        for (Renders.Kind k : Renders.Kind.values()) out.add(Messages.get("stats.jobs", "kind", k.name().toLowerCase(Locale.ROOT), "times", r.times(k)));
        out.add(Messages.get("stats.pictures", "count", RenderBudget.timedOut(), "kept", plugin.firstPictures().stats()));
        out.add(Messages.get("stats.hovers", "hovers", plugin.repaints().stats(), "seconds", Messages.fixed(HoverAhead.spentNs() / 1e9, 1)));
        out.add(Messages.get("stats.hover-layers", "layers", ClientHovers.json()));
        out.add(Messages.get("stats.threads", "threads", threads(), "most", pool.getParallelism(), "running", pool.getRunningThreadCount(),
                "queued", pool.getQueuedSubmissionCount() + pool.getQueuedTaskCount()));
        out.add(Messages.get("stats.start", "started", Messages.fixed(plugin.enableMillis(), 0), "warm", Messages.fixed(plugin.warmMillis(), 0)));
        return out;
    }

    static String json(MCGUIPlugin plugin) {
        TickMeter.Summary t = plugin.framework().meter().summary(Platform.tick());
        int[] c = plugin.screens().counts();
        Renders r = plugin.renderers();
        StringBuilder jobs = new StringBuilder();
        for (Renders.Kind k : Renders.Kind.values()) {
            jobs.append(jobs.isEmpty() ? "" : ",").append('"').append(k.name().toLowerCase(Locale.ROOT)).append("\":").append(r.times(k));
        }
        StringBuilder threads = new StringBuilder();
        for (Map.Entry<String, Integer> e : threadCounts().entrySet()) {
            threads.append(threads.isEmpty() ? "" : ",").append('"').append(e.getKey()).append("\":").append(e.getValue());
        }
        return String.format(Locale.ROOT, "{\"walls\":%d,\"wall_sessions\":%d,\"views\":%d,\"sent_mb\":%.3f,\"tick\":%s,\"jobs\":{%s},"
                        + "\"timed_out\":%d,\"hovers\":%s,\"layers\":%s,\"ahead_cpu_s\":%.3f,\"threads\":{%s},\"enable_ms\":%.1f,\"warm_ms\":%.1f}",
                c[0], c[1], c[2], plugin.framework().bytesSent() / 1e6, t.json(), jobs, RenderBudget.timedOut(), plugin.repaints().json(),
                ClientHovers.json(), HoverAhead.spentNs() / 1e9, threads, plugin.enableMillis(), plugin.warmMillis());
    }

    /** The plugin's live threads by name, numbers left out: name -> how many. */
    private static Map<String, Integer> threadCounts() {
        Map<String, Integer> out = new TreeMap<>();
        for (Thread th : Thread.getAllStackTraces().keySet()) {
            String name = th.getName();
            if (name.startsWith("MCGUI")) out.merge(name.replaceAll("-?\\d+$", ""), 1, Integer::sum);
        }
        return out;
    }

    private static String threads() {
        StringBuilder s = new StringBuilder();
        for (Map.Entry<String, Integer> e : threadCounts().entrySet()) s.append(s.isEmpty() ? "" : ", ").append(e.getKey()).append(" x").append(e.getValue());
        return s.toString();
    }
}
