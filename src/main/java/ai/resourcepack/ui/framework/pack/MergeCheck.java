package ai.resourcepack.ui.framework.pack;

import ai.resourcepack.ui.chat.Messages;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Mode external with no public-url: reads the pack each known pack plugin built (ItemsAdder, Nexo, Oraxen,
 * CraftEngine, BetterHud, RP Engine) and says in the console whether MC GUI's pack came through the merge, for every client
 * version, the way the game reads it: the pack.mcmeta overlays the game would refuse, MC GUI's files missing, from an
 * older MC GUI, or replaced by another plugin's copy. A merge that goes wrong is otherwise silent on the server, and a
 * player either gets no server pack at all or pages drawn without the shaders.
 * <p>
 * The merged packs are read again whenever one changes on disk (a pack plugin zips after MC GUI starts, and again on
 * its own reload command), and a report is only logged when it is new.
 */
public final class MergeCheck {
    /** Where each pack plugin writes the pack it sends, under plugins/. */
    static final Map<String, String> OUTPUTS = new LinkedHashMap<>();

    static {
        OUTPUTS.put("ItemsAdder", "ItemsAdder/output/generated.zip");
        OUTPUTS.put("Nexo", "Nexo/pack/pack.zip");
        OUTPUTS.put("Oraxen", "Oraxen/pack/pack.zip");
        OUTPUTS.put("CraftEngine", "CraftEngine/generated/resource_pack.zip");
        OUTPUTS.put("BetterHud", "BetterHud/build.zip");
        OUTPUTS.put("RPEngine", "RPEngine/output/main.zip");
    }

    /**
     * RP Engine serves a second build of a bundle whose shaders it put together with other packs' (since 0.3.0, a
     * bundle holding MC GUI's among them): that one is what players get, so it is the one read when it is there.
     */
    private static final String RP_ENGINE_MERGED = "RPEngine/output/merged/main.zip";

    /**
     * Whether a client of [format] reads the core shader at [path] at all. The text shader was renamed in 26.2
     * ({@code rendertype_text*} to {@code text}), a pack for both holds both names, and the copy under the name a version
     * never reads says nothing about what it draws.
     */
    static boolean read(int[] format, String path) {
        if (!path.startsWith("assets/minecraft/shaders/core/")) return true;
        String leaf = leaf(path);
        boolean renamed = format[0] >= 88;
        if (leaf.startsWith("rendertype_text")) return !renamed;
        return renamed || !(leaf.equals("text.vsh") || leaf.equals("text.fsh"));
    }

    /** Each client version's resource pack format: the overlays it applies, and which of our files it reads. */
    static final String[] VERSIONS = {"1.21.11", "26.1", "26.2", "26.3", "26.4"};
    static final int[][] FORMATS = {{75, 0}, {84, 0}, {88, 0}, {97, 1}, {104, 0}};
    /** The game's last format before min_format/max_format (PackFormat.lastPreMinorVersion for resources). */
    private static final int LAST_OLD_FORMAT = 64;

    private final Path plugins;
    /** {@link #OUTPUTS} of the pack plugins this server has. */
    private final Map<String, String> outputs = new LinkedHashMap<>();
    private final Map<String, byte[]> ours;
    private final JsonArray ourOverlays;
    private final Logger logger;
    private final Map<Path, String> seen = new HashMap<>();
    private final Map<Path, String> said = new HashMap<>();
    /** Packs that could not be read, with the stamp they had: one still being written is read again at the next look. */
    private final Map<Path, String> unreadable = new HashMap<>();

    /** Dialog Engine's drawn-dialog pack ships its own position_tex_color (and, per client version, text shaders) in overlays named like this. */
    private static final String DIALOG_OVERLAY = "rpai_dialog_";

    /** What {@link #check} says of a pack with Dialog Engine's merged in. */
    private static String dialog() {
        return Messages.console("merge-dialog", "overlays", DIALOG_OVERLAY + "*");
    }

    /** [installed] says whether this server has a pack plugin, by its name: only theirs are read. */
    public MergeCheck(Path plugins, byte[] ourZip, Logger logger, java.util.function.Predicate<String> installed) throws IOException {
        this.plugins = plugins;
        for (Map.Entry<String, String> e : OUTPUTS.entrySet()) if (installed.test(e.getKey())) outputs.put(e.getKey(), e.getValue());
        this.ours = unzip(new ZipInputStream(new ByteArrayInputStream(ourZip)));
        this.ourOverlays = overlays(meta(ours));
        this.logger = logger;
    }

