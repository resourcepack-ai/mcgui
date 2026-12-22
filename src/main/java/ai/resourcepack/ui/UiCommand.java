package ai.resourcepack.ui;

import ai.resourcepack.ui.chat.Messages;
import ai.resourcepack.ui.framework.platform.Platform;
import ai.resourcepack.ui.chat.Chat;
import ai.resourcepack.ui.framework.FrameworkCommand;
import ai.resourcepack.ui.framework.api.UIFramework;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * /mcgui open &lt;page&gt; [player] · close [player] · place &lt;page&gt; [cols] [rows] [name] [shared] ·
 * remove [name] · list · reload · import &lt;code&gt;, and the framework's own, which {@link FrameworkCommand} answers.
 *
 * <p>Each subcommand checks its own node, {@code mcgui.<subcommand>}, and one pointed at another
 * player also needs {@code mcgui.<subcommand>.others}. {@code mcgui.admin} is only a parent in
 * {@code plugin.yml} that grants them all; nothing here checks it. Closing your own page needs nothing.
 */
final class UiCommand implements TabExecutor {
    private static final Set<BlockFace> WALL = Set.of(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST);
    private final MCGUIPlugin plugin;
    /** The framework's own subcommands (test, fov, pointer, pack, stats, clear, debug), handed on as they are. */
    private final FrameworkCommand framework;
    private final PageImport importer;

    UiCommand(MCGUIPlugin plugin, FrameworkCommand framework) {
        this.plugin = plugin;
        this.framework = framework;
        this.importer = new PageImport(plugin);
    }

    /** The node a subcommand needs: {@code mcgui.<subcommand>}. */
    static String permissionFor(String sub) {
        return "mcgui." + sub;
    }

    /** What pointing a subcommand at somebody else needs on top: {@code mcgui.<subcommand>.others}. */
    static String othersPermissionFor(String sub) {
        return permissionFor(sub) + ".others";
    }

    /** Whether the sender holds {@code node}; tells them which one they lack when not. */
    private static boolean permitted(CommandSender sender, String node) {
        if (sender.hasPermission(node)) return true;
        say(sender, Messages.get("commands.no-permission", "permission", node), NamedTextColor.RED);
        return false;
    }

    /** Whether the sender may run {@code sub} at all, which is what tab completion offers. */
    private static boolean mayRun(CommandSender sender, String sub) {
        return sub.equals("close") || sender.hasPermission(permissionFor(sub));
    }

