package dev.kagent.examples.quarkus.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Keeps each conversation on disk, one JSON file per conversation id.
 *
 * <p>Substrate snapshots the whole actor, so the JVM's own memory would survive a suspend. This
 * store keeps the conversation on the durable {@code /data} volume as well, which is what survives
 * when the actor is rebuilt rather than resumed, and it makes the conversation easy to inspect.
 * Quarkus LangChain4j finds a {@link ChatMemoryStore} bean and uses it for chat memory.
 */
@ApplicationScoped
public class FileChatMemoryStore implements ChatMemoryStore {

    private final Path dir;

    FileChatMemoryStore(@ConfigProperty(name = "agent.data-dir") String dataDir) throws IOException {
        this.dir = Files.createDirectories(Path.of(dataDir).toAbsolutePath().normalize().resolve("memory"));
    }

    @Override
    public List<ChatMessage> getMessages(Object memoryId) {
        Path file = file(memoryId);
        if (!Files.exists(file)) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(ChatMessageDeserializer.messagesFromJson(Files.readString(file, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void updateMessages(Object memoryId, List<ChatMessage> messages) {
        Path file = file(memoryId);
        try {
            // Write to a temporary file and rename, so a suspend never leaves half a file behind.
            Path tmp = Files.createTempFile(dir, "memory-", ".tmp");
            Files.writeString(tmp, ChatMessageSerializer.messagesToJson(messages), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void deleteMessages(Object memoryId) {
        try {
            Files.deleteIfExists(file(memoryId));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path file(Object memoryId) {
        // The id comes from a caller. Keep only characters that are safe in a file name.
        return dir.resolve(memoryId.toString().replaceAll("[^A-Za-z0-9._-]", "_") + ".json");
    }
}
