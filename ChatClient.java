import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.net.SocketException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * ChatClient: Client-side console application.
 */
public class ChatClient {

    private static final String DEFAULT_HOST = "localhost";
    private static final int DEFAULT_PORT = 12345;

    private final String host;
    private final int port;

    private final Set<String> activeUsers =
            Collections.synchronizedSet(new HashSet<>());

    private String username = "Anonymous";
    private long localMessageCounter = 0L;

    private static final DateTimeFormatter LAST_SEEN_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public ChatClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public void start() {
        try (Socket socket = new Socket(host, port);
             BufferedReader serverIn = new BufferedReader(
                     new InputStreamReader(socket.getInputStream()));
             PrintWriter serverOut = new PrintWriter(socket.getOutputStream(), true);
             BufferedReader userIn = new BufferedReader(
                     new InputStreamReader(System.in))) {

            System.out.println("Connected to chat server " + host + ":" + port);

            System.out.print("Enter your name: ");
            String name = userIn.readLine();
            if (name == null || name.trim().isEmpty()) {
                name = "Anonymous";
            }
            username = name.trim();
            serverOut.println(username);

            Thread listenerThread = new Thread(new ServerListener(this, serverIn));
            listenerThread.setDaemon(true);
            listenerThread.start();

            String userInput;
            while ((userInput = userIn.readLine()) != null) {
                if (userInput.equalsIgnoreCase("/who")) {
                    printActiveUsers();
                    continue;
                }
                if (userInput.equalsIgnoreCase("/help")) {
                    printLocalHelp();
                    continue;
                }

                if (userInput.startsWith("/")) {
                    serverOut.println(userInput);
                } else {
                    localMessageCounter++;
                    String id = "cli-" + localMessageCounter;
                    serverOut.println("CHAT:" + id + ":" + encodeWireText(userInput));
                }

                if (userInput.equalsIgnoreCase("/quit")) {
                    System.out.println("Disconnecting from chat...");
                    break;
                }
            }

        } catch (SocketException e) {
            System.err.println("Connection to server lost: " + e.getMessage());
        } catch (IOException e) {
            System.err.println("I/O error in client: " + e.getMessage());
        }

        System.out.println("Client terminated.");
    }

    private void printActiveUsers() {
        synchronized (activeUsers) {
            if (activeUsers.isEmpty()) {
                System.out.println("[SYSTEM] No active user list received yet.");
                return;
            }
            System.out.println("[SYSTEM] Active users:");
            for (String user : activeUsers) {
                System.out.println(" - " + user);
            }
        }
    }

    private void printLocalHelp() {
        System.out.println("[SYSTEM] Available commands:");
        System.out.println("  /help                - Show this help message");
        System.out.println("  /who                 - Show active users (client-side cache)");
        System.out.println("  /stats               - Ask server for global statistics");
        System.out.println("  /w <user> <message>  - Send private message");
        System.out.println("  /quit                - Disconnect");
    }

    private static class ServerListener implements Runnable {
        private final ChatClient client;
        private final BufferedReader serverIn;

        public ServerListener(ChatClient client, BufferedReader serverIn) {
            this.client = client;
            this.serverIn = serverIn;
        }

        @Override
        public void run() {
            try {
                String line;
                while ((line = serverIn.readLine()) != null) {
                    client.handleServerLine(line);
                }
            } catch (SocketException e) {
                System.err.println("Server closed the connection: " + e.getMessage());
            } catch (IOException e) {
                System.err.println("Error reading from server: " + e.getMessage());
            }
        }
    }

