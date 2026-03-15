import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * ChatServer: Main server process.
 *
 * OS CONCEPTS SHOWN:
 * - IPC via TCP sockets (ServerSocket / Socket).
 * - Multi-threading: thread-per-client model.
 * - Concurrency control: synchronized list and synchronized blocks.
 * - Thread lifecycle: creation, execution, and termination of handler threads.
 */
public class ChatServer {

    private static final long AWAY_THRESHOLD_MS = 60_000L;
    private static final long PRESENCE_SCAN_INTERVAL_MS = 10_000L;
    private static final int DEFAULT_PORT = 12345;
    private static final long SERVER_INFO_INTERVAL_MS = 2_000L;

    // Shared resource among multiple threads (all client handlers).
    private final List<ClientHandler> clients =
            Collections.synchronizedList(new ArrayList<>());

    private final ScheduledExecutorService presenceScheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "presence-monitor");
                t.setDaemon(true);
                return t;
            });
    private final ScheduledExecutorService serverInfoScheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "server-info-publisher");
                t.setDaemon(true);
                return t;
            });

    private ServerSocket serverSocket;
    private final String serverId = UUID.randomUUID().toString();
    private final Path serverInfoDir = Paths.get(System.getProperty("user.home"), ".chat-application", "servers");
    private Path serverInfoFile;
    private int activePort = DEFAULT_PORT;
    private String serverDisplayName = "ChatServer";

    // Simple server statistics, updated under synchronization.
    private int totalConnections = 0;
    private int totalMessages = 0;

    /**
     * Starts the chat server on the given port.
     */
    public void start(int port) {
        try {
            serverSocket = new ServerSocket(port);
            activePort = serverSocket.getLocalPort();
            serverDisplayName = "ChatServer-" + activePort;
            System.out.println("Chat server started on port " + activePort);
            System.out.println("Clients can connect using host and port: localhost:" + activePort);
            startServerInfoPublishing();

            presenceScheduler.scheduleAtFixedRate(
                    this::refreshAwayStatuses,
                    PRESENCE_SCAN_INTERVAL_MS,
                    PRESENCE_SCAN_INTERVAL_MS,
                    TimeUnit.MILLISECONDS
            );

            while (true) {
                try {
                    Socket clientSocket = serverSocket.accept();

                    System.out.println("New client connected from " +
                            clientSocket.getRemoteSocketAddress());

                    // ClientHandler registers itself after handshake via registerClient().
                    ClientHandler handler = new ClientHandler(clientSocket, this);

                    Thread t = new Thread(handler);
                    t.start();

                } catch (SocketException e) {
                    System.err.println("Server socket closed or error in accept: " + e.getMessage());
                    break;
                } catch (IOException e) {
                    System.err.println("Error accepting client connection: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            System.err.println("Could not start server on port " + port + ": " + e.getMessage());
        } finally {
            presenceScheduler.shutdownNow();
            serverInfoScheduler.shutdownNow();
            deleteServerInfoFileQuietly();
            if (serverSocket != null && !serverSocket.isClosed()) {
                try {
                    serverSocket.close();
                } catch (IOException e) {
                    System.err.println("Error closing server socket: " + e.getMessage());
                }
            }
        }
    }

    /**
     * Registers a client after successful handshake and ensures a unique username.
     */
    public String registerClient(ClientHandler clientHandler) {
        synchronized (clients) {
            String baseName = sanitizeUsername(clientHandler.getClientName());
            String uniqueName = baseName;
            int suffix = 2;
            while (containsUsernameLocked(uniqueName)) {
                uniqueName = baseName + suffix;
                suffix++;
            }

            clientHandler.setClientName(uniqueName);
            clients.add(clientHandler);
            totalConnections++;
            return uniqueName;
        }
    }

    /**
     * Broadcasts a raw protocol line to all clients except the sender.
     */
    public void broadcast(String message, ClientHandler sender) {
        for (ClientHandler client : snapshotClients()) {
            if (client != sender) {
                client.sendMessage(message);
            }
        }
    }

    /**
     * Broadcasts a system message to all connected clients.
     */
    public void broadcastSystemMessage(String systemText) {
        String line = "SYS:" + systemText;
        for (ClientHandler client : snapshotClients()) {
            client.sendMessage(line);
        }
    }

    /**
     * Broadcasts a chat message to all connected clients in legacy format.
     */
    public void broadcastChatMessage(String senderName, String message) {
        broadcastChatMessage(senderName, message, null);
    }

    /**
     * Broadcasts a chat message with optional message id for delivery tracking.
     */
    public void broadcastChatMessage(String senderName, String message, String messageId) {
        synchronized (clients) {
            totalMessages++;
        }

        String payload;
        if (messageId != null && !messageId.isBlank()) {
            payload = "MSGID:" + messageId + ":" + senderName + ":" + message;
        } else {
            payload = "MSG:" + senderName + ":" + message;
        }

        for (ClientHandler client : snapshotClients()) {
            client.sendMessage(payload);
        }
    }

    /**
     * Sends a private message to one user.
     *
     * @return true if target user exists and message sent, false otherwise.
     */
    public boolean sendPrivateMessage(String fromUser, String targetUser, String message) {
        ClientHandler target = null;
        for (ClientHandler client : snapshotClients()) {
            if (client.getClientName().equalsIgnoreCase(targetUser)) {
                target = client;
                break;
            }
        }

        if (target == null) {
            return false;
        }

        target.sendMessage("PRIV:" + fromUser + ":" + message);
        return true;
    }

    /**
     * Broadcasts the active user list in protocol format: USERLIST:[a,b,c]
     */
    public void broadcastUserList() {
        List<ClientHandler> snapshot = snapshotClients();
        StringJoiner joiner = new StringJoiner(",");
        for (ClientHandler client : snapshot) {
            joiner.add(client.getClientName());
        }

        String payload = "USERLIST:[" + joiner + "]";
        for (ClientHandler client : snapshot) {
            client.sendMessage(payload);
        }
    }

    /**
     * Broadcast typing indicators to all users except the typing sender.
     */
    public void broadcastTyping(String username, boolean isTyping, ClientHandler sender) {
        String payload = "TYPING:" + username + ":" + (isTyping ? "1" : "0");
        for (ClientHandler client : snapshotClients()) {
            if (client != sender) {
                client.sendMessage(payload);
            }
        }
    }

    /**
     * Broadcast user presence state (Online/Away/Offline).
     */
    public void broadcastPresence(String username, String status) {
        String payload = "PRESENCE:" + username + ":" + status;
        for (ClientHandler client : snapshotClients()) {
            client.sendMessage(payload);
        }
    }

    /**
     * Broadcast last-seen timestamp for a user in epoch milliseconds.
     */
    public void broadcastLastSeen(String username, long epochMs) {
        String payload = "LASTSEEN:" + username + ":" + epochMs;
        for (ClientHandler client : snapshotClients()) {
            client.sendMessage(payload);
        }
    }

    /**
     * Broadcast a full presence snapshot to all clients.
     */
    public void broadcastPresenceSnapshot() {
        List<ClientHandler> snapshot = snapshotClients();
        for (ClientHandler recipient : snapshot) {
            for (ClientHandler user : snapshot) {
                recipient.sendMessage("PRESENCE:" + user.getClientName() + ":" + user.getPresenceStatus());
            }
        }
    }

    /**
     * Removes a client from the active clients list.
     */
    public void removeClient(ClientHandler clientHandler) {
        synchronized (clients) {
            clients.remove(clientHandler);
        }
    }

    public int getTotalMessages() {
        synchronized (clients) {
            return totalMessages;
        }
    }

    public int getTotalConnections() {
        synchronized (clients) {
            return totalConnections;
        }
    }

    public int getCurrentClientCount() {
        synchronized (clients) {
            return clients.size();
        }
    }

    private List<ClientHandler> snapshotClients() {
        synchronized (clients) {
            return new ArrayList<>(clients);
        }
    }

    private boolean containsUsernameLocked(String username) {
        String candidate = username.toLowerCase(Locale.ROOT);
        for (ClientHandler client : clients) {
            if (client.getClientName().toLowerCase(Locale.ROOT).equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    private String sanitizeUsername(String name) {
        if (name == null) {
            return "Anonymous";
        }
        String cleaned = name
                .replace(":", "")
                .replace("[", "")
                .replace("]", "")
                .replace("\n", "")
                .replace("\r", "")
                .trim();
        if (cleaned.isEmpty()) {
            return "Anonymous";
        }
        if (cleaned.length() > 20) {
            return cleaned.substring(0, 20);
        }
        return cleaned;
    }

    private void refreshAwayStatuses() {
        long now = System.currentTimeMillis();
        for (ClientHandler client : snapshotClients()) {
            if (client.markAwayIfIdle(now, AWAY_THRESHOLD_MS)) {
                broadcastPresence(client.getClientName(), "Away");
                broadcastTyping(client.getClientName(), false, client);
            }
        }
    }

    private void startServerInfoPublishing() {
        try {
            Files.createDirectories(serverInfoDir);
            serverInfoFile = serverInfoDir.resolve("server-" + serverId + ".info");
            publishServerInfo();
            serverInfoScheduler.scheduleAtFixedRate(
                    this::publishServerInfo,
                    SERVER_INFO_INTERVAL_MS,
                    SERVER_INFO_INTERVAL_MS,
                    TimeUnit.MILLISECONDS
            );
        } catch (IOException e) {
            System.err.println("Unable to initialize server discovery info: " + e.getMessage());
        }
    }

    private void publishServerInfo() {
        if (serverInfoFile == null) {
            return;
        }
        String payload = "id=" + serverId + System.lineSeparator()
                + "name=" + serverDisplayName + System.lineSeparator()
                + "host=localhost" + System.lineSeparator()
                + "port=" + activePort + System.lineSeparator()
                + "lastSeen=" + System.currentTimeMillis() + System.lineSeparator();
        try {
            Files.writeString(
                    serverInfoFile,
                    payload,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE
            );
        } catch (IOException ignored) {
        }
    }

    private void deleteServerInfoFileQuietly() {
        if (serverInfoFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(serverInfoFile);
        } catch (IOException ignored) {
        }
    }

    public static void main(String[] args) {
        if (containsHelpFlag(args)) {
            printUsage();
            return;
        }

        Integer portFromArgs = parsePortFromArgs(args);
        int port = portFromArgs != null ? portFromArgs : promptForPort(DEFAULT_PORT);

        if (!isValidPort(port)) {
            System.err.println("Invalid port: " + port + ". Expected 0 (auto) or 1-65535.");
            return;
        }
        ChatServer server = new ChatServer();
        server.start(port);
    }

    private static boolean containsHelpFlag(String[] args) {
        for (String arg : args) {
            if ("--help".equalsIgnoreCase(arg) || "-help".equalsIgnoreCase(arg) || "-h".equalsIgnoreCase(arg)) {
                return true;
            }
        }
        return false;
    }

    private static Integer parsePortFromArgs(String[] args) {
        Integer positionalPort = null;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];

            if ("--port".equalsIgnoreCase(arg) || "-p".equalsIgnoreCase(arg)) {
                if (i + 1 >= args.length) {
                    System.err.println("Missing value after " + arg + ". Falling back to prompt/default.");
                    return null;
                }
                return parsePortValue(args[++i], null);
            }

            if (arg.toLowerCase(Locale.ROOT).startsWith("--port=")) {
                String value = arg.substring("--port=".length());
                return parsePortValue(value, null);
            }

            if (!arg.startsWith("-") && positionalPort == null) {
                positionalPort = parsePortValue(arg, null);
            }
        }
        return positionalPort;
    }

    private static int promptForPort(int fallbackPort) {
        System.out.print("Enter server port (1-65535, or 0 for auto) [" + fallbackPort + "]: ");
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        try {
            String line = reader.readLine();
            if (line == null || line.trim().isEmpty()) {
                return fallbackPort;
            }
            Integer parsed = parsePortValue(line.trim(), null);
            if (parsed == null) {
                System.out.println("Invalid input. Using default port " + fallbackPort + ".");
                return fallbackPort;
            }
            return parsed;
        } catch (IOException ignored) {
            return fallbackPort;
        }
    }

    private static Integer parsePortValue(String value, Integer fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            if (fallback != null) {
                return fallback;
            }
            return null;
        }
    }

    private static boolean isValidPort(int port) {
        return port == 0 || (port >= 1 && port <= 65535);
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  java ChatServer [port]");
        System.out.println("  java ChatServer --port <port>");
        System.out.println("  java ChatServer --port=12345");
        System.out.println("");
        System.out.println("Port:");
        System.out.println("  1-65535  -> explicit port");
        System.out.println("  0        -> auto-assign an available port");
    }
}
