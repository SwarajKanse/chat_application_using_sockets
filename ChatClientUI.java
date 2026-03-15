import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.JTextPane;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.DefaultCaret;
import javax.swing.text.DefaultEditorKit;
import javax.swing.text.Style;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;

public class ChatClientUI extends JFrame {

    private static final String GENERAL_CONVERSATION_KEY = "GENERAL";
    private static final String PM_PREFIX = "PM:";
    private static final int MAX_MESSAGE_LENGTH = 500;
    private static final long DISCOVERY_INTERVAL_MS = 2000L;
    private static final long SERVER_STALE_MS = 7000L;

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd MMM uuuu");
    private static final Path SERVERS_DIR = Paths.get(System.getProperty("user.home"), ".chat-application", "servers");

    private final JTextField usernameField = new JTextField(System.getProperty("user.name", "Anonymous"), 12);
    private final JButton refreshServersButton = new JButton("Refresh Servers");
    private final JButton disconnectButton = new JButton("Disconnect");
    private final JButton helpButton = new JButton("Help");
    private final JLabel connectionStatusLabel = new JLabel("No server selected");

    private final DefaultListModel<ServerEndpoint> serversModel = new DefaultListModel<>();
    private final JList<ServerEndpoint> serversList = new JList<>(serversModel);

    private final DefaultListModel<String> conversationsModel = new DefaultListModel<>();
    private final JList<String> conversationsList = new JList<>(conversationsModel);

    private final DefaultListModel<String> usersModel = new DefaultListModel<>();
    private final JList<String> usersList = new JList<>(usersModel);

    private final JTextPane chatPane = new JTextPane();
    private final JScrollPane chatScroll = new JScrollPane(chatPane);
    private final StyledDocument chatDoc = chatPane.getStyledDocument();

    private Style metaStyle;
    private Style systemStyle;
    private Style statusStyle;
    private Style selfStyle;
    private Style otherStyle;
    private Style privateStyle;
    private Style dividerStyle;

    private final JTextArea messageInput = new JTextArea(3, 30);
    private final JButton sendButton = new JButton("Send");
    private final JLabel counterLabel = new JLabel("0/500");

    private final Map<String, ServerWorkspace> workspaces = new HashMap<>();
    private String selectedServerKey;
    private String selectedConversationKey = GENERAL_CONVERSATION_KEY;

    private volatile Socket socket;
    private volatile BufferedReader serverIn;
    private volatile PrintWriter serverOut;
    private volatile Thread listenerThread;
    private volatile boolean connected;
    private String connectedServerKey;

    private Timer discoveryTimer;
    private String lastRenderContextKey = "";

    private enum EntryType {
        SYSTEM,
        STATUS,
        GENERAL_IN,
        GENERAL_OUT,
        PM_IN,
        PM_OUT
    }

    private enum DeliveryStatus {
        NONE,
        SENDING,
        FAILED
    }

    private static class ChatEntry {
        final long timestampMs;
        final EntryType type;
        final String sender;
        final String text;
        DeliveryStatus deliveryStatus;

        ChatEntry(long timestampMs, EntryType type, String sender, String text, DeliveryStatus deliveryStatus) {
            this.timestampMs = timestampMs;
            this.type = type;
            this.sender = sender;
            this.text = text;
            this.deliveryStatus = deliveryStatus;
        }
    }

    private static class ServerEndpoint {
        final String id;
        final String name;
        final String host;
        final int port;
        final long lastSeen;

        ServerEndpoint(String id, String name, String host, int port, long lastSeen) {
            this.id = id;
            this.name = name;
            this.host = host;
            this.port = port;
            this.lastSeen = lastSeen;
        }

        String key() {
            return host + ":" + port;
        }

        @Override
        public String toString() {
            return name + " (" + host + ":" + port + ")";
        }
    }

    private static class ServerWorkspace {
        final String serverKey;
        String serverDisplayName;
        String assignedUsername = "Anonymous";
        String selectedConversationKey = GENERAL_CONVERSATION_KEY;

        final Map<String, List<ChatEntry>> conversations = new LinkedHashMap<>();
        final Map<String, ChatEntry> pendingById = new HashMap<>();
        final Set<String> users = new HashSet<>();

        ServerWorkspace(String serverKey, String serverDisplayName) {
            this.serverKey = serverKey;
            this.serverDisplayName = serverDisplayName;
            conversations.put(GENERAL_CONVERSATION_KEY, new ArrayList<>());
        }
    }

    public ChatClientUI() {
        super("Chat Application");
        buildUi();
        initStyles();
        registerActions();
        refreshServerList();
        startDiscoveryTimer();
    }