    /** Looks at every merged pack that changed since the last look, and logs what is new. Off the server thread. */
    public synchronized void run() {
        for (Map.Entry<String, String> e : outputs.entrySet()) {
            Path zip = plugins.resolve(e.getValue());
            if (e.getKey().equals("RPEngine") && Files.isRegularFile(plugins.resolve(RP_ENGINE_MERGED))) zip = plugins.resolve(RP_ENGINE_MERGED);
            String stamp;
            try {
                stamp = Files.isRegularFile(zip) ? Files.getLastModifiedTime(zip).toMillis() + ":" + Files.size(zip) : null;
            } catch (IOException ex) {
                stamp = null;
            }
            if (stamp == null || stamp.equals(seen.get(zip))) continue;
            String where = "plugins/" + plugins.relativize(zip).toString().replace('\\', '/');
            // RP Engine's own dialogs are drawn with the same overlays Dialog Engine's are: nothing merged in by mistake.
            boolean ownDialogs = e.getKey().equals("RPEngine");
            List<String> problems;
            TreeSet<String> merged = new TreeSet<>(), replaced = new TreeSet<>();
            try (ZipFile z = new ZipFile(zip.toFile())) {
                problems = check(z, merged, replaced);
                if (ownDialogs) problems.remove(dialog());
                unreadable.remove(zip);
            } catch (IOException | RuntimeException ex) {
                // Read while its plugin was still writing it ("zip END header not found"), most likely: said only if
                // the same file fails again at the next look.
                if (!stamp.equals(unreadable.put(zip, stamp))) continue;
                problems = List.of(Messages.console("merge-not-read", "error", ex.getMessage()));
            }
            seen.put(zip, stamp);
            String report = String.join("\n", problems) + "\n" + merged;
            if (report.equals(said.get(zip))) continue;
            said.put(zip, report);
            if (problems.isEmpty()) {
                logger.info(merged.isEmpty() ? Messages.console("merge-right", "plugin", e.getKey(), "file", where)
                        : Messages.console("merge-right-both", "plugin", e.getKey(), "file", where, "shaders", String.join(", ", merged)));
            } else {
                List<String> advice = new ArrayList<>();
                if (problems.contains(dialog())) advice.add(Messages.console("merge-dialog-advice"));
                if (replaced.isEmpty()) advice.add(advice(e.getKey()));
                else {
                    advice.add(Messages.console("merge-replaced-advice"));
                    if (e.getKey().equals("ItemsAdder")) advice.add(Messages.console("merge-replaced-itemsadder"));
                }
                logger.warning(Messages.console("merge-wrong", "plugin", e.getKey(), "file", where)
                        + "\n  - " + String.join("\n  - ", problems) + "\n  " + String.join(" ", advice));
            }
        }
    }

