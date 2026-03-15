import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.net.SocketException;

/**
 * ClientHandler: Represents one client connection on the server side.
 *
 * OS CONCEPTS SHOWN:
 * - Per-client thread for concurrent handling.
 * - Blocking I/O in each thread (readLine).
 * - Synchronization via ChatServer methods when accessing shared structures.
 * - Thread lifecycle: run loop, graceful exit on disconnect.
 */
public class ClientHandler implements Runnable {

    private final Socket clientSocket;
    private final ChatServer server;
    private final Object outLock = new Object();

    private BufferedReader in;
    private PrintWriter out;
    private String clientName = "Anonymous";

    private volatile boolean registered = false;
    private volatile boolean away = false;
    private volatile boolean typing = false;
    private volatile long lastActivityMs = System.currentTimeMillis();

    // OS CONCEPT: Per-client rate limiting using time window counters.
    private static final long RATE_WINDOW_MS = 1000; // 1 second window
    private static final int MAX_MESSAGES_PER_WINDOW = 5;
    private long windowStartMs = 0L;
    private int messagesThisWindow = 0;

    public ClientHandler(Socket clientSocket, ChatServer server) {
        this.clientSocket = clientSocket;
        this.server = server;
    }

    // Expose the current client name to the server so it can build USERLIST updates.
    public String getClientName() {
        return clientName;
    }

    public void setClientName(String name) {
        this.clientName = name;
    }

    public String getPresenceStatus() {
        return away ? "Away" : "Online";
    }

    /**
     * Called by server presence monitor.
     */
    public boolean markAwayIfIdle(long now, long thresholdMs) {
        if (!registered || away) {
            return false;
        }
        if (now - lastActivityMs < thresholdMs) {
            return false;
        }
        away = true;
        typing = false;
        return true;
    }

    /**
     * OS CONCEPT: Thread entry point.
     * Each ClientHandler runs in its own thread, independently handling
     * the I/O for a single client.
     */
    @Override
    public void run() {
        try {
            // OS CONCEPT: Establishing user-level buffered streams on top of the OS socket.
            in = new BufferedReader(new InputStreamReader(clientSocket.getInputStream()));
            out = new PrintWriter(clientSocket.getOutputStream(), true);

            // OS CONCEPT: Simple handshake protocol.
            // The FIRST line received from the client is treated as the username.
            String nameInput = in.readLine();
            if (nameInput != null && !nameInput.trim().isEmpty()) {
                clientName = nameInput.trim();
            }

            String requestedName = clientName;
            String assignedName = server.registerClient(this);
            registered = true;

            out.println("NAME:" + assignedName);
            if (!assignedName.equals(requestedName)) {
                out.println("SYS:Username in use. You are connected as " + assignedName + ".");
            }

            // Send a system welcome message to this client only.
            out.println("SYS:Welcome, " + assignedName + "! Type /quit to exit.");

            // Notify everyone that a new client has joined and refresh the user list.
            server.broadcastSystemMessage(assignedName + " has joined the chat.");
            server.broadcastUserList();
            server.broadcastPresence(assignedName, "Online");
            server.broadcastPresenceSnapshot();
            System.out.println(assignedName + " has joined the chat.");

            String message;
            while ((message = in.readLine()) != null) {
                if (message.equalsIgnoreCase("/quit")) {
                    break;
                }

                if (message.startsWith("TYPING:")) {
                    boolean isTyping = parseTypingFlag(message.substring("TYPING:".length()));
                    typing = isTyping;
                    if (isTyping) {
                        markActive();
                    }
                    server.broadcastTyping(clientName, isTyping, this);
                    continue;
                }

                // Support simple commands.
                if (message.equalsIgnoreCase("/help")) {
                    out.println("SYS:Commands: /help, /who, /w <user> <message>, /stats, /quit");
                    continue;
                }

                if (message.equalsIgnoreCase("/who")) {
                    server.broadcastUserList();
                    server.broadcastPresenceSnapshot();
                    continue;
                }

                if (message.equalsIgnoreCase("/stats")) {
                    int totalMsgs = server.getTotalMessages();
                    int totalConns = server.getTotalConnections();
                    int current = server.getCurrentClientCount();
                    out.println("SYS:Server stats -> total connections=" + totalConns
                            + ", total messages=" + totalMsgs
                            + ", current clients=" + current);
                    continue;
                }

                if (message.startsWith("/w ")) {
                    markActive();
                    clearTypingIfNeeded();

                    String[] parts = message.split(" ", 3);
                    if (parts.length < 3) {
                        out.println("SYS:Usage: /w <username> <message>");
                        continue;
                    }
                    String target = parts[1].trim();
                    String privateText = parts[2].trim();
                    if (target.isEmpty() || privateText.isEmpty()) {
                        out.println("SYS:Usage: /w <username> <message>");
                        continue;
                    }

                    boolean ok = server.sendPrivateMessage(clientName, target, privateText);
                    if (!ok) {
                        out.println("SYS:User '" + target + "' is not online.");
                    } else {
                        out.println("SYS:Private message sent to " + target + ".");
                    }
                    continue;
                }

                // Structured chat message with delivery tracking id.
                if (message.startsWith("CHAT:")) {
                    int idSplit = message.indexOf(':', "CHAT:".length());
                    String ackId = "unknown";
                    if (idSplit <= 0 || idSplit == message.length() - 1) {
                        out.println("ACK:" + ackId + ":FAILED:Invalid chat payload");
                        continue;
                    }

                    String rawId = message.substring("CHAT:".length(), idSplit);
                    ackId = sanitizeMessageId(rawId);
                    String encodedBody = message.substring(idSplit + 1);
                    String decodedBody = decodeWireText(encodedBody);

                    if (decodedBody.trim().isEmpty()) {
                        out.println("ACK:" + ackId + ":FAILED:Empty message");
                        continue;
                    }

                    if (isRateLimited()) {
                        out.println("ACK:" + ackId + ":FAILED:Rate limited");
                        out.println("SYS:You are sending messages too fast. Please slow down.");
                        continue;
                    }

                    markActive();
                    clearTypingIfNeeded();
                    server.broadcastChatMessage(clientName, encodedBody, ackId);
                    out.println("ACK:" + ackId + ":SENT");
                    continue;
                }

                // Apply simple per-client rate limiting.
                if (isRateLimited()) {
                    out.println("SYS:You are sending messages too fast. Please slow down.");
                    continue;
                }

                markActive();
                clearTypingIfNeeded();
                server.broadcastChatMessage(clientName, message);
            }

        } catch (SocketException e) {
            System.err.println("Connection reset with client " + clientName + ": " + e.getMessage());
        } catch (IOException e) {
            System.err.println("I/O error with client " + clientName + ": " + e.getMessage());
        } finally {
            cleanupAndNotify();
        }
    }

