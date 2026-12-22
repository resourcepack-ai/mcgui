package ai.resourcepack.ui.framework;

import ai.resourcepack.ui.chat.Messages;
import ai.resourcepack.ui.framework.platform.Platform;
import ai.resourcepack.ui.framework.api.Canvas;
import ai.resourcepack.ui.framework.api.Click;
import ai.resourcepack.ui.framework.api.HoverLayers;
import ai.resourcepack.ui.framework.api.Pointer;
import ai.resourcepack.ui.framework.api.View;
import ai.resourcepack.ui.framework.api.ViewContent;
import ai.resourcepack.ui.framework.api.ViewOptions;
import ai.resourcepack.ui.framework.api.WallContent;
import ai.resourcepack.ui.framework.api.WallScreen;
import ai.resourcepack.ui.framework.world.MapWall;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The framework's part of /ui: test wall [cols] [rows] · test view [cols] [rows] · fov &lt;degrees&gt; · pointer [speed] · pack · stats · clear
 *
 * <p>The test picture is drawn with plain Java2D: a gradient, some text and one button that lights up
 * under the pointer and counts clicks. It is how to see the engine working without any other plugin.
 *
 * <p>Each subcommand checks its own node, {@code mcgui.<subcommand>}, and one pointed at another
 * player also needs {@code mcgui.<subcommand>.others}. {@code mcgui.admin} is only a parent in
 * {@code plugin.yml} that grants them all; nothing here checks it.
 */
public final class FrameworkCommand implements TabExecutor {
    private final Framework plugin;
    private final List<WallScreen> testWalls = new ArrayList<>();

    /** Every subcommand, in the order help and tab completion list them. */
    public static final List<String> SUBCOMMANDS = List.of("test", "fov", "pointer", "pack", "stats", "clear", "debug");

    public FrameworkCommand(Framework plugin) {
        this.plugin = plugin;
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

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (SUBCOMMANDS.contains(sub) && !permitted(sender, permissionFor(sub))) return true;
        switch (sub) {
            case "test" -> test(sender, args);
            case "fov" -> {
                if (!(sender instanceof Player p)) return say(sender, Messages.get("commands.fov-players-only"), NamedTextColor.RED);
                if (args.length < 2) return say(sender, Messages.get("commands.fov-is", "degrees", plugin.views().fovOf(p)), NamedTextColor.GRAY);
                try {
                    int fov = Integer.parseInt(args[1]);
                    if (fov < 30 || fov > 110) throw new NumberFormatException();
                    plugin.views().setFov(p, fov);
                    say(sender, Messages.get("commands.fov-set", "degrees", fov), NamedTextColor.GREEN);
                } catch (NumberFormatException e) {
                    say(sender, Messages.get("commands.fov-range"), NamedTextColor.RED);
                }
            }
            case "pointer" -> pointer(sender, args);
            case "pack" -> {
                if (sender instanceof Player p && plugin.pack() != null) plugin.pack().send(p);
            }
            case "debug" -> debug(sender, args);
            case "clear" -> {
                testWalls.forEach(WallScreen::remove);
                say(sender, Messages.get("commands.test-walls-removed", "count", testWalls.size()), NamedTextColor.GREEN);
                testWalls.clear();
            }
            default -> say(sender, Messages.get("commands.framework-usage"), NamedTextColor.GRAY);
        }
        return true;
    }

    /** /mcgui pointer [speed]: how fast the pointer moves in your views, as a multiple of the server's speed. */
    private void pointer(CommandSender sender, String[] args) {
        if (!(sender instanceof Player p)) {
            say(sender, Messages.get("commands.pointer-players-only"), NamedTextColor.RED);
            return;
        }
        if (args.length < 2) {
            double sensitivity = plugin.views().sensitivityOf(p);
            String read = Double.isNaN(sensitivity) ? Messages.get("commands.sensitivity-unknown")
                    : Messages.get("commands.sensitivity", "percent", Math.round(sensitivity * 200));
            say(sender, Messages.get("commands.pointer-is",
                    "speed", Messages.fixed(plugin.views().pointerSpeedOf(p), 2), "sensitivity", read), NamedTextColor.GRAY);
            return;
        }
        try {
            double speed = Double.parseDouble(args[1]);
            if (!(speed >= 0.25 && speed <= 4)) throw new NumberFormatException();
            plugin.views().setPointerSpeed(p, speed);
            say(sender, Messages.get("commands.pointer-set", "speed", Messages.fixed(speed, 2)), NamedTextColor.GREEN);
        } catch (NumberFormatException e) {
            say(sender, Messages.get("commands.pointer-range"), NamedTextColor.RED);
        }
    }

