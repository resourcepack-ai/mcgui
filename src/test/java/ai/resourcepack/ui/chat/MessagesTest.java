package ai.resourcepack.ui.chat;

import ai.resourcepack.common.text.MessagesAudit;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MessagesTest {

    @Test
    void theCodeAndMessagesYmlAgree() throws Exception {
        assertEquals(List.of(), MessagesAudit.of(Path.of("src/main/java"))
                .within("console")
                .built("usage.", "help.", "console.merge-into-", "console.not-stopped-", "console.view-failed-", "console.wall-failed-")
                // Filled in with components (Chat.with), or one of two that share their values.
                .filledElsewhere("commands.pages", "commands.help-heading", "import.open-it", "update.notice")
                .problems());
    }

    @Test
    void componentsGoWhereTheMessageHasThem() {
        Component said = Chat.with("Open it with {command}, or {what}.", "command", Chat.command("/mcgui open menu"));
        assertEquals("Open it with /mcgui open menu, or {what}.", plain(said));
    }

    @Test
    void anApostropheIsNotAQuote() {
        Component said = Chat.words("That isn't 'menu': it's another player's.", TextColor.color(0xFFFFFF));
        assertEquals("That isn't menu: it's another player's.", plain(said));
    }

    private static String plain(Component said) {
        return PlainTextComponentSerializer.plainText().serialize(said);
    }
}