    /**
     * Sends a message to this client.
     * This method is typically called by other threads.
     */
    public void sendMessage(String message) {
        PrintWriter writer = out;
        if (writer == null) {
            return;
        }
        synchronized (outLock) {
            writer.println(message);
        }
    }

    /**
     * Removes this client from the server and closes resources.
     */
    private void cleanupAndNotify() {
        if (registered) {
            registered = false;
            server.removeClient(this);
            server.broadcastSystemMessage(clientName + " has left the chat.");
            server.broadcastPresence(clientName, "Offline");
            server.broadcastLastSeen(clientName, System.currentTimeMillis());
            server.broadcastUserList();
            System.out.println(clientName + " has left the chat.");
        }

        try {
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
        }

        if (out != null) {
            out.close();
        }

        try {
            if (clientSocket != null && !clientSocket.isClosed()) {
                clientSocket.close();
            }
        } catch (IOException ignored) {
        }
    }

    private void markActive() {
        lastActivityMs = System.currentTimeMillis();
        if (away) {
            away = false;
            server.broadcastPresence(clientName, "Online");
        }
    }

    private void clearTypingIfNeeded() {
        if (typing) {
            typing = false;
            server.broadcastTyping(clientName, false, this);
        }
    }

    // OS CONCEPT: Simple rate limiter implementing a sliding time window per client.
    private boolean isRateLimited() {
        long now = System.currentTimeMillis();
        if (now - windowStartMs > RATE_WINDOW_MS) {
            windowStartMs = now;
            messagesThisWindow = 0;
        }
        messagesThisWindow++;
        return messagesThisWindow > MAX_MESSAGES_PER_WINDOW;
    }

    private boolean parseTypingFlag(String flag) {
        String normalized = flag == null ? "" : flag.trim();
        return normalized.equals("1")
                || normalized.equalsIgnoreCase("true")
                || normalized.equalsIgnoreCase("yes");
    }

    private String sanitizeMessageId(String rawId) {
        if (rawId == null || rawId.trim().isEmpty()) {
            return "unknown";
        }
        String cleaned = rawId
                .replace(":", "")
                .replace("\n", "")
                .replace("\r", "")
                .trim();
        if (cleaned.isEmpty()) {
            cleaned = "unknown";
        }
        if (cleaned.length() > 64) {
            cleaned = cleaned.substring(0, 64);
        }
        return cleaned;
    }

    private String decodeWireText(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!escaped) {
                if (c == '\\') {
                    escaped = true;
                } else {
                    sb.append(c);
                }
                continue;
            }

            if (c == 'n') {
                sb.append('\n');
            } else if (c == 't') {
                sb.append('\t');
            } else if (c == '\\') {
                sb.append('\\');
            } else {
                sb.append(c);
            }
            escaped = false;
        }

        if (escaped) {
            sb.append('\\');
        }
        return sb.toString();
    }
}
