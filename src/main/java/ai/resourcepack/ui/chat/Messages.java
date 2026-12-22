package ai.resourcepack.ui.chat;

import ai.resourcepack.common.text.MessagesFile;

import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Every word MC GUI says, out of {@code messages.yml} and nowhere in the code; a line the server's copy does not have
 * is the English one from the jar. They are plain text: {@link Chat} colors them as it sends them.
 */
public final class Messages {
    private Messages() {}

    /** Reads the messages.yml in [folder], on start and on /mcgui reload. [problem] hears what is wrong with it. */
    public static void load(Path folder, Consumer<String> problem) {
        ai.resourcepack.common.text.Messages.format(UnaryOperator.identity(), UnaryOperator.identity());
        MessagesFile.load(folder, problem);
    }

    /** A message by its whole key, its placeholders filled in: each one's name, then its value. */
    public static String get(String key, Object... values) {
        return ai.resourcepack.common.text.Messages.get(key, values);
    }

    /** A line for the console, or a piece of one. */
    public static String console(String key, Object... values) {
        return get("console." + key, values);
    }

    /** [value] with [digits] after the point, for a placeholder. */
    public static String fixed(double value, int digits) {
        return String.format(java.util.Locale.ROOT, "%." + digits + "f", value);
    }
}