    private void handleServerLine(String line) {
        try {
            if (line.startsWith("NAME:")) {
                username = line.substring("NAME:".length()).trim();
                System.out.println("[SYSTEM] Connected as " + username);
            } else if (line.startsWith("SYS:")) {
                System.out.println("[SYSTEM] " + line.substring(4));
            } else if (line.startsWith("USERLIST:")) {
                String payload = line.substring("USERLIST:".length()).trim();
                updateActiveUsers(payload);
            } else if (line.startsWith("MSGID:")) {
                handleTrackedMessage(line.substring("MSGID:".length()));
            } else if (line.startsWith("MSG:")) {
                String payload = line.substring(4);
                int idx = payload.indexOf(':');
                if (idx > 0) {
                    String sender = payload.substring(0, idx);
                    String msg = decodeWireText(payload.substring(idx + 1));
                    System.out.println(sender + ": " + msg);
                } else {
                    System.out.println(payload);
                }
            } else if (line.startsWith("PRIV:")) {
                String payload = line.substring(5);
                int idx = payload.indexOf(':');
                if (idx > 0) {
                    String sender = payload.substring(0, idx);
                    String msg = decodeWireText(payload.substring(idx + 1));
                    System.out.println("[PM from " + sender + "] " + msg);
                } else {
                    System.out.println("[PM] " + payload);
                }
            } else if (line.startsWith("ACK:")) {
                handleAck(line.substring("ACK:".length()));
            } else if (line.startsWith("TYPING:")) {
                handleTyping(line.substring("TYPING:".length()));
            } else if (line.startsWith("PRESENCE:")) {
                handlePresence(line.substring("PRESENCE:".length()));
            } else if (line.startsWith("LASTSEEN:")) {
                handleLastSeen(line.substring("LASTSEEN:".length()));
            } else {
                System.out.println(line);
            }
        } catch (Exception e) {
            System.out.println("[SYSTEM] Error parsing server message: " + line);
        }
    }

    private void handleTrackedMessage(String payload) {
        int first = payload.indexOf(':');
        if (first <= 0 || first == payload.length() - 1) {
            System.out.println(payload);
            return;
        }
        int second = payload.indexOf(':', first + 1);
        if (second <= first || second == payload.length() - 1) {
            System.out.println(payload);
            return;
        }

        String id = payload.substring(0, first);
        String sender = payload.substring(first + 1, second);
        String msg = decodeWireText(payload.substring(second + 1));
        System.out.println(sender + ": " + msg + " [id=" + id + "]");
    }

    private void handleAck(String payload) {
        String[] parts = payload.split(":", 3);
        if (parts.length < 2) {
            System.out.println("[SYSTEM] ACK " + payload);
            return;
        }
        String id = parts[0];
        String status = parts[1];
        if (parts.length == 3) {
            System.out.println("[SYSTEM] Delivery " + status + " for " + id + " (" + parts[2] + ")");
        } else {
            System.out.println("[SYSTEM] Delivery " + status + " for " + id);
        }
    }

    private void handleTyping(String payload) {
        String[] parts = payload.split(":", 2);
        if (parts.length < 2) {
            return;
        }
        String user = parts[0].trim();
        boolean isTyping = parts[1].trim().equals("1")
                || parts[1].trim().equalsIgnoreCase("true");
        if (!user.equalsIgnoreCase(username) && isTyping) {
            System.out.println("[SYSTEM] " + user + " is typing...");
        }
    }

    private void handlePresence(String payload) {
        String[] parts = payload.split(":", 2);
        if (parts.length < 2) {
            return;
        }
        String user = parts[0].trim();
        String status = parts[1].trim();
        System.out.println("[SYSTEM] Presence -> " + user + " is " + status);
    }

    private void handleLastSeen(String payload) {
        String[] parts = payload.split(":", 2);
        if (parts.length < 2) {
            return;
        }
        String user = parts[0].trim();
        try {
            long epoch = Long.parseLong(parts[1].trim());
            LocalDateTime time = LocalDateTime.ofInstant(Instant.ofEpochMilli(epoch), ZoneId.systemDefault());
            System.out.println("[SYSTEM] Last seen -> " + user + " at " + LAST_SEEN_FORMAT.format(time));
        } catch (NumberFormatException ignored) {
        }
    }