    /**
     * What is wrong with a merged pack, as sentences; none when every version gets all our files. A shader of ours that
     * another plugin's code was merged into counts as ours when it still carries all of ours ({@link ShaderCode}): its
     * file name is added to [merged]. That of one another plugin's copy is used for is added to [clashing].
     */
    List<String> check(ZipFile zip, java.util.Set<String> merged, java.util.Set<String> clashing) throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        for (ZipEntry entry : java.util.Collections.list(zip.entries())) {
            if (entry.isDirectory()) continue;
            String name = entry.getName();
            // Only what a comparison needs: the merged pack can be hundreds of MB of textures.
            if (!name.equals("pack.mcmeta") && !name.contains("/shaders/") && !name.contains("/post_effect/")) continue;
            try (InputStream in = zip.getInputStream(entry)) {
                files.put(name, in.readAllBytes());
            }
        }
        List<String> problems = new ArrayList<>();
        JsonObject meta = meta(files);
        if (meta == null) {
            problems.add(Messages.console("merge-no-mcmeta"));
            return problems;
        }
        JsonArray overlays = overlays(meta);
        String invalid = invalidOverlays(overlays);
        if (invalid != null) {
            problems.add(Messages.console("merge-bad-overlay", "why", invalid));
        }
        for (JsonElement m : overlays) {
            if (m.getAsJsonObject().get("directory").getAsString().startsWith(DIALOG_OVERLAY)) {
                problems.add(dialog());
                break;
            }
        }
        TreeSet<String> missingEntries = new TreeSet<>();
        for (JsonElement o : ourOverlays) {
            String dir = o.getAsJsonObject().get("directory").getAsString();
            if (dir.equals("uiengine_none")) continue;
            boolean listed = false;
            for (JsonElement m : overlays) listed |= dir.equals(m.getAsJsonObject().get("directory").getAsString());
            if (!listed) missingEntries.add(dir);
        }
        if (!missingEntries.isEmpty()) {
            boolean some = false, any = false;
            for (JsonElement m : overlays) some |= m.getAsJsonObject().get("directory").getAsString().startsWith("uiengine_");
            for (String n : files.keySet()) any |= n.contains("assets/uiengine/");
            problems.add(some
                    ? Messages.console("merge-lacks-overlays", "overlays", missingEntries)
                    : any
                    ? Messages.console("merge-no-overlays")
                    : Messages.console("merge-not-there"));
            return problems;
        }
        for (int v = 0; v < VERSIONS.length; v++) {
            List<String> missing = new ArrayList<>(), older = new ArrayList<>(), replaced = new ArrayList<>();
            for (String path : logical(ours.keySet(), ourOverlays)) {
                if (!read(FORMATS[v], path)) continue;
                byte[] want = resolve(ours, ourOverlays, FORMATS[v], path).bytes;
                if (want == null) continue;
                Resolved got = resolve(files, overlays, FORMATS[v], path);
                if (got.bytes == null) missing.add(path);
                else if (!Arrays.equals(got.bytes, want)) {
                    String theirs = new String(got.bytes, StandardCharsets.UTF_8);
                    ShaderCode.Missing lacks = null;
                    if (isShader(path)) {
                        int[] format = FORMATS[v];
                        lacks = ShaderCode.carries(new String(want, StandardCharsets.UTF_8), theirs,
                                id -> text(resolve(files, overlays, format, ShaderCode.includePath(id)).bytes));
                        if (lacks == null) {
                            merged.add(leaf(path));
                            continue;
                        }
                    }
                    // Ours, as an older MC GUI wrote it (or another plugin's code merged into an older MC GUI's), or
                    // another plugin's in its place.
                    if (theirs.contains("mcb_") || theirs.contains("mcgui_") || theirs.contains("uiengine:")) {
                        older.add(lacks == null ? leaf(path) : Messages.console("merge-it-lacks", "file", leaf(path), "what", lacks.what()));
                    } else {
                        replaced.add(Messages.console("merge-from", "file", leaf(path), "where", got.where));
                        clashing.add(leaf(path));
                    }
                }
            }
            String ver = VERSIONS[v];
            if (!missing.isEmpty()) problems.add(Messages.console("merge-missing", "version", ver, "count", missing.size(), "file", leaf(missing.get(0))));
            if (!older.isEmpty()) problems.add(Messages.console("merge-older", "version", ver, "count", older.size(), "file", older.get(0)));
            if (!replaced.isEmpty()) problems.add(Messages.console("merge-replaced", "version", ver, "files", String.join(", ", replaced)));
        }
        return problems;
    }

    /** How to merge MC GUI's pack into [plugin]'s: console.merge-into-*. */
    private static String advice(String plugin) {
        return Messages.console("merge-into-" + switch (plugin) {
            case "ItemsAdder", "Nexo", "Oraxen", "CraftEngine", "BetterHud", "RPEngine" -> plugin.toLowerCase(java.util.Locale.ROOT);
            default -> "another";
        });
    }

    static boolean isShader(String path) {
        return path.endsWith(".vsh") || path.endsWith(".fsh") || path.endsWith(".glsl");
    }

    static String text(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    private static String leaf(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    record Resolved(byte[] bytes, String where) {
    }

    /** The copy of [path] a client of [format] reads: the last applicable overlay that has it, else the root's. */
    static Resolved resolve(Map<String, byte[]> files, JsonArray overlays, int[] format, String path) {
        for (int i = overlays.size() - 1; i >= 0; i--) {
            JsonObject o = overlays.get(i).getAsJsonObject();
            if (!applies(o, format)) continue;
            String dir = o.get("directory").getAsString();
            byte[] b = files.get(dir + "/" + path);
            if (b != null) return new Resolved(b, dir);
        }
        return new Resolved(files.get(path), Messages.console("merge-root"));
    }

    /** Every path under assets/ a client can be given from [names], with overlay directories folded away. */
    static List<String> logical(Iterable<String> names, JsonArray overlays) {
        TreeSet<String> dirs = new TreeSet<>();
        for (JsonElement o : overlays) dirs.add(o.getAsJsonObject().get("directory").getAsString());
        TreeSet<String> out = new TreeSet<>();
        for (String n : names) {
            if (!n.contains("/shaders/") && !n.contains("/post_effect/")) continue;
            int slash = n.indexOf('/');
            if (slash > 0 && dirs.contains(n.substring(0, slash))) out.add(n.substring(slash + 1));
            else if (n.startsWith("assets/")) out.add(n);
        }
        return new ArrayList<>(out);
    }

    /** OverlayMetadataSection.OverlayEntry.isApplicable: min_format/max_format (a lone major: .0 and .*), else formats. */
    static boolean applies(JsonObject o, int[] v) {
        int[] lo, hi;
        if (o.has("min_format") && o.has("max_format")) {
            lo = format(o.get("min_format"), 0);
            hi = format(o.get("max_format"), Integer.MAX_VALUE);
        } else if (o.has("formats")) {
            int[] r = range(o.get("formats"));
            if (r == null) return false;
            lo = new int[]{r[0], 0};
            hi = new int[]{r[1], Integer.MAX_VALUE};
        } else {
            return false;
        }
        return compare(lo, v) <= 0 && compare(v, hi) <= 0;
    }

    /**
     * Why the game would refuse this overlays list (PackFormat.validateHolderList and IntermediaryFormat.validate),
     * or null. Only the rules a merge breaks: "formats" missing once any entry reaches below 65, or not matching.
     */
    static String invalidOverlays(JsonArray overlays) {
        int lowest = Integer.MAX_VALUE;
        for (JsonElement e : overlays) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("min_format")) lowest = Math.min(lowest, format(o.get("min_format"), 0)[0]);
            int[] r = o.has("formats") ? range(o.get("formats")) : null;
            if (r != null) lowest = Math.min(lowest, r[0]);
        }
        boolean needOld = lowest <= LAST_OLD_FORMAT;
        for (JsonElement e : overlays) {
            JsonObject o = e.getAsJsonObject();
            String dir = o.has("directory") ? o.get("directory").getAsString() : "?";
            boolean min = o.has("min_format"), max = o.has("max_format");
            int[] old = o.has("formats") ? range(o.get("formats")) : null;
            // The game only warns about an entry with no range at all, and skips it.
            if (!min && !max && old == null) continue;
            if (min != max) return Messages.console("overlay-one-format", "overlay", dir);
            if (needOld && old == null) return Messages.console("overlay-needs-formats", "overlay", dir);
            if (!min) {
                if (old != null && old[1] > LAST_OLD_FORMAT) return Messages.console("overlay-formats-alone", "overlay", dir);
                continue;
            }
            int lo = format(o.get("min_format"), 0)[0], hi = format(o.get("max_format"), Integer.MAX_VALUE)[0];
            if (lo > LAST_OLD_FORMAT && !needOld) {
                if (old != null) return Messages.console("overlay-extra-formats", "overlay", dir);
            } else if (old != null && (old[0] != lo || old[1] != hi && old[1] != LAST_OLD_FORMAT)) {
                return Messages.console("overlay-formats-differ", "overlay", dir, "formats", old[0] + "-" + old[1], "range", lo + "-" + hi);
            }
        }
        return null;
    }

    private static int[] format(JsonElement e, int defaultMinor) {
        if (e.isJsonArray()) {
            JsonArray a = e.getAsJsonArray();
            return new int[]{a.get(0).getAsInt(), a.size() > 1 ? a.get(1).getAsInt() : defaultMinor};
        }
        return new int[]{e.getAsInt(), defaultMinor};
    }

    /** "formats": a number, [min, max] or {min_inclusive, max_inclusive}. */
    private static int[] range(JsonElement e) {
        if (e.isJsonPrimitive()) return new int[]{e.getAsInt(), e.getAsInt()};
        if (e.isJsonArray() && !e.getAsJsonArray().isEmpty()) {
            JsonArray a = e.getAsJsonArray();
            return new int[]{a.get(0).getAsInt(), a.get(a.size() - 1).getAsInt()};
        }
        if (e.isJsonObject() && e.getAsJsonObject().has("min_inclusive") && e.getAsJsonObject().has("max_inclusive")) {
            return new int[]{e.getAsJsonObject().get("min_inclusive").getAsInt(), e.getAsJsonObject().get("max_inclusive").getAsInt()};
        }
        return null;
    }

    private static int compare(int[] a, int[] b) {
        return a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]);
    }

    static JsonObject meta(Map<String, byte[]> files) {
        byte[] b = files.get("pack.mcmeta");
        if (b == null) return null;
        try {
            String text = new String(b, StandardCharsets.UTF_8);
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            JsonElement e = JsonParser.parseString(text);
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static JsonArray overlays(JsonObject meta) {
        JsonArray out = new JsonArray();
        if (meta == null || !meta.has("overlays") || !meta.get("overlays").isJsonObject()) return out;
        JsonElement entries = meta.getAsJsonObject("overlays").get("entries");
        if (entries == null || !entries.isJsonArray()) return out;
        for (JsonElement e : entries.getAsJsonArray()) {
            if (e.isJsonObject() && e.getAsJsonObject().has("directory")) out.add(e);
        }
        return out;
    }

    static Map<String, byte[]> unzip(ZipInputStream in) throws IOException {
        Map<String, byte[]> out = new HashMap<>();
        try (in) {
            for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                if (!entry.isDirectory()) out.put(entry.getName(), in.readAllBytes());
            }
        }
        return out;
    }
}