    private void buildUi() {
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        setMinimumSize(new Dimension(980, 620));

        JPanel topBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 8));
        topBar.setBorder(BorderFactory.createTitledBorder("Profile & Connection"));
        topBar.add(new JLabel("Name"));
        topBar.add(usernameField);
        topBar.add(refreshServersButton);
        topBar.add(disconnectButton);
        topBar.add(helpButton);

        connectionStatusLabel.setOpaque(true);
        connectionStatusLabel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(150, 150, 150)),
                new EmptyBorder(4, 8, 4, 8)
        ));
        topBar.add(connectionStatusLabel);

        serversList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        JScrollPane serversScroll = new JScrollPane(serversList);
        serversScroll.setBorder(BorderFactory.createTitledBorder("Active Servers"));
        serversScroll.setPreferredSize(new Dimension(260, 100));

        conversationsList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        JScrollPane conversationsScroll = new JScrollPane(conversationsList);
        conversationsScroll.setBorder(BorderFactory.createTitledBorder("Conversations"));

        usersList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        JScrollPane usersScroll = new JScrollPane(usersList);
        usersScroll.setBorder(BorderFactory.createTitledBorder("Users (Click for PM)"));

        JSplitPane rightSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, conversationsScroll, usersScroll);
        rightSplit.setResizeWeight(0.5);
        rightSplit.setPreferredSize(new Dimension(270, 100));

        chatPane.setEditable(false);
        chatPane.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        ((DefaultCaret) chatPane.getCaret()).setUpdatePolicy(DefaultCaret.NEVER_UPDATE);
        chatScroll.setBorder(BorderFactory.createTitledBorder("Chat"));

        messageInput.setLineWrap(true);
        messageInput.setWrapStyleWord(true);
        messageInput.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        JScrollPane inputScroll = new JScrollPane(messageInput);

        JPanel composerFooter = new JPanel(new BorderLayout(8, 8));
        composerFooter.add(new JLabel("Enter to send, Shift+Enter for newline"), BorderLayout.WEST);

        JPanel composerActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        composerActions.add(counterLabel);
        composerActions.add(sendButton);
        composerFooter.add(composerActions, BorderLayout.EAST);

        JPanel centerPanel = new JPanel(new BorderLayout(8, 8));
        centerPanel.add(chatScroll, BorderLayout.CENTER);

        JPanel inputPanel = new JPanel(new BorderLayout(8, 8));
        inputPanel.setBorder(BorderFactory.createTitledBorder("Message"));
        inputPanel.add(inputScroll, BorderLayout.CENTER);
        inputPanel.add(composerFooter, BorderLayout.SOUTH);
        centerPanel.add(inputPanel, BorderLayout.SOUTH);

        JSplitPane middleSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, centerPanel, rightSplit);
        middleSplit.setResizeWeight(0.74);

        JSplitPane rootSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, serversScroll, middleSplit);
        rootSplit.setResizeWeight(0.2);

        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(new EmptyBorder(8, 8, 8, 8));
        root.add(topBar, BorderLayout.NORTH);
        root.add(rootSplit, BorderLayout.CENTER);

        setContentPane(root);
        pack();
        setLocationRelativeTo(null);
    }

    private void initStyles() {
        Style base = chatPane.addStyle("base", null);
        StyleConstants.setFontFamily(base, "Segoe UI");
        StyleConstants.setFontSize(base, 13);

        metaStyle = chatPane.addStyle("meta", base);
        StyleConstants.setForeground(metaStyle, new Color(110, 110, 110));

        systemStyle = chatPane.addStyle("system", base);
        StyleConstants.setForeground(systemStyle, new Color(80, 80, 80));
        StyleConstants.setItalic(systemStyle, true);

        statusStyle = chatPane.addStyle("status", base);
        StyleConstants.setForeground(statusStyle, new Color(156, 87, 0));

        selfStyle = chatPane.addStyle("self", base);
        StyleConstants.setForeground(selfStyle, new Color(0, 84, 140));
        StyleConstants.setBold(selfStyle, true);

        otherStyle = chatPane.addStyle("other", base);
        StyleConstants.setForeground(otherStyle, new Color(35, 35, 35));

        privateStyle = chatPane.addStyle("private", base);
        StyleConstants.setForeground(privateStyle, new Color(0, 120, 100));

        dividerStyle = chatPane.addStyle("divider", base);
        StyleConstants.setForeground(dividerStyle, new Color(120, 120, 120));
        StyleConstants.setBold(dividerStyle, true);
    }

    private void registerActions() {
        refreshServersButton.addActionListener(e -> refreshServerList());
        disconnectButton.addActionListener(e -> disconnectCurrent("Disconnected."));
        helpButton.addActionListener(e -> showHelpPopup());
        sendButton.addActionListener(e -> sendMessage());

        messageInput.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                onComposerChanged();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                onComposerChanged();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                onComposerChanged();
            }
        });

        InputKeyBindings.configure(messageInput, this::sendMessage);

        serversList.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) {
                return;
            }
            ServerEndpoint endpoint = serversList.getSelectedValue();
            if (endpoint != null) {
                onServerSelected(endpoint);
            }
        });

        conversationsList.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) {
                return;
            }
            String selected = conversationsList.getSelectedValue();
            if (selected == null || selectedServerKey == null) {
                return;
            }

            String conversationKey = parseConversationKeyFromLabel(selected);
            selectedConversationKey = conversationKey;
            ServerWorkspace workspace = workspaces.get(selectedServerKey);
            if (workspace != null) {
                workspace.selectedConversationKey = conversationKey;
            }
            renderCurrentConversation();
        });

        usersList.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) {
                return;
            }
            String selected = usersList.getSelectedValue();
            if (selected == null || selected.equals("No users")) {
                return;
            }
            String username = parseUsernameFromUsersRow(selected);
            if (username.isEmpty()) {
                return;
            }
            openPmConversation(username);
        });

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                if (discoveryTimer != null) {
                    discoveryTimer.stop();
                }
                disconnectCurrent(null);
                dispose();
            }
        });
    }

    private void onComposerChanged() {
        String text = messageInput.getText();
        if (text.length() > MAX_MESSAGE_LENGTH) {
            messageInput.setText(text.substring(0, MAX_MESSAGE_LENGTH));
            messageInput.setCaretPosition(messageInput.getText().length());
            text = messageInput.getText();
        }

        counterLabel.setText(text.length() + "/" + MAX_MESSAGE_LENGTH);
        sendButton.setEnabled(!text.trim().isEmpty());
    }

    private void startDiscoveryTimer() {
        discoveryTimer = new Timer((int) DISCOVERY_INTERVAL_MS, e -> refreshServerList());
        discoveryTimer.setInitialDelay((int) DISCOVERY_INTERVAL_MS);
        discoveryTimer.start();
    }

    private void refreshServerList() {
        List<ServerEndpoint> discovered = discoverActiveServers();
        String previousSelection = selectedServerKey;

        serversModel.clear();
        for (ServerEndpoint endpoint : discovered) {
            serversModel.addElement(endpoint);
            ServerWorkspace workspace = workspaces.get(endpoint.key());
            if (workspace != null) {
                workspace.serverDisplayName = endpoint.name;
            }
        }

        if (serversModel.isEmpty()) {
            selectedServerKey = null;
            conversationsModel.clear();
            usersModel.clear();
            renderNoServerSelected("No active servers found.");
            return;
        }

        int selectedIndex = -1;
        if (previousSelection != null) {
            for (int i = 0; i < serversModel.size(); i++) {
                if (serversModel.get(i).key().equals(previousSelection)) {
                    selectedIndex = i;
                    break;
                }
            }
        }

        if (selectedIndex < 0) {
            selectedIndex = 0;
        }
        serversList.setSelectedIndex(selectedIndex);
    }

    private List<ServerEndpoint> discoverActiveServers() {
        List<ServerEndpoint> discovered = new ArrayList<>();
        if (!Files.isDirectory(SERVERS_DIR)) {
            return discovered;
        }

        long now = System.currentTimeMillis();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(SERVERS_DIR, "server-*.info")) {
            for (Path file : stream) {
                Map<String, String> values = readInfoFile(file);
                String id = values.getOrDefault("id", file.getFileName().toString());
                String host = values.getOrDefault("host", "localhost").trim();
                String name = values.getOrDefault("name", "ChatServer").trim();

                Integer port = parseInteger(values.get("port"));
                Long lastSeen = parseLong(values.get("lastSeen"));
                if (port == null || lastSeen == null) {
                    continue;
                }
                if (port < 1 || port > 65535) {
                    continue;
                }
                if (now - lastSeen > SERVER_STALE_MS) {
                    continue;
                }

                discovered.add(new ServerEndpoint(id, name, host, port, lastSeen));
            }
        } catch (IOException ignored) {
        }

        discovered.sort(Comparator
                .comparing((ServerEndpoint s) -> s.name.toLowerCase())
                .thenComparingInt(s -> s.port));
        return discovered;
    }

    private Map<String, String> readInfoFile(Path file) {
        Map<String, String> values = new HashMap<>();
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (String line : lines) {
                int split = line.indexOf('=');
                if (split <= 0 || split == line.length() - 1) {
                    continue;
                }
                values.put(line.substring(0, split).trim(), line.substring(split + 1).trim());
            }
        } catch (IOException ignored) {
        }
        return values;
    }

    private Integer parseInteger(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Long parseLong(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void onServerSelected(ServerEndpoint endpoint) {
        selectedServerKey = endpoint.key();
        ServerWorkspace workspace = workspaces.computeIfAbsent(
                endpoint.key(),
                k -> new ServerWorkspace(k, endpoint.name)
        );
        workspace.serverDisplayName = endpoint.name;

        selectedConversationKey = workspace.selectedConversationKey;
        if (!workspace.conversations.containsKey(selectedConversationKey)) {
            selectedConversationKey = GENERAL_CONVERSATION_KEY;
            workspace.selectedConversationKey = GENERAL_CONVERSATION_KEY;
        }

        refreshConversationList();
        refreshUsersList();
        renderCurrentConversation();

        if (!connected || !endpoint.key().equals(connectedServerKey)) {
            connectToServer(endpoint);
        }
    }

    private void connectToServer(ServerEndpoint endpoint) {
        disconnectCurrent(null);

        String enteredName = usernameField.getText().trim();
        if (enteredName.isEmpty()) {
            enteredName = "Anonymous";
            usernameField.setText(enteredName);
        }

        ServerWorkspace workspace = workspaces.computeIfAbsent(
                endpoint.key(),
                k -> new ServerWorkspace(k, endpoint.name)
        );

        setConnectionStatus("Connecting to " + endpoint.name + "...", new Color(252, 243, 207));

        final String usernameToSend = enteredName;
        Thread connector = new Thread(() -> {
            try {
                Socket createdSocket = new Socket(endpoint.host, endpoint.port);
                BufferedReader createdIn = new BufferedReader(new InputStreamReader(createdSocket.getInputStream()));
                PrintWriter createdOut = new PrintWriter(createdSocket.getOutputStream(), true);

                createdOut.println(usernameToSend);

                socket = createdSocket;
                serverIn = createdIn;
                serverOut = createdOut;
                connected = true;
                connectedServerKey = endpoint.key();
                workspace.assignedUsername = usernameToSend;

                SwingUtilities.invokeLater(() -> {
                    addEntry(workspace, GENERAL_CONVERSATION_KEY,
                            new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "",
                                    "Connected to " + endpoint.name + " (" + endpoint.host + ":" + endpoint.port + ")",
                                    DeliveryStatus.NONE));
                    setConnectionStatus("Connected: " + endpoint.name, new Color(209, 231, 221));
                    refreshConversationList();
                    renderCurrentConversation();
                });

                startListenerThread(endpoint.key());
            } catch (IOException e) {
                SwingUtilities.invokeLater(() -> {
                    addEntry(workspace, GENERAL_CONVERSATION_KEY,
                            new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "",
                                    "Could not connect: " + e.getMessage(), DeliveryStatus.NONE));
                    setConnectionStatus("Connection failed", new Color(248, 215, 218));
                    renderCurrentConversation();
                });
            }
        }, "server-connect-" + endpoint.port);

        connector.setDaemon(true);
        connector.start();
    }

    private void startListenerThread(String serverKey) {
        listenerThread = new Thread(() -> {
            try {
                String line;
                while (connected && serverKey.equals(connectedServerKey)
                        && serverIn != null
                        && (line = serverIn.readLine()) != null) {
                    final String captured = line;
                    SwingUtilities.invokeLater(() -> handleServerLine(serverKey, captured));
                }
            } catch (SocketException ignored) {
            } catch (IOException e) {
                SwingUtilities.invokeLater(() -> {
                    ServerWorkspace workspace = workspaces.get(serverKey);
                    if (workspace != null) {
                        addEntry(workspace, GENERAL_CONVERSATION_KEY,
                                new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "",
                                        "Connection error: " + e.getMessage(), DeliveryStatus.NONE));
                        renderCurrentConversation();
                    }
                });
            } finally {
                SwingUtilities.invokeLater(() -> {
                    if (serverKey.equals(connectedServerKey)) {
                        disconnectCurrent("Disconnected from server.");
                    }
                });
            }
        }, "server-listener-" + serverKey.replace(':', '_'));
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    private void disconnectCurrent(String statusMessage) {
        boolean wasConnected = connected;
        String previousServerKey = connectedServerKey;

        connected = false;
        connectedServerKey = null;

        try {
            if (serverIn != null) {
                serverIn.close();
            }
        } catch (IOException ignored) {
        }

        if (serverOut != null) {
            serverOut.close();
        }

        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException ignored) {
        }

        serverIn = null;
        serverOut = null;
        socket = null;
        listenerThread = null;

        if (statusMessage != null && previousServerKey != null) {
            ServerWorkspace workspace = workspaces.get(previousServerKey);
            if (workspace != null) {
                addEntry(workspace, GENERAL_CONVERSATION_KEY,
                        new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "", statusMessage, DeliveryStatus.NONE));
            }
        }

        if (wasConnected) {
            setConnectionStatus("Disconnected", new Color(230, 230, 230));
            refreshConversationList();
            renderCurrentConversation();
        }
    }

    private void handleServerLine(String serverKey, String line) {
        ServerWorkspace workspace = workspaces.get(serverKey);
        if (workspace == null || line == null) {
            return;
        }

        try {
            if (line.startsWith("NAME:")) {
                String assigned = line.substring("NAME:".length()).trim();
                workspace.assignedUsername = assigned;
                if (serverKey.equals(selectedServerKey)) {
                    usernameField.setText(assigned);
                }
                return;
            }

            if (line.startsWith("SYS:")) {
                String sysText = line.substring(4).trim();
                if (shouldSuppressSystemMessage(sysText)) {
                    return;
                }
                addEntry(workspace, GENERAL_CONVERSATION_KEY,
                        new ChatEntry(System.currentTimeMillis(), EntryType.SYSTEM, "", sysText, DeliveryStatus.NONE));
                refreshConversationList();
                renderCurrentConversation();
                return;
            }

            if (line.startsWith("USERLIST:")) {
                updateUsers(workspace, line.substring("USERLIST:".length()).trim());
                refreshUsersList();
                return;
            }

            if (line.startsWith("MSGID:")) {
                handleTrackedMessage(workspace, line.substring("MSGID:".length()));
                return;
            }

            if (line.startsWith("MSG:")) {
                handleLegacyMessage(workspace, line.substring("MSG:".length()));
                return;
            }

            if (line.startsWith("PRIV:")) {
                handlePrivateMessage(workspace, line.substring("PRIV:".length()));
                return;
            }

            if (line.startsWith("ACK:")) {
                handleAck(workspace, line.substring("ACK:".length()));
                return;
            }

            if (line.startsWith("PRESENCE:")) {
                // Presence is optional for this UX. USERLIST is the source for active users.
                return;
            }

            if (line.startsWith("LASTSEEN:")) {
                return;
            }

            addEntry(workspace, GENERAL_CONVERSATION_KEY,
                    new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "", line, DeliveryStatus.NONE));
            renderCurrentConversation();
        } catch (Exception e) {
            addEntry(workspace, GENERAL_CONVERSATION_KEY,
                    new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "",
                            "Failed to parse server message.", DeliveryStatus.NONE));
            renderCurrentConversation();
        }
    }

    private void handleTrackedMessage(ServerWorkspace workspace, String payload) {
        int first = payload.indexOf(':');
        int second = first < 0 ? -1 : payload.indexOf(':', first + 1);
        if (first <= 0 || second <= first || second >= payload.length() - 1) {
            addEntry(workspace, GENERAL_CONVERSATION_KEY,
                    new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "", payload, DeliveryStatus.NONE));
            renderCurrentConversation();
            return;
        }

        String messageId = payload.substring(0, first);
        String sender = payload.substring(first + 1, second);
        String text = decodeWireText(payload.substring(second + 1));

        if (sender.equalsIgnoreCase(workspace.assignedUsername)) {
            ChatEntry pending = workspace.pendingById.remove(messageId);
            if (pending != null) {
                pending.deliveryStatus = DeliveryStatus.NONE;
            }
        } else {
            addEntry(workspace, GENERAL_CONVERSATION_KEY,
                    new ChatEntry(System.currentTimeMillis(), EntryType.GENERAL_IN, sender, text, DeliveryStatus.NONE));
        }

        refreshConversationList();
        renderCurrentConversation();
    }

    private void handleLegacyMessage(ServerWorkspace workspace, String payload) {
        int idx = payload.indexOf(':');
        if (idx <= 0 || idx >= payload.length() - 1) {
            addEntry(workspace, GENERAL_CONVERSATION_KEY,
                    new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "", payload, DeliveryStatus.NONE));
            renderCurrentConversation();
            return;
        }

        String sender = payload.substring(0, idx);
        String text = decodeWireText(payload.substring(idx + 1));
        if (!sender.equalsIgnoreCase(workspace.assignedUsername)) {
            addEntry(workspace, GENERAL_CONVERSATION_KEY,
                    new ChatEntry(System.currentTimeMillis(), EntryType.GENERAL_IN, sender, text, DeliveryStatus.NONE));
            refreshConversationList();
            renderCurrentConversation();
        }
    }

    private void handlePrivateMessage(ServerWorkspace workspace, String payload) {
        int idx = payload.indexOf(':');
        if (idx <= 0 || idx >= payload.length() - 1) {
            addEntry(workspace, GENERAL_CONVERSATION_KEY,
                    new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "", payload, DeliveryStatus.NONE));
            renderCurrentConversation();
            return;
        }

        String sender = payload.substring(0, idx).trim();
        String text = decodeWireText(payload.substring(idx + 1));
        String conversationKey = pmConversationKey(sender);

        ensureConversation(workspace, conversationKey);
        addEntry(workspace, conversationKey,
                new ChatEntry(System.currentTimeMillis(), EntryType.PM_IN, sender, text, DeliveryStatus.NONE));
        refreshConversationList();
        renderCurrentConversation();
    }

    private void handleAck(ServerWorkspace workspace, String payload) {
        String[] parts = payload.split(":", 3);
        if (parts.length < 2) {
            return;
        }

        String messageId = parts[0].trim();
        String status = parts[1].trim();
        String details = parts.length == 3 ? parts[2].trim() : "";

        ChatEntry pending = workspace.pendingById.remove(messageId);
        if (pending == null) {
            return;
        }

        if (status.equalsIgnoreCase("SENT")) {
            pending.deliveryStatus = DeliveryStatus.NONE;
        } else {
            pending.deliveryStatus = DeliveryStatus.FAILED;
            addEntry(workspace, GENERAL_CONVERSATION_KEY,
                    new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "",
                            "Delivery failed: " + details, DeliveryStatus.NONE));
        }

        renderCurrentConversation();
    }

    private void updateUsers(ServerWorkspace workspace, String payload) {
        workspace.users.clear();
        String trimmed = payload;
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) {
            return;
        }

        String[] users = trimmed.split(",");
        for (String raw : users) {
            String user = raw.trim();
            if (!user.isEmpty()) {
                workspace.users.add(user);
            }
        }
    }

    private void sendMessage() {
        if (selectedServerKey == null) {
            showError("Select a server first.");
            return;
        }

        ServerWorkspace workspace = workspaces.get(selectedServerKey);
        if (workspace == null) {
            showError("Server workspace is not ready.");
            return;
        }

        String raw = messageInput.getText();
        if (raw == null || raw.trim().isEmpty()) {
            return;
        }
        if (raw.length() > MAX_MESSAGE_LENGTH) {
            showError("Message exceeds " + MAX_MESSAGE_LENGTH + " characters.");
            return;
        }

        if (!connected || !selectedServerKey.equals(connectedServerKey) || serverOut == null) {
            showError("Not connected to selected server.");
            return;
        }

        messageInput.setText("");
        onComposerChanged();

        String trimmed = raw.trim();
        if (trimmed.equalsIgnoreCase("/help")) {
            showHelpPopup();
            return;
        }

        if (GENERAL_CONVERSATION_KEY.equals(selectedConversationKey)) {
            if (trimmed.startsWith("/")) {
                sendRaw(trimmed);
                addEntry(workspace, GENERAL_CONVERSATION_KEY,
                        new ChatEntry(System.currentTimeMillis(), EntryType.STATUS, "",
                                "Command sent: " + trimmed, DeliveryStatus.NONE));
                renderCurrentConversation();
                return;
            }

            long counter = System.currentTimeMillis();
            String messageId = "ui-" + counter;
            String encoded = encodeWireText(raw);
            sendRaw("CHAT:" + messageId + ":" + encoded);

            ChatEntry ownEntry = new ChatEntry(
                    System.currentTimeMillis(),
                    EntryType.GENERAL_OUT,
                    workspace.assignedUsername,
                    raw,
                    DeliveryStatus.SENDING
            );
            workspace.pendingById.put(messageId, ownEntry);
            addEntry(workspace, GENERAL_CONVERSATION_KEY, ownEntry);
            renderCurrentConversation();
            return;
        }

        String targetUser = conversationTargetUser(selectedConversationKey);
        if (targetUser == null || targetUser.isEmpty()) {
            showError("Invalid private conversation target.");
            return;
        }

        sendRaw("/w " + targetUser + " " + encodeWireText(raw));
        addEntry(workspace, selectedConversationKey,
                new ChatEntry(System.currentTimeMillis(), EntryType.PM_OUT, targetUser, raw, DeliveryStatus.NONE));
        renderCurrentConversation();
    }

    private void sendRaw(String line) {
        if (serverOut != null) {
            serverOut.println(line);
        }
    }

    private void openPmConversation(String user) {
        if (selectedServerKey == null) {
            return;
        }
        ServerWorkspace workspace = workspaces.get(selectedServerKey);
        if (workspace == null) {
            return;
        }

        String normalized = user.trim();
        if (normalized.isEmpty() || normalized.equalsIgnoreCase(workspace.assignedUsername)) {
            return;
        }

        String key = pmConversationKey(normalized);
        ensureConversation(workspace, key);
        workspace.selectedConversationKey = key;
        selectedConversationKey = key;
        refreshConversationList();
        selectConversationInList(key);
        renderCurrentConversation();
    }

    private void ensureConversation(ServerWorkspace workspace, String conversationKey) {
        workspace.conversations.computeIfAbsent(conversationKey, k -> new ArrayList<>());
    }

    private void addEntry(ServerWorkspace workspace, String conversationKey, ChatEntry entry) {
        ensureConversation(workspace, conversationKey);
        List<ChatEntry> conversation = workspace.conversations.get(conversationKey);
        conversation.add(entry);
        if (conversation.size() > 5000) {
            conversation.remove(0);
        }
    }

    private void refreshConversationList() {
        conversationsModel.clear();
        if (selectedServerKey == null) {
            return;
        }

        ServerWorkspace workspace = workspaces.get(selectedServerKey);
        if (workspace == null) {
            return;
        }

        ensureConversation(workspace, GENERAL_CONVERSATION_KEY);

        List<String> pmKeys = new ArrayList<>();
        for (String key : workspace.conversations.keySet()) {
            if (key.startsWith(PM_PREFIX)) {
                pmKeys.add(key);
            }
        }
        pmKeys.sort(String.CASE_INSENSITIVE_ORDER);

        conversationsModel.addElement(conversationLabel(GENERAL_CONVERSATION_KEY));
        for (String key : pmKeys) {
            conversationsModel.addElement(conversationLabel(key));
        }

        if (selectedConversationKey == null || !workspace.conversations.containsKey(selectedConversationKey)) {
            selectedConversationKey = GENERAL_CONVERSATION_KEY;
        }
        workspace.selectedConversationKey = selectedConversationKey;
        selectConversationInList(selectedConversationKey);
    }

    private void selectConversationInList(String conversationKey) {
        String expectedLabel = conversationLabel(conversationKey);
        for (int i = 0; i < conversationsModel.size(); i++) {
            if (conversationsModel.get(i).equals(expectedLabel)) {
                conversationsList.setSelectedIndex(i);
                return;
            }
        }
        if (!conversationsModel.isEmpty()) {
            conversationsList.setSelectedIndex(0);
        }
    }

    private String conversationLabel(String conversationKey) {
        if (GENERAL_CONVERSATION_KEY.equals(conversationKey)) {
            return "General";
        }
        if (conversationKey.startsWith(PM_PREFIX)) {
            return "PM: " + conversationKey.substring(PM_PREFIX.length());
        }
        return conversationKey;
    }

    private String parseConversationKeyFromLabel(String label) {
        if (label == null) {
            return GENERAL_CONVERSATION_KEY;
        }
        String trimmed = label.trim();
        if (trimmed.equalsIgnoreCase("General")) {
            return GENERAL_CONVERSATION_KEY;
        }
        if (trimmed.startsWith("PM:")) {
            String user = trimmed.substring("PM:".length()).trim();
            if (!user.isEmpty()) {
                return pmConversationKey(user);
            }
        }
        return GENERAL_CONVERSATION_KEY;
    }

    private void refreshUsersList() {
        usersModel.clear();
        if (selectedServerKey == null) {
            usersModel.addElement("No users");
            return;
        }

        ServerWorkspace workspace = workspaces.get(selectedServerKey);
        if (workspace == null || workspace.users.isEmpty()) {
            usersModel.addElement("No users");
            return;
        }

        List<String> sorted = new ArrayList<>(workspace.users);
        sorted.removeIf(name -> name == null || name.trim().isEmpty());
        sorted.sort(String.CASE_INSENSITIVE_ORDER);
        if (sorted.isEmpty()) {
            usersModel.addElement("No users");
            return;
        }

        for (String user : sorted) {
            usersModel.addElement(user);
        }
    }

    private String parseUsernameFromUsersRow(String row) {
        if (row == null) {
            return "";
        }
        String trimmed = row.trim();
        if (trimmed.equalsIgnoreCase("No users")) {
            return "";
        }
        return trimmed;
    }

    private void renderNoServerSelected(String message) {
        clearChatDocument();
        appendStyled(message + "\n", statusStyle);
        setConnectionStatus("No server selected", new Color(230, 230, 230));
        lastRenderContextKey = "";
    }

    private void renderCurrentConversation() {
        if (selectedServerKey == null) {
            renderNoServerSelected("Select a server from Active Servers.");
            return;
        }

        ServerWorkspace workspace = workspaces.get(selectedServerKey);
        if (workspace == null) {
            renderNoServerSelected("Select a server from Active Servers.");
            return;
        }

        ensureConversation(workspace, selectedConversationKey);
        List<ChatEntry> entries = workspace.conversations.getOrDefault(selectedConversationKey, Collections.emptyList());

        JScrollBar scrollBar = chatScroll.getVerticalScrollBar();
        boolean nearBottom = isNearBottom();
        int previousValue = scrollBar.getValue();
        int previousMax = scrollBar.getMaximum();
        String renderContext = selectedServerKey + "|" + selectedConversationKey;
        boolean contextChanged = !renderContext.equals(lastRenderContextKey);
        lastRenderContextKey = renderContext;

        clearChatDocument();
        if (entries.isEmpty()) {
            if (GENERAL_CONVERSATION_KEY.equals(selectedConversationKey)) {
                appendStyled("No messages yet. Start the conversation.\n", metaStyle);
            } else {
                String user = conversationTargetUser(selectedConversationKey);
                appendStyled("Private chat with " + user + ". Send your first message.\n", metaStyle);
            }
        } else {
            LocalDate previousDate = null;
            for (ChatEntry entry : entries) {
                LocalDate date = LocalDateTime.ofInstant(
                        Instant.ofEpochMilli(entry.timestampMs),
                        ZoneId.systemDefault()
                ).toLocalDate();
                if (previousDate == null || !previousDate.equals(date)) {
                    appendStyled("----- " + DATE_FORMAT.format(date) + " -----\n", dividerStyle);
                    previousDate = date;
                }
                appendEntryForRender(entry);
            }
        }

        if (contextChanged || nearBottom) {
            scrollToBottom();
        } else {
            restoreScrollPosition(previousValue, previousMax);
        }
    }

    private void appendEntryForRender(ChatEntry entry) {
        switch (entry.type) {
            case SYSTEM:
                appendSystemOrStatusLine(entry, systemStyle);
                return;
            case STATUS:
                appendSystemOrStatusLine(entry, statusStyle);
                return;
            case GENERAL_IN:
                appendMessageLine(entry, entry.sender + ":", otherStyle, otherStyle);
                return;
            case GENERAL_OUT:
                appendMessageLine(entry, "Me:", selfStyle, selfStyle);
                return;
            case PM_IN:
                appendMessageLine(entry, entry.sender + " (PM):", privateStyle, privateStyle);
                return;
            case PM_OUT:
                appendMessageLine(entry, "Me -> " + entry.sender + " (PM):", selfStyle, selfStyle);
                return;
            default:
        }
    }

    private void appendSystemOrStatusLine(ChatEntry entry, Style style) {
        String time = formatTime(entry.timestampMs);
        appendStyled("[" + time + "] ", metaStyle);
        appendStyled(safeText(entry.text), style);
        appendStyled("\n", style);
    }

    private void appendMessageLine(ChatEntry entry, String headerText, Style headerStyle, Style bodyStyle) {
        String time = formatTime(entry.timestampMs);
        String body = safeText(entry.text);
        String suffix = formatDeliverySuffix(entry.deliveryStatus);

        if (body.contains("\n")) {
            appendStyled("[" + time + "] ", metaStyle);
            appendStyled(headerText, headerStyle);
            if (!suffix.isEmpty()) {
                appendStyled(" " + suffix, statusStyle);
            }
            appendStyled("\n", bodyStyle);
            appendStyled(indentMultiline(body, "    "), bodyStyle);
            appendStyled("\n\n", bodyStyle);
            return;
        }

        appendStyled("[" + time + "] ", metaStyle);
        appendStyled(headerText + " ", headerStyle);
        appendStyled(body, bodyStyle);
        if (!suffix.isEmpty()) {
            appendStyled(" " + suffix, statusStyle);
        }
        appendStyled("\n\n", bodyStyle);
    }

    private String indentMultiline(String text, String prefix) {
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            sb.append(prefix).append(lines[i]);
            if (i < lines.length - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private void clearChatDocument() {
        try {
            chatDoc.remove(0, chatDoc.getLength());
        } catch (Exception ignored) {
        }
    }

    private boolean isNearBottom() {
        JScrollBar bar = chatScroll.getVerticalScrollBar();
        int value = bar.getValue();
        int extent = bar.getModel().getExtent();
        int max = bar.getMaximum();
        return value + extent >= max - 24;
    }

    private void scrollToBottom() {
        SwingUtilities.invokeLater(() -> {
            JScrollBar bar = chatScroll.getVerticalScrollBar();
            bar.setValue(bar.getMaximum());
        });
    }

    private void restoreScrollPosition(int previousValue, int previousMax) {
        SwingUtilities.invokeLater(() -> {
            JScrollBar bar = chatScroll.getVerticalScrollBar();
            int newMax = bar.getMaximum();
            int delta = Math.max(0, newMax - previousMax);
            int target = previousValue + delta;
            target = Math.max(0, Math.min(target, newMax));
            bar.setValue(target);
        });
    }

    private void setConnectionStatus(String text, Color background) {
        connectionStatusLabel.setText(text);
        connectionStatusLabel.setBackground(background == null ? new Color(230, 230, 230) : background);
        connectionStatusLabel.setForeground(new Color(20, 20, 20));
    }

    private boolean shouldSuppressSystemMessage(String text) {
        if (text == null) {
            return true;
        }
        String normalized = text.trim().toLowerCase();
        if (normalized.isEmpty()) {
            return true;
        }
        return normalized.endsWith("has joined the chat.")
                || normalized.endsWith("has left the chat.")
                || normalized.startsWith("welcome,")
                || normalized.startsWith("private message sent to ")
                || normalized.startsWith("commands:");
    }

    private void showHelpPopup() {
        String message = ""
                + "Available commands:\n\n"
                + "/help\n"
                + "  Show this help popup.\n\n"
                + "/w <username> <message>\n"
                + "  Send a private message to one user.\n\n"
                + "/who\n"
                + "  Refresh active users list.\n\n"
                + "/stats\n"
                + "  Show server stats.\n\n"
                + "/quit\n"
                + "  Disconnect from current server.\n\n"
                + "Tip: In PM conversation, messages are sent privately automatically.\n"
                + "Tip: Enter sends, Shift+Enter adds a new line.";
        JOptionPane.showMessageDialog(
                this,
                message,
                "Chat Commands",
                JOptionPane.INFORMATION_MESSAGE
        );
    }

    private String pmConversationKey(String username) {
        return PM_PREFIX + username;
    }

    private String conversationTargetUser(String conversationKey) {
        if (conversationKey == null || !conversationKey.startsWith(PM_PREFIX)) {
            return null;
        }
        return conversationKey.substring(PM_PREFIX.length()).trim();
    }

    private String formatTime(long timestampMs) {
        return TIME_FORMAT.format(LocalDateTime.ofInstant(
                Instant.ofEpochMilli(timestampMs),
                ZoneId.systemDefault()
        ));
    }

    private String formatDeliverySuffix(DeliveryStatus status) {
        if (status == null || status == DeliveryStatus.NONE) {
            return "";
        }
        if (status == DeliveryStatus.SENDING) {
            return "[sending]";
        }
        return "[failed]";
    }

    private String safeText(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\r", "");
    }

    private void appendStyled(String text, Style style) {
        try {
            chatDoc.insertString(chatDoc.getLength(), text, style);
        } catch (Exception ignored) {
        }
    }

    private String encodeWireText(String value) {
        if (value == null || value.isEmpty()) {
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
                // Ignore carriage return for cross-platform consistency.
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

    private void showError(String message) {
        JOptionPane.showMessageDialog(this, message, "Error", JOptionPane.ERROR_MESSAGE);
    }

    private static final class InputKeyBindings {
        private InputKeyBindings() {
        }

        static void configure(JTextArea input, Runnable onSend) {
            input.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "send-message");
            input.getActionMap().put("send-message", new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    onSend.run();
                }
            });

            input.getInputMap().put(
                    KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK),
                    "insert-break");
            input.getActionMap().put("insert-break", new DefaultEditorKit.InsertBreakAction());
        }
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            ChatClientUI ui = new ChatClientUI();
            ui.setVisible(true);
        });
    }
}