    private void test(CommandSender sender, String[] args) {
        // A fifth argument names the player, so the console (and a test harness) can run it.
        Player p = args.length > 4 ? org.bukkit.Bukkit.getPlayerExact(args[4]) : sender instanceof Player self ? self : null;
        if (p == null) {
            say(sender, Messages.get("commands.test-usage"), NamedTextColor.RED);
            return;
        }
        if (p != sender && !permitted(sender, othersPermissionFor("test"))) return;
        boolean view = args.length > 1 && args[1].equalsIgnoreCase("view");
        int cols = parse(args, 2, view ? 8 : 4), rows = parse(args, 3, view ? 5 : 3);
        Demo demo = new Demo(plugin.canvas(cols, rows));
        if (view) {
            try {
                plugin.openView(p, demo, ViewOptions.DEFAULT);
            } catch (IllegalStateException e) {
                say(sender, e.getMessage(), NamedTextColor.RED);
            }
            return;
        }
        Block block = p.getTargetBlockExact(12);
        BlockFace face = Platform.targetFace(p, 12);
        if (block == null || face == null || !MapWall.HORIZONTAL.contains(face)) {
            say(sender, Messages.get("commands.look-at-a-wall"), NamedTextColor.RED);
            return;
        }
        testWalls.add(plugin.placeWall(block.getRelative(face).getLocation(), face, cols, rows, demo));
        say(sender, Messages.get("commands.test-placed", "columns", cols, "rows", rows), NamedTextColor.GREEN);
    }

    /**
     * /mcgui debug &lt;player&gt; point &lt;x&gt; &lt;y&gt; | click [right] | scroll &lt;notches&gt; | speed | layer
     * &lt;left&gt; &lt;top&gt; &lt;right&gt; &lt;bottom&gt; [rrggbb] | layer clear | close: drive a player's view from the
     * console, for testing without anybody at the mouse. A debug layer is a block of colour over that rectangle that
     * their client shows while its pointer is in it. /mcgui debug &lt;player&gt; trace on|off: a line in the log for
     * each page or view they open, saying where its time went (OpenTrace); needs no open view.
     */
    private void debug(CommandSender sender, String[] args) {
        Player p = args.length > 1 ? org.bukkit.Bukkit.getPlayerExact(args[1]) : null;
        if (p != null && args.length > 2 && args[2].equalsIgnoreCase("trace")) {
            if (p != sender && !permitted(sender, othersPermissionFor("debug"))) return;
            boolean on = args.length > 3 ? args[3].equalsIgnoreCase("on") : !OpenTrace.traced(p.getUniqueId());
            OpenTrace.trace(p.getUniqueId(), on);
            say(sender, Messages.get(on ? "debug.trace-on" : "debug.trace-off", "player", p.getName()), NamedTextColor.GRAY);
            return;
        }
        View view = p == null ? null : plugin.viewOf(p);
        if (view == null || args.length < 3) {
            say(sender, Messages.get("debug.usage"), NamedTextColor.RED);
            return;
        }
        if (p != sender && !permitted(sender, othersPermissionFor("debug"))) return;
        switch (args[2].toLowerCase(Locale.ROOT)) {
            case "point" -> plugin.views().debugPoint(p, parse(args, 3, 0, 1 << 14), parse(args, 4, 0, 1 << 14));
            case "click" -> view.content().click(view, view.pointerX(), view.pointerY(), args.length > 3 ? Click.RIGHT : Click.LEFT);
            case "scroll" -> view.content().scroll(view, view.pointerX(), view.pointerY(), parse(args, 3, 1, 64));
            case "speed" -> say(sender, plugin.views().pointerSpeedReport(p), NamedTextColor.GRAY);
            case "close" -> view.close();
            case "layer" -> say(sender, debugLayer(view, args), NamedTextColor.GRAY);
            default -> say(sender, Messages.get("debug.choices"), NamedTextColor.RED);
        }
        say(sender, Messages.get("debug.pointer", "x", view.pointerX(), "y", view.pointerY(), "shown", view.shown()), NamedTextColor.GRAY);
    }

