package dev.kagent.examples.quarkus.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

/** Runs in Quarkus because the message JSON codec is a Quarkus bean. */
@QuarkusTest
class FileChatMemoryStoreTest {

    @Inject
    FileChatMemoryStore store;

    @Test
    void messagesComeBackFromDisk() {
        String id = "test-" + UUID.randomUUID();
        try {
            store.updateMessages(id, List.of(UserMessage.from("my colour is teal"), AiMessage.from("noted")));
            List<ChatMessage> loaded = store.getMessages(id);
            assertEquals(2, loaded.size());
            assertEquals("noted", ((AiMessage) loaded.get(1)).text());
        } finally {
            store.deleteMessages(id);
        }
    }

    @Test
    void anUnknownConversationIsEmpty() {
        assertTrue(store.getMessages("nobody-" + UUID.randomUUID()).isEmpty());
    }

    @Test
    void aConversationIdCannotChooseThePath() {
        // Characters that are not safe in a file name become "_", so this stays inside the memory directory.
        store.updateMessages("../../evil", List.of(UserMessage.from("x")));
        try {
            assertEquals(1, store.getMessages(".._.._evil").size());
        } finally {
            store.deleteMessages("../../evil");
        }
    }
}