    private static boolean say(CommandSender to, String text, NamedTextColor color) {
        return Chat.say(to, text, color);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("stats")) {
            if (!permitted(sender, permissionFor(sub))) return true;
            if (args.length > 1 && args[1].equalsIgnoreCase("json")) sender.sendMessage(Stats.json(plugin));
            else {
                List<String> lines = Stats.lines(plugin);
                for (int i = 0; i < lines.size(); i++) {
                    if (i == 0) say(sender, lines.get(i), NamedTextColor.GRAY);
                    else Chat.detail(sender, lines.get(i).strip());
                }
            }
            return true;
        }
        if (FrameworkCommand.SUBCOMMANDS.contains(sub)) return framework.onCommand(sender, command, label, args);
        switch (sub) {
            case "open" -> open(sender, args);
            case "close" -> {
                Player target = args.length > 1 ? Bukkit.getPlayerExact(args[1]) : sender instanceof Player p ? p : null;
                if (target == null) return say(sender, Messages.get("commands.name-a-player"), NamedTextColor.RED);
                if (target != sender && !permitted(sender, othersPermissionFor("close"))) return true;
                if (!plugin.screens().close(target)) say(sender, Messages.get("commands.no-page-open", "player", target.getName()), NamedTextColor.GRAY);
            }
            case "place" -> place(sender, args);
            case "remove" -> remove(sender, args);
            case "list" -> {
                if (!permitted(sender, permissionFor("list"))) return true;
                List<String> names = plugin.pages().names();
                if (names.isEmpty()) say(sender, Messages.get("commands.no-pages", "folder", plugin.pages().root()), NamedTextColor.GRAY);
                else Chat.send(sender, Chat.with(Messages.get("commands.pages"), "pages", pageList(names)));
                for (Screens.Wall w : plugin.screens().walls()) {
                    Chat.detail(sender, Messages.get(w.shared ? "commands.screen-shared" : "commands.screen", "name", w.name, "page", w.page,
                            "columns", w.cols, "rows", w.rows, "world", w.topLeft.getWorld().getName(),
                            "x", w.topLeft.getBlockX(), "y", w.topLeft.getBlockY(), "z", w.topLeft.getBlockZ()));
                }
            }
            case "import" -> {
                if (!permitted(sender, permissionFor("import"))) return true;
                if (args.length < 2) return say(sender, Messages.get("commands.import-usage"), NamedTextColor.RED);
                importer.run(sender, args[1]);
            }
            case "reload" -> {
                if (!permitted(sender, permissionFor("reload"))) return true;
                plugin.reload();
                say(sender, Messages.get("commands.reloaded"), NamedTextColor.GREEN);
            }
            default -> help(sender, label);
        }
        return true;
    }

    /** The subcommands /mcgui lists, in order: {@code usage.<name>} is each one's syntax and {@code help.<name>} what it does. */
    private static final List<String> HELP = List.of("open", "close", "place", "remove", "list", "import", "reload",
            "test", "fov", "pointer", "pack", "stats", "clear");

    /** The commands the sender may run, one a line under a heading, as the other ResourcePack AI plugins list theirs. */
    private void help(CommandSender sender, String label) {
        String root = "/" + label.toLowerCase(Locale.ROOT).replaceFirst("^mcgui:", "");
        Platform.send(sender, Chat.heading("MC GUI", Chat.with(Messages.get("commands.help-heading", "version", plugin.getDescription().getVersion()),
                "site", Chat.accent("mcgui.dev").clickEvent(net.kyori.adventure.text.event.ClickEvent.openUrl("https://mcgui.dev/")))));
        for (String sub : HELP) {
            if (!mayRun(sender, sub)) continue;
            Platform.send(sender, Chat.row(root + " " + Messages.get("usage." + sub), Messages.get("help." + sub)));
        }
    }

    /** [pages] by name, in the accent, with commas between: to read, not to click (a page opened from chat has the chat over it). */
    static Component pageList(List<String> pages) {
        var line = Component.text();
        for (int i = 0; i < pages.size(); i++) {
            if (i > 0) line.append(Chat.text(", "));
            line.append(Chat.accent(pages.get(i)));
        }
        return line.build();
    }

    private void open(CommandSender sender, String[] args) {
        if (!permitted(sender, permissionFor("open"))) return;
        if (args.length < 2) {
            say(sender, Messages.get("commands.open-usage"), NamedTextColor.RED);
            return;
        }
        Player target = args.length > 2 ? Bukkit.getPlayerExact(args[2]) : sender instanceof Player p ? p : null;
        if (target == null) {
            say(sender, args.length > 2 ? Messages.get("commands.no-such-player", "player", args[2]) : Messages.get("commands.name-a-player"), NamedTextColor.RED);
            return;
        }
        if (target != sender && !permitted(sender, othersPermissionFor("open"))) return;
        String page = args[1];
        if (!plugin.pages().exists(page)) {
            say(sender, Messages.get("commands.no-such-page-in", "page", page, "folder", plugin.pages().root().getFileName()), NamedTextColor.RED);
            return;
        }
        // Without the pack the page cannot open, and the reason is the player's to read: it is said to them, and the
        // sender opening it for them hears why in their own words.
        java.util.function.Consumer<String> problem = target != sender && !UIFramework.get().hasPack(target)
                ? reason -> {
                    say(target, reason, NamedTextColor.RED);
                    say(sender, ai.resourcepack.ui.framework.platform.Bedrock.is(target)
                            ? Messages.get("commands.target-on-bedrock", "player", target.getName())
                            : Messages.get("commands.target-without-pack", "player", target.getName()), NamedTextColor.RED);
                }
                : reason -> say(sender, reason, NamedTextColor.RED);
        try {
            // A page not loaded yet opens when it has; what goes wrong then is told here too.
            if (!plugin.screens().open(target, page, problem)) {
                say(sender, Messages.get("commands.could-not-open", "page", page), NamedTextColor.RED);
            }
        } catch (IllegalStateException e) {
            problem.accept(e.getMessage());
        }
    }

    private void place(CommandSender sender, String[] args) {
        if (!permitted(sender, permissionFor("place"))) return;
        // From the console (or a script): /mcgui place <page> <cols> <rows> <name> <x> <y> <z> <facing> [world] [shared]
        if (args.length >= 9) {
            placeAt(sender, args);
            return;
        }
        if (!(sender instanceof Player p) || args.length < 2) {
            say(sender, Messages.get("commands.place-usage"), NamedTextColor.RED);
            return;
        }
        String page = args[1];
        if (!plugin.pages().exists(page)) {
            say(sender, Messages.get("commands.no-such-page", "page", page), NamedTextColor.RED);
            return;
        }
        int cols = number(args, 2, 4), rows = number(args, 3, 3);
        String name = args.length > 4 ? args[4] : plugin.pages().normalise(page).replace('/', '-').replace('.', '-') + "-" + (plugin.screens().walls().size() + 1);
        boolean shared = args.length > 5 && args[5].equalsIgnoreCase("shared");
        Block block = p.getTargetBlockExact(16);
        BlockFace face = Platform.targetFace(p, 16);
        if (block == null || face == null || !WALL.contains(face)) {
            say(sender, Messages.get("commands.look-at-a-wall"), NamedTextColor.RED);
            return;
        }
        try {
            plugin.screens().place(name, page, block.getRelative(face).getLocation(), face, cols, rows, shared, 0);
            say(sender, Messages.get("commands.placed", "name", name, "columns", cols, "rows", rows, "page", page), NamedTextColor.GREEN);
        } catch (RuntimeException e) {
            say(sender, Messages.get("commands.not-placed", "error", e.getMessage()), NamedTextColor.RED);
        }
    }

    private void placeAt(CommandSender sender, String[] args) {
        String page = args[1];
        if (!plugin.pages().exists(page)) {
            say(sender, Messages.get("commands.no-such-page", "page", page), NamedTextColor.RED);
            return;
        }
        try {
            int cols = number(args, 2, 4), rows = number(args, 3, 3);
            String name = args[4];
            int x = Integer.parseInt(args[5]), y = Integer.parseInt(args[6]), z = Integer.parseInt(args[7]);
            BlockFace face = BlockFace.valueOf(args[8].toUpperCase(Locale.ROOT));
            if (!WALL.contains(face)) throw new IllegalArgumentException(Messages.get("commands.bad-facing"));
            org.bukkit.World world = args.length > 9 && Bukkit.getWorld(args[9]) != null ? Bukkit.getWorld(args[9])
                    : sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().get(0);
            boolean shared = args[args.length - 1].equalsIgnoreCase("shared");
            plugin.screens().place(name, page, new org.bukkit.Location(world, x, y, z), face, cols, rows, shared, 0);
            say(sender, Messages.get("commands.placed-at", "name", name, "x", x, "y", y, "z", z, "facing", face.name().toLowerCase(Locale.ROOT)), NamedTextColor.GREEN);
        } catch (IllegalArgumentException e) {
            say(sender, Messages.get("commands.not-placed", "error", e.getMessage()), NamedTextColor.RED);
        }
    }

    private void remove(CommandSender sender, String[] args) {
        if (!permitted(sender, permissionFor("remove"))) return;
        String name = args.length > 1 ? args[1] : null;
        if (name == null && sender instanceof Player p) {
            Block block = p.getTargetBlockExact(16);
            BlockFace face = Platform.targetFace(p, 16);
            if (block != null && face != null) {
                Screens.Wall w = plugin.screens().wallAt(block.getRelative(face).getLocation());
                if (w == null) w = plugin.screens().wallAt(block.getLocation());
                if (w != null) name = w.name;
            }
        }
        if (name == null) {
            say(sender, Messages.get("commands.remove-usage"), NamedTextColor.RED);
            return;
        }
        say(sender, Messages.get(plugin.screens().remove(name) ? "commands.removed" : "commands.no-such-screen", "name", name), NamedTextColor.GRAY);
    }

    private static int number(String[] args, int i, int fallback) {
        try {
            return args.length > i ? Math.max(1, Math.min(16, Integer.parseInt(args[i]))) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        // Only what the sender may run is offered.
        if (args.length == 1) {
            List<String> subs = new ArrayList<>();
            for (String sub : List.of("open", "close", "place", "remove", "list", "reload", "import")) if (mayRun(sender, sub)) subs.add(sub);
            subs.addAll(framework.onTabComplete(sender, command, label, args));
            return filter(subs, args[0]);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (FrameworkCommand.SUBCOMMANDS.contains(sub)) return framework.onTabComplete(sender, command, label, args);
        if (!mayRun(sender, sub)) return List.of();
        boolean playerArg = (args.length == 3 && sub.equals("open")) || (args.length == 2 && sub.equals("close"));
        if (playerArg && !sender.hasPermission(othersPermissionFor(sub))) {
            // Somebody who may act only on themselves is offered their own name, not the server's.
            return sender instanceof Player self ? filter(List.of(self.getName()), args[args.length - 1]) : List.of();
        }
        if (args.length == 2 && (sub.equals("open") || sub.equals("place"))) return filter(plugin.pages().names(), args[1]);
        if (args.length == 2 && sub.equals("remove")) {
            List<String> names = new ArrayList<>();
            for (Screens.Wall w : plugin.screens().walls()) names.add(w.name);
            return filter(names, args[1]);
        }
        if ((args.length == 3 && sub.equals("open")) || (args.length == 2 && sub.equals("close"))) {
            List<String> names = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) names.add(p.getName());
            return filter(names, args[args.length - 1]);
        }
        if (args.length == 6 && sub.equals("place")) return filter(List.of("shared"), args[5]);
        return List.of();
    }

    private static List<String> filter(List<String> options, String prefix) {
        List<String> out = new ArrayList<>();
        for (String o : options) if (o.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))) out.add(o);
        return out;
    }
}