    private void updateActiveUsers(String payload) {
        String trimmed = payload;
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        Set<String> newSet = new HashSet<>();
        if (!trimmed.isEmpty()) {
            String[] parts = trimmed.split(",");
            for (String raw : parts) {
                String n = raw.trim();
                if (!n.isEmpty()) {
                    newSet.add(n);
                }
            }
        }
        synchronized (activeUsers) {
            activeUsers.clear();
            activeUsers.addAll(newSet);
        }
    }

    private String encodeWireText(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                sb.append("\\\\");
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c == '\r') {
                // Skip carriage returns.
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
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

    public static void main(String[] args) {
        if (containsHelpFlag(args)) {
            printUsage();
            return;
        }

        ConnectionTarget target = resolveConnectionTarget(args);
        if (target == null) {
            return;
        }

        ChatClient client = new ChatClient(target.host, target.port);
        client.start();
    }

    private static ConnectionTarget resolveConnectionTarget(String[] args) {
        String hostArg = null;
        Integer portArg = null;
        int positionalIndex = 0;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];

            if ("--host".equalsIgnoreCase(arg) || "-H".equalsIgnoreCase(arg)) {
                if (i + 1 >= args.length) {
                    System.err.println("Missing value after " + arg + ".");
                    return null;
                }
                hostArg = args[++i];
                continue;
            }

            if ("--port".equalsIgnoreCase(arg) || "-p".equalsIgnoreCase(arg)) {
                if (i + 1 >= args.length) {
                    System.err.println("Missing value after " + arg + ".");
                    return null;
                }
                portArg = parsePort(args[++i]);
                continue;
            }

            if (arg.toLowerCase().startsWith("--host=")) {
                hostArg = arg.substring("--host=".length());
                continue;
            }

            if (arg.toLowerCase().startsWith("--port=")) {
                portArg = parsePort(arg.substring("--port=".length()));
                continue;
            }

            if (!arg.startsWith("-")) {
                if (positionalIndex == 0) {
                    hostArg = arg;
                } else if (positionalIndex == 1) {
                    portArg = parsePort(arg);
                }
                positionalIndex++;
            }
        }

        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));

        String host = (hostArg == null || hostArg.trim().isEmpty())
                ? promptHost(reader, DEFAULT_HOST)
                : hostArg.trim();

        int port = portArg != null ? portArg : promptPort(reader, DEFAULT_PORT);

        if (!isValidPort(port)) {
            System.err.println("Invalid port: " + port + ". Expected 1-65535.");
            return null;
        }

        return new ConnectionTarget(host, port);
    }

    private static String promptHost(BufferedReader reader, String fallbackHost) {
        System.out.print("Enter server host [" + fallbackHost + "]: ");
        try {
            String line = reader.readLine();
            if (line == null || line.trim().isEmpty()) {
                return fallbackHost;
            }
            return line.trim();
        } catch (IOException ignored) {
            return fallbackHost;
        }
    }

    private static int promptPort(BufferedReader reader, int fallbackPort) {
        System.out.print("Enter server port [1-65535] [" + fallbackPort + "]: ");
        try {
            String line = reader.readLine();
            if (line == null || line.trim().isEmpty()) {
                return fallbackPort;
            }
            Integer parsed = parsePort(line.trim());
            if (parsed == null) {
                System.out.println("Invalid input. Using default port " + fallbackPort + ".");
                return fallbackPort;
            }
            return parsed;
        } catch (IOException ignored) {
            return fallbackPort;
        }
    }

    private static Integer parsePort(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isValidPort(int port) {
        return port >= 1 && port <= 65535;
    }

    private static boolean containsHelpFlag(String[] args) {
        for (String arg : args) {
            if ("--help".equalsIgnoreCase(arg) || "-help".equalsIgnoreCase(arg) || "-h".equalsIgnoreCase(arg)) {
                return true;
            }
        }
        return false;
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  java ChatClient [host] [port]");
        System.out.println("  java ChatClient --host <host> --port <port>");
        System.out.println("  java ChatClient --host=localhost --port=12345");
    }

    private static class ConnectionTarget {
        final String host;
        final int port;

        ConnectionTarget(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }
}
