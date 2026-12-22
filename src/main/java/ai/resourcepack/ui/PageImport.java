package ai.resourcepack.ui;

import ai.resourcepack.ui.chat.Messages;
import ai.resourcepack.ui.framework.platform.Platform;
import ai.resourcepack.ui.framework.platform.Threads;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ai.resourcepack.ui.chat.Chat;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code /mcgui import <code>}: the pages somebody shared from <a href="https://mcgui.dev">mcgui.dev</a>,
 * written into the pages folder. The code names a frozen copy there; this fetches its files (pages,
 * stylesheets, pictures) as JSON from {@code import-url} + code, checks every name itself (a server
 * trusts no website to keep names inside its folder), and writes them, replacing files of the same
 * name. Live reload then shows them, and the sender is offered the page to open.
 *
 * <p>A share says which builder project it came from, and {@code imports.json} remembers what each
 * project's last import wrote. Importing a project again removes the files its last import wrote and
 * this one no longer has (a page renamed or deleted on mcgui.dev), but only those still exactly as
 * imported: a file somebody has edited on the server since stays, and so does one another project's
 * import now owns.
 */
final class PageImport {
    /** What a shared code looks like: eight letters and digits, none that read as each other. */
    static final Pattern CODE = Pattern.compile("[a-hjkmnp-z2-9]{8}");
    /** A file name the builder may share: lower case, no folders, a page, a stylesheet or a picture. */
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}\\.(?:html|css|png|jpe?g|gif|svg)");
    /** A builder project's id, as mcgui.dev makes them. */
    private static final Pattern PROJECT = Pattern.compile("[a-z0-9]{1,24}");
    private static final Object LEDGER_LOCK = new Object();
    private static final Pattern PICTURE = Pattern.compile("data:image/(?:png|jpeg|gif|svg\\+xml);base64,([A-Za-z0-9+/=]+)");
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_FILES = 40;

    private final MCGUIPlugin plugin;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    PageImport(MCGUIPlugin plugin) {
        this.plugin = plugin;
    }

    /** Fetches and writes [code]'s files, telling [sender] how it went. Returns at once; the work is off the server thread. */
    void run(CommandSender sender, String code) {
        String base = plugin.importUrl();
        if (base.isBlank()) {
            say(sender, Messages.get("import.turned-off"), NamedTextColor.RED);
            return;
        }
        String key = code.toLowerCase(java.util.Locale.ROOT);
        if (!CODE.matcher(key).matches()) {
            say(sender, Messages.get("import.not-a-code"), NamedTextColor.RED);
            return;
        }
        say(sender, Messages.get("import.fetching", "code", key), NamedTextColor.GRAY);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + key))
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", "MCGUI/" + plugin.getDescription().getVersion());
        if (plugin.telemetry()) about(builder, sender);
        HttpRequest request = builder.GET().build();
        http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).whenComplete((res, error) -> {
            List<String> written = new ArrayList<>();
            List<String> newCursors = new ArrayList<>();
            List<String> removed = new ArrayList<>();
            List<String> kept = new ArrayList<>();
            String problem = null;
            String entry = null;
            try {
                if (error != null) {
                    Throwable cause = error.getCause() != null ? error.getCause() : error;
                    throw new IOException(Messages.get("import.why-unreachable", "site", URI.create(base).getHost(), "error", cause));
                }
                if (res.statusCode() == 404) throw new IOException(Messages.get("import.why-no-such-code"));
                if (res.statusCode() != 200) throw new IOException(Messages.get("import.why-status", "status", res.statusCode()));
                if (res.body().length > MAX_BYTES) throw new IOException(Messages.get("import.why-too-big"));
                JsonObject body = JsonParser.parseString(new String(res.body(), StandardCharsets.UTF_8)).getAsJsonObject();
                Map<String, byte[]> files = files(body.getAsJsonArray("files"));
                entry = body.has("entry") ? body.get("entry").getAsString() : null;
                Path root = plugin.pages().root();
                Files.createDirectories(root);
                for (Map.Entry<String, byte[]> f : files.entrySet()) {
                    Path target = root.resolve(f.getKey()).normalize();
                    if (!target.getParent().equals(root.normalize())) throw new IOException(Messages.get("import.why-outside"));
                    Files.write(target, f.getValue());
                    written.add(f.getKey());
                }
                String project = body.has("project") && body.get("project").isJsonPrimitive() ? body.get("project").getAsString() : null;
                if (project != null && PROJECT.matcher(project).matches()) tidy(plugin.getDataFolder().toPath().resolve("imports.json"), root, project, files, removed, kept);
                newCursors.addAll(cursors(files));
            } catch (Exception e) {
                problem = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            String failed = problem;
            String open = entry != null && NAME.matcher(entry).matches() && entry.endsWith(".html") ? entry.substring(0, entry.length() - 5) : null;
            if (!plugin.isEnabled()) return;
            // Back on the server, and on Folia on the thread of whoever ran it (a player is told on their own).
            Runnable told = () -> {
                if (failed != null) {
                    plugin.getLogger().warning(Messages.console("import-failed", "player", sender.getName(), "code", key, "error", failed));
                    say(sender, Messages.get("import.failed", "code", key, "error", failed), NamedTextColor.RED);
                    return;
                }
                plugin.getLogger().info(Messages.console("imported", "player", sender.getName(), "code", key, "files", String.join(", ", written)));
                // The first page, then the rest: every page the import wrote.
                List<String> pages = new ArrayList<>();
                if (open != null) pages.add(open);
                for (String f : written) {
                    String page = f.endsWith(".html") ? f.substring(0, f.length() - 5) : null;
                    if (page != null && !pages.contains(page)) pages.add(page);
                }
                // What came in and how to open it, on one line: the command, and the call a plugin makes. Words to read,
                // not links: a page opened by clicking in chat has the chat drawn over it.
                var done = Component.text().append(Chat.success(pages.isEmpty() ? Messages.get("import.done", "code", key)
                        : Messages.get("import.done-pages", "count", pages.size(), "code", key)));
                if (!pages.isEmpty()) {
                    String first = pages.get(0);
                    done.append(Component.text(" ")).append(Chat.with(Messages.get("import.open-it"),
                            "command", Chat.command("/mcgui open " + first), "call", Chat.code("MCGUI.open(player, \"" + first + "\")")));
                }
                Chat.send(sender, done.build());
                if (!removed.isEmpty()) {
                    plugin.getLogger().info(Messages.console("import-removed", "files", String.join(", ", removed)));
                    say(sender, Messages.get("import.removed", "files", String.join(", ", removed)), NamedTextColor.GRAY);
                }
                if (!kept.isEmpty()) {
                    say(sender, Messages.get("import.kept", "files", String.join(", ", kept), "count", kept.size()), NamedTextColor.YELLOW);
                }
                if (pages.size() > 1) Chat.send(sender, Chat.with(Messages.get("commands.pages"), "pages", UiCommand.pageList(pages)));
                if (!newCursors.isEmpty()) {
                    say(sender, Messages.get("import.new-cursors", "cursors", String.join(", ", newCursors), "count", newCursors.size()), NamedTextColor.YELLOW);
                }
            };
            if (sender instanceof org.bukkit.entity.Player p) Threads.on(plugin, p, told);
            else Threads.global(plugin, told);
        });
    }

    /**
     * Says which server is importing, so mcgui.dev can list where its pages are used: the port it listens
     * on, its {@code server-ip} if set, its MOTD, the players online and who ran the command. Only while
     * {@code telemetry} is on; the request's own address is the rest.
     */
    private static void about(HttpRequest.Builder request, CommandSender sender) {
        request.header("X-Server-Port", Integer.toString(Bukkit.getPort()));
        String ip = Bukkit.getIp();
        if (ip != null && !ip.isBlank()) request.header("X-Server-Ip", ip.trim());
        String motd = Platform.motd().replaceAll("\\s+", " ").trim();
        if (!motd.isEmpty()) request.header("X-Server-Motd", ascii(motd, 200));
        request.header("X-Server-Players", Integer.toString(Bukkit.getOnlinePlayers().size()));
        request.header("X-Imported-By", sender instanceof org.bukkit.entity.Player ? sender.getName() : "console");
    }

    /** A header value: printable ASCII only (Java's client refuses anything else), at most [max] characters. */
    private static String ascii(String value, int max) {
        String clean = value.replaceAll("[^\\x20-\\x7e]", "");
        return clean.length() > max ? clean.substring(0, max) : clean;
    }

    /**
     * Removes the files [project]'s last import wrote that [files] no longer has, if they are still as
     * imported and no other project's import lists them, then remembers [files] as its last import.
     */
    static void tidy(Path ledger, Path root, String project, Map<String, byte[]> files, List<String> removed, List<String> kept) throws IOException {
        synchronized (LEDGER_LOCK) {
            JsonObject all = new JsonObject();
            if (Files.isRegularFile(ledger)) {
                try {
                    JsonElement read = JsonParser.parseString(Files.readString(ledger));
                    if (read.isJsonObject()) all = read.getAsJsonObject();
                } catch (RuntimeException e) {
                    // A broken record forgets what was imported: nothing is removed this time.
                }
            }
            JsonObject before = all.has(project) && all.get(project).isJsonObject() ? all.getAsJsonObject(project) : new JsonObject();
            for (String name : before.keySet()) {
                if (files.containsKey(name) || !NAME.matcher(name).matches() || ownedElsewhere(all, project, name)) continue;
                Path target = root.resolve(name).normalize();
                if (!root.normalize().equals(target.getParent()) || !Files.isRegularFile(target)) continue;
                JsonElement hash = before.get(name);
                if (hash.isJsonPrimitive() && hash.getAsString().equals(sha256(Files.readAllBytes(target)))) {
                    Files.delete(target);
                    removed.add(name);
                } else {
                    kept.add(name);
                }
            }
            JsonObject now = new JsonObject();
            for (Map.Entry<String, byte[]> f : files.entrySet()) now.addProperty(f.getKey(), sha256(f.getValue()));
            all.add(project, now);
            Files.createDirectories(ledger.getParent());
            Files.writeString(ledger, all.toString());
        }
    }

    private static boolean ownedElsewhere(JsonObject all, String project, String name) {
        for (Map.Entry<String, JsonElement> e : all.entrySet()) {
            if (!e.getKey().equals(project) && e.getValue().isJsonObject() && e.getValue().getAsJsonObject().has(name)) return true;
        }
        return false;
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A cursor picture a page or stylesheet asks for: cursor: url(name.png). */
    private static final java.util.regex.Pattern CURSOR_URL = java.util.regex.Pattern.compile(
            "cursor\\s*:[^;}]*?url\\(\\s*['\"]?([^'\")]+)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * The pictures among [files] that one of its pages or stylesheets uses as a cursor, copied into the
     * cursors folder, where the resource pack takes its cursors from. Returns the names of those that are
     * not in the pack yet (it is built when the server starts) or have changed.
     */
    private List<String> cursors(Map<String, byte[]> files) throws IOException {
        java.util.Set<String> asked = new java.util.HashSet<>();
        for (Map.Entry<String, byte[]> f : files.entrySet()) {
            if (!f.getKey().endsWith(".html") && !f.getKey().endsWith(".css")) continue;
            java.util.regex.Matcher m = CURSOR_URL.matcher(new String(f.getValue(), StandardCharsets.UTF_8));
            while (m.find()) {
                String url = m.group(1).trim();
                asked.add(url.substring(url.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT));
            }
        }
        List<String> added = new ArrayList<>();
        if (asked.isEmpty()) return added;
        Path dir = plugin.getDataFolder().toPath().resolve("cursors");
        for (Map.Entry<String, byte[]> f : files.entrySet()) {
            String file = f.getKey().toLowerCase(java.util.Locale.ROOT);
            if (!file.endsWith(".png") || !asked.contains(file)) continue;
            Files.createDirectories(dir);
            Path target = dir.resolve(file);
            boolean same = Files.isRegularFile(target) && java.util.Arrays.equals(Files.readAllBytes(target), f.getValue());
            if (!same) Files.write(target, f.getValue());
            String name = file.substring(0, file.length() - ".png".length());
            if (!same || ai.resourcepack.ui.framework.api.Pointer.custom(name) == null) added.add(name);
        }
        return added;
    }

    /** The shared files by name, checked and decoded; anything off and nothing is written. */
    private static Map<String, byte[]> files(JsonArray list) throws IOException {
        if (list == null || list.isEmpty()) throw new IOException(Messages.get("import.why-empty"));
        if (list.size() > MAX_FILES) throw new IOException(Messages.get("import.why-too-many"));
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (JsonElement element : list) {
            JsonObject file = element.getAsJsonObject();
            String name = file.get("name").getAsString();
            String content = file.get("content").getAsString();
            if (!NAME.matcher(name).matches()) throw new IOException(Messages.get("import.why-bad-name", "file", name));
            if (name.endsWith(".html") || name.endsWith(".css")) {
                out.put(name, content.getBytes(StandardCharsets.UTF_8));
            } else {
                var m = PICTURE.matcher(content);
                if (!m.matches()) throw new IOException(Messages.get("import.why-not-a-picture", "file", name));
                out.put(name, Base64.getDecoder().decode(m.group(1)));
            }
        }
        return out;
    }

    private static void say(CommandSender to, String text, NamedTextColor color) {
        Chat.say(to, text, color);
    }
}
