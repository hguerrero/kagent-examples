package dev.kagent.examples.quarkus.agent;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Stream;

import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The tools the model can call: a small workspace directory, a description of where the agent runs,
 * and one HTTP fetch, which is there to show what a sandbox does to network access.
 *
 * <p>On your laptop the workspace is {@code target/agent-data/workspace}. In a Substrate actor it is
 * {@code /data/workspace}, on the durable volume, so files survive a suspend.
 */
@ApplicationScoped
public class AgentTools {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private final Path workspace;

    AgentTools(@ConfigProperty(name = "agent.data-dir") String dataDir) throws IOException {
        this.workspace = Files.createDirectories(Path.of(dataDir).toAbsolutePath().normalize().resolve("workspace"));
    }

    @Tool("Write a text file in the workspace. Replaces the file if it exists. Use a plain file name such as notes.txt.")
    public String writeFile(String name, String content) throws IOException {
        Files.writeString(resolve(name), content, StandardCharsets.UTF_8);
        return "wrote " + content.length() + " characters to " + name;
    }

    @Tool("Read a text file from the workspace.")
    public String readFile(String name) throws IOException {
        Path file = resolve(name);
        return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "no such file: " + name;
    }

    @Tool("List the files in the workspace.")
    public String listFiles() throws IOException {
        try (Stream<Path> files = Files.list(workspace)) {
            String names = String.join("\n", files.map(p -> p.getFileName().toString()).sorted().toList());
            return names.isEmpty() ? "the workspace is empty" : names;
        }
    }

    @Tool("Describe where this agent is running: host name, operating system, user, and workspace path.")
    public String runtimeInfo() throws IOException {
        return "host=" + InetAddress.getLocalHost().getHostName()
                + ", os=" + System.getProperty("os.name") + " " + System.getProperty("os.arch")
                + ", java=" + System.getProperty("java.version")
                + ", user=" + System.getProperty("user.name")
                + ", workspace=" + workspace;
    }

    @Tool("Fetch a web page with an HTTP GET and return the status and the first part of the body.")
    public String fetchUrl(String url) {
        try {
            HttpResponse<String> response = HTTP.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            String body = response.body();
            return "HTTP " + response.statusCode() + "\n" + (body.length() > 1500 ? body.substring(0, 1500) + "..." : body);
        } catch (IOException | IllegalArgumentException e) {
            return "request failed: " + e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "request interrupted";
        }
    }

    /** Keeps the model inside the workspace: no separators, no "..", no absolute paths. */
    private Path resolve(String name) {
        Path file = workspace.resolve(name).normalize();
        if (!file.getParent().equals(workspace)) {
            throw new IllegalArgumentException("files must be directly in the workspace: " + name);
        }
        return file;
    }
}