    private static String debugLayer(View view, String[] args) {
        HoverLayers layers = view.layers();
        if (layers == null) return Messages.get("debug.no-layers");
        if (args.length > 3 && args[3].equalsIgnoreCase("clear")) {
            layers.clear();
            return Messages.get("debug.layers-cleared");
        }
        if (args.length < 7) return Messages.get("debug.layer-usage");
        int l = parse(args, 3, 0, 1 << 16) & ~1, t = parse(args, 4, 0, 1 << 16) & ~1;
        int r = (parse(args, 5, 0, 1 << 16) + 1) & ~1, b = (parse(args, 6, 0, 1 << 16) + 1) & ~1;
        if (r <= l || b <= t) return Messages.get("debug.empty-rectangle");
        int rgb;
        try {
            rgb = args.length > 7 ? Integer.parseInt(args[7], 16) : 0xFF3030;
        } catch (NumberFormatException e) {
            return Messages.get("debug.not-a-color", "text", args[7]);
        }
        int[] px = new int[(r - l) * (b - t)];
        java.util.Arrays.fill(px, 0xFF000000 | rgb);
        boolean ok = layers.arm("debug " + l + "," + t, new int[]{l, t, r, b}, null, 1, layers.prepare(px, l, t, r - l, b - t, () -> false));
        return ok ? Messages.get("debug.layer-armed", "left", l, "top", t, "right", r, "bottom", b, "used", layers.used(), "all", layers.capacity())
                : Messages.get("debug.layers-full", "used", layers.used(), "all", layers.capacity());
    }

    private static int parse(String[] args, int i, int fallback, int max) {
        try {
            return args.length > i ? Math.max(-max, Math.min(max, Integer.parseInt(args[i]))) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int parse(String[] args, int i, int fallback) {
        try {
            return args.length > i ? Math.max(1, Math.min(16, Integer.parseInt(args[i]))) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean say(CommandSender sender, String text, NamedTextColor color) {
        return ai.resourcepack.ui.chat.Chat.say(sender, text, color);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        // Only what the sender may run is offered.
        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            for (String sub : SUBCOMMANDS) {
                if (sender.hasPermission(permissionFor(sub)) && sub.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(sub);
            }
            return out;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("test") && sender.hasPermission(permissionFor("test"))) return List.of("wall", "view");
        return List.of();
    }

    /** The test picture: shared by every viewer, so one player's hover shows for everyone. */
    private static final class Demo implements WallContent, ViewContent {
        private final Canvas canvas;
        private final Rectangle button;
        private boolean hover;
        private int clicks;

        Demo(Canvas canvas) {
            this.canvas = canvas;
            int w = canvas.width(), h = canvas.height();
            button = new Rectangle(w / 2 - w / 6, h * 3 / 5, w / 3, h / 7);
            draw();
        }

        private void draw() {
            int w = canvas.width(), h = canvas.height();
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setPaint(new GradientPaint(0, 0, new Color(0x1E3A8A), w, h, new Color(0x9333EA)));
            g.fillRect(0, 0, w, h);
            // A strip of pure hues to judge the colour encoding by.
            for (int x = 0; x < w; x++) {
                g.setColor(Color.getHSBColor(x / (float) w, 1f, 1f));
                g.fillRect(x, h / 3, 1, h / 20);
            }
            g.setColor(Color.WHITE);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, h / 9));
            centre(g, "MC GUI", w / 2, h / 4);
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, h / 22));
            centre(g, Messages.get("test.size", "columns", canvas.cols(), "rows", canvas.rows(), "width", w, "height", h), w / 2, h / 2);
            g.setColor(hover ? new Color(0x22C55E) : new Color(0x16A34A));
            g.fillRoundRect(button.x, button.y, button.width, button.height, h / 30, h / 30);
            g.setColor(Color.WHITE);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, h / 20));
            centre(g, clicks == 0 ? Messages.get("test.click-me") : Messages.get("test.clicked", "count", clicks), button.x + button.width / 2, button.y + button.height / 2 + h / 60);
            g.dispose();
            canvas.draw(img, 0, 0);
        }

        private static void centre(Graphics2D g, String text, int x, int y) {
            g.drawString(text, x - g.getFontMetrics().stringWidth(text) / 2, y);
        }

        private void hover(boolean now) {
            if (now == hover) return;
            hover = now;
            draw();
        }

        @Override public Canvas canvas(Player viewer) { return canvas; }
        @Override public Canvas canvas() { return canvas; }
        @Override public void look(Player viewer, int x, int y) { hover(button.contains(x, y)); }
        @Override public void lookAway(Player viewer) { hover(false); }

        @Override
        public void click(Player viewer, int x, int y, Click click) {
            if (!button.contains(x, y)) return;
            clicks++;
            draw();
        }

        @Override
        public void pointer(View view, int x, int y) {
            boolean on = button.contains(x, y);
            view.pointer(on ? Pointer.HAND : Pointer.ARROW);
            hover(on);
        }

        @Override
        public void click(View view, int x, int y, Click click) {
            click(view.player(), x, y, click);
        }
    }
}
