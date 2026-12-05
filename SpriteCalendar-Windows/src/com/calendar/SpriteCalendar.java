package com.calendar;

import javax.sound.sampled.*;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class SpriteCalendar extends JFrame {

    private static final String SPRITES_PATH = "/sprites/";
    private static final String SAVE_FILE = "calendar_save.dat";
    private static final String HASH_SALT = "SpriteCal_v1_secret_salt_9f3a";
    private static final int DEFAULT_PORT = 9876;
    private static final String SHARED_DIR = "shared";

    private static final String DIGIT_PREFIX = "digit_";
    private static final String DIGIT_SUFFIX = ".png";
    private static final String DAY_BG_1 = "day_bg_1.png";
    private static final String DAY_BG_2 = "day_bg_2.png";
    private static final String DAY_BG_3 = "day_bg_3.png";
    private static final String DAY_BG_TODAY = "day_bg_selected.png";
    private static final String ARROW_LEFT = "arrow_left.png";
    private static final String ARROW_RIGHT = "arrow_right.png";
    private static final String MONTH_LABEL = "month_label.png";

    private static final int WINDOW_W = 1280;
    private static final int WINDOW_H = 920;

    private static final String[] IMPORTANCE_NAMES = {"Низкая", "Обычная", "Высокая", "Критическая"};
    private static final Color[] IMPORTANCE_COLORS = {
            new Color(120, 120, 120), new Color(40, 40, 40),
            new Color(200, 120, 0), new Color(180, 30, 30)
    };

    private YearMonth currentMonth;
    private final Set<String> deletedDayHashes = new LinkedHashSet<>();
    private final Map<LocalDate, List<EventItem>> events = new HashMap<>();
    private final Map<LocalDate, PollItem> polls = new HashMap<>();
    private final List<String> eventTypes = new ArrayList<>();

    private final ImageIcon[] digitIcons = new ImageIcon[10];
    private final ImageIcon[] dayBgVariants = new ImageIcon[3];
    private ImageIcon dayBgTodayIcon;
    private ImageIcon arrowLeftIcon;
    private ImageIcon arrowRightIcon;
    private ImageIcon monthLabelIcon;
    private final List<ImageIcon> deleteAnimFrames = new ArrayList<>();

    private JPanel daysPanel;
    private JPanel monthYearPanel;
    private JPanel headerPanel;
    private JPanel bottomPanel;
    private JLabel networkStatusLabel;
    private final Random random = new Random();

    private volatile boolean networkRunning = false;
    private ServerSocket serverSocket;
    private final List<PeerConnection> peers = new CopyOnWriteArrayList<>();
    private final DefaultListModel<String> sharedFilesModel = new DefaultListModel<>();
    private JList<String> sharedFilesList;
    private Thread acceptThread;

    private boolean useSprites = false;
    private boolean useFakeVotes = true;

    // Тема главного окна
    private Color themeBg = Color.WHITE;
    private Color themeText = new Color(40, 40, 40);
    private Color themeAccent = new Color(30, 100, 180);
    private Color themeHeader = Color.WHITE;
    private Color themePanel = new Color(250, 250, 252);

    // Тема виджета справа снизу
    private Color widgetBg = new Color(250, 250, 252);
    private Color widgetText = new Color(30, 30, 30);
    private Color widgetBorder = new Color(80, 80, 90);
    private Color widgetAccent = new Color(30, 100, 180);

    private JWindow trayWidget;
    private JPanel trayPanel;
    private JLabel trayTitleLabel;
    private JLabel trayPeersLabel;
    private boolean fullyExiting = false;
    private final Set<String> firedKeys = new HashSet<>();

    private javax.swing.Timer eventCheckTimer;
    private final DefaultListModel<String> agendaModel = new DefaultListModel<>();
    private final List<LocalDate> agendaDates = new ArrayList<>();
    private JPanel agendaPanel;

    public static class EventItem {
        public String text;
        public String colorHex;
        public String type;
        public int importance;
        public String time;
        public String soundPath;
        public String openFilePath;
        public String launchApp;
        public boolean notified;

        public EventItem(String text, String colorHex, String type) {
            this.text = text;
            this.colorHex = colorHex;
            this.type = type;
            this.importance = 1;
            this.time = "";
            this.soundPath = "";
            this.openFilePath = "";
            this.launchApp = "";
            this.notified = false;
        }
    }

    public static class PollItem {
        public String question;
        public List<String> options = new ArrayList<>();
        public List<Integer> votes = new ArrayList<>();
        public boolean voted = false;

        public PollItem(String question, List<String> options, List<Integer> votes) {
            this.question = question;
            this.options = options;
            this.votes = votes;
            this.voted = false;
        }
    }

    private class PeerConnection {
        final Socket socket;
        final BufferedReader in;
        final PrintWriter out;
        final Thread readerThread;
        volatile boolean alive = true;

        PeerConnection(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            this.out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
            this.readerThread = new Thread(this::readLoop, "peer-reader");
            this.readerThread.setDaemon(true);
            this.readerThread.start();
        }

        void readLoop() {
            try {
                String line;
                while (alive && (line = in.readLine()) != null) {
                    if ("SYNC".equals(line)) {
                        StringBuilder body = new StringBuilder();
                        while ((line = in.readLine()) != null && !"END".equals(line)) body.append(line).append("\n");
                        final String data = body.toString();
                        SwingUtilities.invokeLater(() -> applyRemoteState(data));
                    } else if ("PING".equals(line)) {
                        out.println("PONG");
                    } else if ("FILELIST".equals(line)) {
                        List<String> names = new ArrayList<>();
                        while ((line = in.readLine()) != null && !"END".equals(line))
                            if (!line.isBlank()) names.add(line.trim());
                        SwingUtilities.invokeLater(() -> {
                            for (String n : names) if (!containsFileName(n)) sharedFilesModel.addElement(n);
                        });
                    } else if ("GETFILE".equals(line)) {
                        String fileName = in.readLine();
                        if (fileName != null) sendFileToPeer(this, fileName.trim());
                    } else if ("FILEDATA".equals(line)) {
                        String fileName = in.readLine();
                        String sizeStr = in.readLine();
                        String b64 = (sizeStr != null && Integer.parseInt(sizeStr.trim()) > 0) ? in.readLine() : "";
                        String end = in.readLine();
                        if (fileName != null && b64 != null && "ENDFILE".equals(end)) {
                            final String fn = fileName.trim(), data = b64.trim();
                            SwingUtilities.invokeLater(() -> receiveFile(fn, data));
                        }
                    } else if ("LISTFILES".equals(line)) {
                        out.println("FILELIST");
                        try {
                            if (Files.isDirectory(sharedPath())) {
                                try (DirectoryStream<Path> ds = Files.newDirectoryStream(sharedPath())) {
                                    for (Path f : ds)
                                        if (Files.isRegularFile(f)) out.println(f.getFileName().toString());
                                }
                            }
                        } catch (Exception ignored) {}
                        out.println("END");
                        out.flush();
                    }
                }
            } catch (IOException ignored) {
            } finally {
                close();
            }
        }

        void sendSync(String data) {
            try {
                out.println("SYNC");
                for (String line : data.split("\n", -1)) out.println(line);
                out.println("END");
                out.flush();
            } catch (Exception e) {
                close();
            }
        }

        void close() {
            alive = false;
            try { socket.close(); } catch (Exception ignored) {}
            peers.remove(this);
            SwingUtilities.invokeLater(() -> { updateNetworkStatus(); updateTrayPeers(); });
        }
    }

    public SpriteCalendar() {
        currentMonth = YearMonth.now();
        eventTypes.add("Обычное");
        eventTypes.add("Важное");
        eventTypes.add("Работа");
        loadSprites();
        loadSave();
        initUI();
        createTrayWidget();
        applyThemeToMain();
        applyThemeToWidget();
        updateCalendar();
        updateNetworkStatus();
        startEventChecker();
    }

    // ---------- open file / launch ----------
    private void openPath(String path) {
        if (path == null || path.isBlank()) return;
        File f = new File(path);
        if (!f.exists()) {
            JOptionPane.showMessageDialog(this, "Файл не найден:\n" + path);
            return;
        }
        String os = System.getProperty("os.name").toLowerCase();
        try {
            ProcessBuilder pb;
            if (os.contains("win")) {
                pb = new ProcessBuilder("cmd", "/c", "start", "\"\"", f.getAbsolutePath());
            } else if (os.contains("mac")) {
                pb = new ProcessBuilder("open", f.getAbsolutePath());
            } else {
                pb = new ProcessBuilder("xdg-open", f.getAbsolutePath());
            }
            pb.start();
        } catch (Exception e) {
            JOptionPane.showMessageDialog(this, "Не удалось открыть:\n" + e.getMessage());
        }
    }

    /*
    private void launchCommand(String cmd) {
        if (cmd == null || cmd.isBlank()) return;
        String os = System.getProperty("os.name").toLowerCase();
        try { 
            ProcessBuilder pb = os.contains("win")
                    ? new ProcessBuilder("cmd", "/c", cmd)
                    : new ProcessBuilder("bash", "-lc", cmd);
            pb.start();
        } catch (Exception e) {
            JOptionPane.showMessageDialog(this, "Не удалось запустить:\n" + e.getMessage());
        }
    }
         */

    // ---------- theme ----------
    private static String colorToHex(Color c) {
        return String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
    }

    private static Color hexToColor(String hex, Color def) {
        try {
            return Color.decode(hex.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private JButton colorPickerButton(String label, Color initial, java.util.function.Consumer<Color> onPick) {
        JButton btn = new JButton(label);
        btn.setBackground(initial);
        btn.setForeground(contrastText(initial));
        btn.addActionListener(e -> {
            Color chosen = JColorChooser.showDialog(this, label, btn.getBackground());
            if (chosen != null) {
                btn.setBackground(chosen);
                btn.setForeground(contrastText(chosen));
                onPick.accept(chosen);
            }
        });
        return btn;
    }

    private static Color contrastText(Color bg) {
        double y = (0.299 * bg.getRed() + 0.587 * bg.getGreen() + 0.114 * bg.getBlue()) / 255.0;
        return y > 0.6 ? Color.BLACK : Color.WHITE;
    }

    private void applyThemeToMain() {
        getContentPane().setBackground(themeBg);
        if (headerPanel != null) {
            headerPanel.setBackground(themeHeader);
            for (Component c : headerPanel.getComponents()) tintComponent(c, themeHeader, themeText);
        }
        if (daysPanel != null) daysPanel.setBackground(themeBg);
        if (bottomPanel != null) {
            bottomPanel.setBackground(themeBg);
            tintComponent(bottomPanel, themeBg, themeText);
        }
        if (agendaPanel != null) {
            agendaPanel.setBackground(themePanel);
            agendaPanel.setBorder(BorderFactory.createTitledBorder(
                    BorderFactory.createLineBorder(themeAccent),
                    "Ближайшие дни с делами",
                    TitledBorder.LEFT, TitledBorder.TOP,
                    new Font("SansSerif", Font.BOLD, 12), themeText));
        }
        if (monthYearPanel != null) monthYearPanel.setBackground(themeHeader);
        if (networkStatusLabel != null) networkStatusLabel.setForeground(themeAccent);
        repaint();
    }

    private void tintComponent(Component c, Color bg, Color fg) {
        if (c instanceof JPanel) {
            c.setBackground(bg);
            for (Component ch : ((JPanel) c).getComponents()) tintComponent(ch, bg, fg);
        } else if (c instanceof JLabel) {
            c.setForeground(fg);
        }
    }

    private void applyThemeToWidget() {
        if (trayWidget == null || trayPanel == null) return;
        trayPanel.setBackground(widgetBg);
        trayPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(widgetBorder, 2),
                new EmptyBorder(6, 10, 6, 10)));
        if (trayTitleLabel != null) trayTitleLabel.setForeground(widgetText);
        if (trayPeersLabel != null) trayPeersLabel.setForeground(widgetAccent);
        for (Component c : trayPanel.getComponents()) {
            if (c instanceof JPanel) {
                c.setBackground(widgetBg);
                for (Component ch : ((JPanel) c).getComponents()) {
                    if (ch instanceof JLabel) ch.setForeground(widgetText);
                }
            }
        }
        trayWidget.pack();
        trayWidget.repaint();
    }

    // ---------- files / net helpers (same as before, shortened where possible) ----------
    private boolean containsFileName(String name) {
        for (int i = 0; i < sharedFilesModel.size(); i++)
            if (sharedFilesModel.get(i).equals(name)) return true;
        return false;
    }

    private Path sharedPath() {
        Path p = Paths.get(System.getProperty("user.dir"), SHARED_DIR);
        try { Files.createDirectories(p); } catch (Exception ignored) {}
        return p;
    }

    private void refreshLocalSharedList() {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(sharedPath())) {
            for (Path f : ds) {
                if (!Files.isRegularFile(f)) continue;
                String name = f.getFileName().toString();
                if (!containsFileName(name)) sharedFilesModel.addElement(name);
            }
        } catch (Exception ignored) {}
    }

    private void broadcastFileList() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sharedFilesModel.size(); i++) sb.append(sharedFilesModel.get(i)).append("\n");
        for (PeerConnection p : peers) {
            if (!p.alive) continue;
            p.out.println("FILELIST");
            p.out.print(sb);
            p.out.println("END");
            p.out.flush();
        }
    }

    private void requestFileDownload(String fileName) {
        for (PeerConnection p : peers) {
            if (!p.alive) continue;
            p.out.println("GETFILE");
            p.out.println(fileName);
            p.out.flush();
            return;
        }
        JOptionPane.showMessageDialog(this, "Нет подключённых пиров.");
    }

    private void sendFileToPeer(PeerConnection target, String fileName) {
        Path shared = sharedPath();
        Path file = shared.resolve(fileName).normalize();
        if (!file.startsWith(shared) || !Files.isRegularFile(file)) {
            target.out.println("FILEDATA");
            target.out.println(fileName);
            target.out.println("0");
            target.out.println("");
            target.out.println("ENDFILE");
            target.out.flush();
            return;
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            target.out.println("FILEDATA");
            target.out.println(fileName);
            target.out.println(bytes.length);
            target.out.println(Base64.getEncoder().encodeToString(bytes));
            target.out.println("ENDFILE");
            target.out.flush();
        } catch (Exception e) {
            System.err.println("Отправка: " + e.getMessage());
        }
    }

    private void receiveFile(String fileName, String base64) {
        try {
            if (fileName == null || fileName.isEmpty()) return;
            if (fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) return;
            byte[] bytes = (base64 == null || base64.isEmpty()) ? new byte[0] : Base64.getDecoder().decode(base64);
            Files.write(sharedPath().resolve(fileName), bytes);
            if (!containsFileName(fileName)) sharedFilesModel.addElement(fileName);
            JOptionPane.showMessageDialog(this, "Скачан: " + fileName);
        } catch (Exception e) {
            JOptionPane.showMessageDialog(this, "Ошибка приёма: " + e.getMessage());
        }
    }

    private void uploadSharedFile() {
        JFileChooser ch = new JFileChooser();
        if (ch.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        try {
            Path dest = sharedPath().resolve(ch.getSelectedFile().getName());
            Files.copy(ch.getSelectedFile().toPath(), dest, StandardCopyOption.REPLACE_EXISTING);
            String name = dest.getFileName().toString();
            if (!containsFileName(name)) sharedFilesModel.addElement(name);
            broadcastFileList();
            for (PeerConnection p : peers) if (p.alive) sendFileToPeer(p, name);
        } catch (Exception e) {
            JOptionPane.showMessageDialog(this, e.getMessage());
        }
    }

    private void loadSprites() {
        for (int i = 0; i < 10; i++) digitIcons[i] = loadIcon(DIGIT_PREFIX + i + DIGIT_SUFFIX);
        dayBgVariants[0] = loadIcon(DAY_BG_1);
        dayBgVariants[1] = loadIcon(DAY_BG_2);
        dayBgVariants[2] = loadIcon(DAY_BG_3);
        dayBgTodayIcon = loadIcon(DAY_BG_TODAY);
        if (dayBgTodayIcon == null) dayBgTodayIcon = dayBgVariants[0];
        arrowLeftIcon = loadIcon(ARROW_LEFT);
        arrowRightIcon = loadIcon(ARROW_RIGHT);
        monthLabelIcon = loadIcon(MONTH_LABEL);
        for (int i = 0; i < 32; i++) {
            ImageIcon frame = loadIcon("delete_anim/" + i + ".png");
            if (frame == null) break;
            deleteAnimFrames.add(frame);
        }
    }

    private ImageIcon loadIcon(String name) {
        URL url = getClass().getResource(SPRITES_PATH + name);
        return url == null ? null : new ImageIcon(url);
    }

    private Path savePath() {
        return Paths.get(System.getProperty("user.dir"), SAVE_FILE);
    }

    private void loadSave() {
        Path p = savePath();
        if (!Files.exists(p)) return;
        try {
            applyStateText(Files.readString(p, StandardCharsets.UTF_8));
        } catch (Exception e) {
            System.err.println("Загрузка: " + e.getMessage());
        }
    }

    private void applyStateText(String text) {
        deletedDayHashes.clear();
        events.clear();
        polls.clear();
        String section = "";
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length() - 1);
                continue;
            }
            switch (section) {
                case "settings": {
                    String[] kv = line.split("=", 2);
                    if (kv.length != 2) break;
                    String k = kv[0].trim(), v = kv[1].trim();
                    switch (k) {
                        case "sprites" -> useSprites = "1".equals(v);
                        case "fakeVotes" -> useFakeVotes = "1".equals(v);
                        case "themeBg" -> themeBg = hexToColor(v, themeBg);
                        case "themeText" -> themeText = hexToColor(v, themeText);
                        case "themeAccent" -> themeAccent = hexToColor(v, themeAccent);
                        case "themeHeader" -> themeHeader = hexToColor(v, themeHeader);
                        case "themePanel" -> themePanel = hexToColor(v, themePanel);
                        case "widgetBg" -> widgetBg = hexToColor(v, widgetBg);
                        case "widgetText" -> widgetText = hexToColor(v, widgetText);
                        case "widgetBorder" -> widgetBorder = hexToColor(v, widgetBorder);
                        case "widgetAccent" -> widgetAccent = hexToColor(v, widgetAccent);
                    }
                    break;
                }
                case "deleted":
                    deletedDayHashes.add(line);
                    break;
                case "types":
                    if (!eventTypes.contains(line)) eventTypes.add(line);
                    break;
                case "events": {
                    String[] p = line.split("\\|", -1);
                    if (p.length >= 4) {
                        try {
                            LocalDate d = LocalDate.parse(p[0]);
                            EventItem ev = new EventItem(p[1], p[2], p[3]);
                            if (p.length > 4) try { ev.importance = Integer.parseInt(p[4]); } catch (Exception ignored) {}
                            if (p.length > 5) ev.time = p[5];
                            if (p.length > 6) ev.soundPath = p[6];
                            if (p.length > 7) ev.openFilePath = p[7];
                            if (p.length > 8) ev.launchApp = p[8];
                            if (p.length > 9) ev.notified = "1".equals(p[9]);
                            events.computeIfAbsent(d, k -> new ArrayList<>()).add(ev);
                        } catch (Exception ignored) {}
                    }
                    break;
                }
                case "polls": {
                    String[] p = line.split("\\|", -1);
                    if (p.length >= 4) {
                        try {
                            LocalDate d = LocalDate.parse(p[0]);
                            List<String> opts = new ArrayList<>(Arrays.asList(p[2].split(";")));
                            List<Integer> votes = new ArrayList<>();
                            for (String vs : p[3].split(";")) {
                                try { votes.add(Integer.parseInt(vs.trim())); }
                                catch (Exception ignored) { votes.add(0); }
                            }
                            while (votes.size() < opts.size()) votes.add(0);
                            PollItem pi = new PollItem(p[1], opts, votes);
                            if (p.length > 4) pi.voted = "1".equals(p[4].trim());
                            polls.put(d, pi);
                        } catch (Exception ignored) {}
                    }
                    break;
                }
            }
        }
        sortAllEvents();
    }

    private void sortAllEvents() {
        for (List<EventItem> list : events.values()) sortEventList(list);
    }

    private void sortEventList(List<EventItem> list) {
        list.sort((a, b) -> {
            int c = Integer.compare(b.importance, a.importance);
            if (c != 0) return c;
            String ta = (a.time == null || a.time.isEmpty()) ? "99:99" : a.time;
            String tb = (b.time == null || b.time.isEmpty()) ? "99:99" : b.time;
            return ta.compareTo(tb);
        });
    }

    private String buildStateText() {
        StringBuilder sb = new StringBuilder();
        sb.append("# SpriteCalendar save\n[settings]\n");
        sb.append("sprites=").append(useSprites ? "1" : "0").append("\n");
        sb.append("fakeVotes=").append(useFakeVotes ? "1" : "0").append("\n");
        sb.append("themeBg=").append(colorToHex(themeBg)).append("\n");
        sb.append("themeText=").append(colorToHex(themeText)).append("\n");
        sb.append("themeAccent=").append(colorToHex(themeAccent)).append("\n");
        sb.append("themeHeader=").append(colorToHex(themeHeader)).append("\n");
        sb.append("themePanel=").append(colorToHex(themePanel)).append("\n");
        sb.append("widgetBg=").append(colorToHex(widgetBg)).append("\n");
        sb.append("widgetText=").append(colorToHex(widgetText)).append("\n");
        sb.append("widgetBorder=").append(colorToHex(widgetBorder)).append("\n");
        sb.append("widgetAccent=").append(colorToHex(widgetAccent)).append("\n");
        sb.append("[deleted]\n");
        for (String h : deletedDayHashes) sb.append(h).append("\n");
        sb.append("[types]\n");
        for (String t : eventTypes) sb.append(t).append("\n");
        sb.append("[events]\n");
        for (Map.Entry<LocalDate, List<EventItem>> e : events.entrySet()) {
            for (EventItem ev : e.getValue()) {
                sb.append(e.getKey()).append("|").append(esc(ev.text)).append("|")
                        .append(ev.colorHex).append("|").append(esc(ev.type)).append("|")
                        .append(ev.importance).append("|").append(esc(ev.time)).append("|")
                        .append(esc(ev.soundPath)).append("|").append(esc(ev.openFilePath)).append("|")
                        .append(esc(ev.launchApp)).append("|").append(ev.notified ? "1" : "0").append("\n");
            }
        }
        sb.append("[polls]\n");
        for (Map.Entry<LocalDate, PollItem> e : polls.entrySet()) {
            PollItem p = e.getValue();
            List<String> vs = new ArrayList<>();
            for (int v : p.votes) vs.add(String.valueOf(v));
            sb.append(e.getKey()).append("|").append(esc(p.question)).append("|")
                    .append(String.join(";", p.options)).append("|")
                    .append(String.join(";", vs)).append("|")
                    .append(p.voted ? "1" : "0").append("\n");
        }
        return sb.toString();
    }

    private void saveAll() {
        try {
            Files.write(savePath(), buildStateText().getBytes(StandardCharsets.UTF_8));
            broadcastSync(buildStateText());
        } catch (Exception e) {
            System.err.println("Сохранение: " + e.getMessage());
        }
    }

    private void applyRemoteState(String data) {
        applyStateText(data);
        try { Files.write(savePath(), data.getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) {}
        applyThemeToMain();
        applyThemeToWidget();
        updateCalendar();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("|", "/").replace("\n", " ").replace(";", ",");
    }

    private String hashDay(LocalDate date) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest((date + "|" + HASH_SALT).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : dig) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return date + "_fb";
        }
    }

    private boolean isDeleted(LocalDate date) {
        return deletedDayHashes.contains(hashDay(date));
    }

    private int deletedCount() { return deletedDayHashes.size(); }

    private void broadcastSync(String data) {
        for (PeerConnection p : peers) if (p.alive) p.sendSync(data);
    }

    private int alivePeers() {
        int n = 0;
        for (PeerConnection p : peers) if (p.alive) n++;
        return n;
    }

    private void startHost(int port) {
        stopNetwork();
        try {
            serverSocket = new ServerSocket(port);
            networkRunning = true;
            acceptThread = new Thread(() -> {
                while (networkRunning) {
                    try {
                        Socket s = serverSocket.accept();
                        PeerConnection peer = new PeerConnection(s);
                        peers.add(peer);
                        peer.sendSync(buildStateText());
                        peer.out.println("FILELIST");
                        for (int i = 0; i < sharedFilesModel.size(); i++) peer.out.println(sharedFilesModel.get(i));
                        peer.out.println("END");
                        peer.out.flush();
                        SwingUtilities.invokeLater(() -> { updateNetworkStatus(); updateTrayPeers(); });
                    } catch (IOException e) {
                        if (networkRunning) break;
                    }
                }
            }, "accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            updateNetworkStatus();
            updateTrayPeers();
            JOptionPane.showMessageDialog(this, "Хост: порт " + port);
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage());
        }
    }

    private void joinHost(String host, int port) {
        stopNetwork();
        new Thread(() -> {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, port), 5000);
                PeerConnection peer = new PeerConnection(s);
                peers.add(peer);
                networkRunning = true;
                peer.sendSync(buildStateText());
                SwingUtilities.invokeLater(() -> {
                    refreshLocalSharedList();
                    broadcastFileList();
                    updateNetworkStatus();
                    updateTrayPeers();
                });
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, e.getMessage()));
            }
        }, "join").start();
    }

    private void stopNetwork() {
        networkRunning = false;
        for (PeerConnection p : new ArrayList<>(peers)) p.close();
        peers.clear();
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
        }
        updateNetworkStatus();
        updateTrayPeers();
    }

    private void updateNetworkStatus() {
        if (networkStatusLabel == null) return;
        int n = alivePeers();
        if (serverSocket != null && !serverSocket.isClosed()) {
            networkStatusLabel.setText("Хост · пиров: " + n);
            networkStatusLabel.setForeground(themeAccent);
        } else if (n > 0) {
            networkStatusLabel.setText("Клиент · подключено");
            networkStatusLabel.setForeground(themeAccent);
        } else {
            networkStatusLabel.setText("Офлайн");
            networkStatusLabel.setForeground(Color.GRAY);
        }
    }

    // ---------- tray ----------
    private void createTrayWidget() {
        trayWidget = new JWindow();
        trayWidget.setAlwaysOnTop(true);
        trayPanel = new JPanel(new BorderLayout(6, 4));
        trayTitleLabel = new JLabel("Календарь");
        trayTitleLabel.setFont(new Font("SansSerif", Font.BOLD, 12));
        trayPeersLabel = new JLabel("Пиров: 0");
        trayPeersLabel.setFont(new Font("SansSerif", Font.PLAIN, 11));
        JButton openBtn = new JButton("Открыть");
        openBtn.setMargin(new Insets(2, 6, 2, 6));
        openBtn.addActionListener(e -> {
            setVisible(true);
            setExtendedState(NORMAL);
            toFront();
        });
        JButton exitBtn = new JButton("Выход");
        exitBtn.setMargin(new Insets(2, 6, 2, 6));
        exitBtn.setForeground(new Color(160, 40, 40));
        exitBtn.addActionListener(e -> fullExit());
        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.add(trayTitleLabel, BorderLayout.WEST);
        top.add(trayPeersLabel, BorderLayout.EAST);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        btns.setOpaque(false);
        btns.add(openBtn);
        btns.add(exitBtn);
        trayPanel.add(top, BorderLayout.NORTH);
        trayPanel.add(btns, BorderLayout.SOUTH);
        trayWidget.setContentPane(trayPanel);
        trayWidget.pack();
        positionTrayWidget();
        trayWidget.setVisible(true);
        final Point[] drag = {null};
        trayPanel.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { drag[0] = e.getPoint(); }
            @Override public void mouseReleased(MouseEvent e) { drag[0] = null; }
        });
        trayPanel.addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (drag[0] == null) return;
                Point loc = trayWidget.getLocation();
                trayWidget.setLocation(loc.x + e.getX() - drag[0].x, loc.y + e.getY() - drag[0].y);
            }
        });
        applyThemeToWidget();
    }

    private void positionTrayWidget() {
        Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration());
        trayWidget.pack();
        trayWidget.setLocation(screen.width - trayWidget.getWidth() - 16 - insets.right,
                screen.height - trayWidget.getHeight() - 16 - insets.bottom);
    }

    private void updateTrayPeers() {
        if (trayPeersLabel != null) trayPeersLabel.setText("Пиров: " + alivePeers());
    }

    private void fullExit() {
        fullyExiting = true;
        if (eventCheckTimer != null) eventCheckTimer.stop();
        stopNetwork();
        if (trayWidget != null) trayWidget.dispose();
        dispose();
        System.exit(0);
    }

    private void hideToBackground() {
        setVisible(false);
        if (trayWidget != null) {
            positionTrayWidget();
            trayWidget.setVisible(true);
        }
    }

    // ---------- notifications ----------
    private void startEventChecker() {
        eventCheckTimer = new javax.swing.Timer(15_000, e -> checkDueItems());
        eventCheckTimer.setRepeats(true);
        eventCheckTimer.start();
        javax.swing.Timer once = new javax.swing.Timer(2000, e -> checkDueItems());
        once.setRepeats(false);
        once.start();
    }

    private void checkDueItems() {
        LocalDate today = LocalDate.now();
        LocalTime now = LocalTime.now();
        String nowHm = String.format("%02d:%02d", now.getHour(), now.getMinute());
        for (EventItem ev : events.getOrDefault(today, Collections.emptyList())) {
            if (ev.time == null || ev.time.isEmpty()) continue;
            String key = "E|" + today + "|" + ev.text + "|" + ev.time;
            if (firedKeys.contains(key) || ev.notified) continue;
            if (ev.time.compareTo(nowHm) <= 0) {
                firedKeys.add(key);
                ev.notified = true;
                showNotification("Событие", ev.text, ev.importance, ev.soundPath, ev.openFilePath, ev.launchApp);
                saveAll();
            }
        }
    }

    private void showNotification(String kind, String title, int importance, String soundPath,
                                  String openFile, String launchApp) {
        JWindow note = new JWindow();
        note.setAlwaysOnTop(true);
        JPanel p = new JPanel(new BorderLayout(8, 6));
        Color border = importance >= 3 ? new Color(180, 40, 40)
                : importance == 2 ? new Color(220, 140, 40) : themeAccent;
        p.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(border, 3), new EmptyBorder(10, 12, 10, 12)));
        p.setBackground(themePanel);
        JLabel kindLbl = new JLabel(kind);
        kindLbl.setFont(new Font("SansSerif", Font.BOLD, 11));
        kindLbl.setForeground(border);
        JLabel titleLbl = new JLabel("<html><body style='width:220px'>" + title + "</body></html>");
        titleLbl.setForeground(themeText);
        JPanel text = new JPanel();
        text.setLayout(new BoxLayout(text, BoxLayout.Y_AXIS));
        text.setOpaque(false);
        text.add(kindLbl);
        text.add(titleLbl);
        p.add(text, BorderLayout.CENTER);
        JButton close = new JButton("×");
        close.addActionListener(e -> note.dispose());
        p.add(close, BorderLayout.EAST);
        note.setContentPane(p);
        note.pack();
        Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration());
        note.setLocation(screen.width - note.getWidth() - 20 - insets.right,
                screen.height - note.getHeight() - 80 - insets.bottom);
        note.setVisible(true);
        playSound(soundPath);
        openPath(openFile);
        //launchCommand(launchApp);
        javax.swing.Timer hide = new javax.swing.Timer(12000, e -> note.dispose());
        hide.setRepeats(false);
        hide.start();
    }

    private void playSound(String path) {
        new Thread(() -> {
            try {
                if (path != null && !path.isEmpty() && Files.isRegularFile(Paths.get(path))) {
                    AudioInputStream ais = AudioSystem.getAudioInputStream(new File(path));
                    Clip clip = AudioSystem.getClip();
                    clip.open(ais);
                    clip.start();
                } else {
                    Toolkit.getDefaultToolkit().beep();
                }
            } catch (Exception e) {
                Toolkit.getDefaultToolkit().beep();
            }
        }, "sound").start();
    }

    // ---------- settings ----------
    private void openSettings() {
        JDialog d = new JDialog(this, "Настройки", true);
        d.setSize(480, 520);
        d.setLocationRelativeTo(this);
        d.setLayout(new BorderLayout(8, 8));
        d.getContentPane().setBackground(themeBg);

        JPanel form = new JPanel();
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        form.setBorder(new EmptyBorder(12, 16, 8, 16));
        form.setBackground(themeBg);

        JCheckBox spritesCb = new JCheckBox("Сделать календарь скучным", useSprites);
        JCheckBox fakeCb = new JCheckBox("Митоз", useFakeVotes);
        spritesCb.setOpaque(false);
        fakeCb.setOpaque(false);
        form.add(spritesCb);
        form.add(fakeCb);
        form.add(Box.createVerticalStrut(10));

        form.add(new JLabel("Тема главного окна (RGB-круг):"));
        form.add(Box.createVerticalStrut(4));
        JPanel themeRow = new JPanel(new GridLayout(0, 1, 4, 4));
        themeRow.setOpaque(false);
        themeRow.add(colorPickerButton("Фон окна", themeBg, c -> themeBg = c));
        themeRow.add(colorPickerButton("Текст", themeText, c -> themeText = c));
        themeRow.add(colorPickerButton("Акцент", themeAccent, c -> themeAccent = c));
        themeRow.add(colorPickerButton("Шапка", themeHeader, c -> themeHeader = c));
        themeRow.add(colorPickerButton("Панели", themePanel, c -> themePanel = c));
        form.add(themeRow);

        form.add(Box.createVerticalStrut(12));
        form.add(new JLabel("Тема виджета справа снизу:"));
        form.add(Box.createVerticalStrut(4));
        JPanel widgetRow = new JPanel(new GridLayout(0, 1, 4, 4));
        widgetRow.setOpaque(false);
        widgetRow.add(colorPickerButton("Фон виджета", widgetBg, c -> widgetBg = c));
        widgetRow.add(colorPickerButton("Текст виджета", widgetText, c -> widgetText = c));
        widgetRow.add(colorPickerButton("Рамка виджета", widgetBorder, c -> widgetBorder = c));
        widgetRow.add(colorPickerButton("Акцент виджета", widgetAccent, c -> widgetAccent = c));
        form.add(widgetRow);

        d.add(new JScrollPane(form), BorderLayout.CENTER);

        JButton ok = new JButton("Сохранить");
        ok.addActionListener(e -> {
            useSprites = spritesCb.isSelected();
            useFakeVotes = fakeCb.isSelected();
            saveAll();
            applyThemeToMain();
            applyThemeToWidget();
            updateCalendar();
            d.dispose();
        });
        JPanel bp = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        bp.setBackground(themeBg);
        bp.add(ok);
        d.add(bp, BorderLayout.SOUTH);
        d.setVisible(true);
    }

    private void openNetworkMenu() {
        refreshLocalSharedList();
        JDialog d = new JDialog(this, "Сеть", true);
        d.setSize(520, 400);
        d.setLocationRelativeTo(this);
        d.setLayout(new BorderLayout(8, 8));
        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setBorder(new EmptyBorder(10, 12, 6, 12));
        JTextField portField = new JTextField(String.valueOf(DEFAULT_PORT), 6);
        JTextField ipField = new JTextField("127.0.0.1", 14);
        JPanel pr = new JPanel(new FlowLayout(FlowLayout.LEFT));
        pr.add(new JLabel("Порт:")); pr.add(portField);
        JPanel ir = new JPanel(new FlowLayout(FlowLayout.LEFT));
        ir.add(new JLabel("IP:")); ir.add(ipField);
        top.add(pr); top.add(ir);
        d.add(top, BorderLayout.NORTH);

        sharedFilesList = new JList<>(sharedFilesModel);
        d.add(new JScrollPane(sharedFilesList), BorderLayout.CENTER);
        JPanel south = new JPanel(new FlowLayout());
        JButton host = new JButton("Хост");
        JButton join = new JButton("Подкл.");
        JButton stop = new JButton("Стоп");
        JButton up = new JButton("Загрузить");
        JButton dl = new JButton("Скачать");
        host.addActionListener(e -> {
            int port = DEFAULT_PORT;
            try { port = Integer.parseInt(portField.getText().trim()); } catch (Exception ignored) {}
            startHost(port);
        });
        join.addActionListener(e -> {
            int port = DEFAULT_PORT;
            try { port = Integer.parseInt(portField.getText().trim()); } catch (Exception ignored) {}
            joinHost(ipField.getText().trim().isEmpty() ? "127.0.0.1" : ipField.getText().trim(), port);
        });
        stop.addActionListener(e -> stopNetwork());
        up.addActionListener(e -> uploadSharedFile());
        dl.addActionListener(e -> {
            String n = sharedFilesList.getSelectedValue();
            if (n != null) requestFileDownload(n);
        });
        south.add(host); south.add(join); south.add(stop); south.add(up); south.add(dl);
        d.add(south, BorderLayout.SOUTH);
        d.setVisible(true);
    }

    // ---------- UI ----------
    private void initUI() {
        setTitle("Sprite Calendar");
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        setResizable(false);
        setSize(WINDOW_W, WINDOW_H);
        setLocationRelativeTo(null);
        setLayout(new BorderLayout(0, 0));

        headerPanel = new JPanel(new BorderLayout());
        headerPanel.setBorder(BorderFactory.createEmptyBorder(12, 16, 8, 30));
        headerPanel.setPreferredSize(new Dimension(WINDOW_W, 90));

        JPanel leftHeader = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        leftHeader.setOpaque(false);
        JButton settingsBtn = new JButton("Настройки");
        settingsBtn.setFocusPainted(false);
        settingsBtn.addActionListener(e -> openSettings());
        leftHeader.add(settingsBtn);
        JButton netBtn = new JButton("Сеть");
        netBtn.setFocusPainted(false);
        netBtn.addActionListener(e -> openNetworkMenu());
        leftHeader.add(netBtn);
        networkStatusLabel = new JLabel("Офлайн");
        leftHeader.add(networkStatusLabel);
        headerPanel.add(leftHeader, BorderLayout.WEST);

        monthYearPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 6));
        monthYearPanel.setOpaque(false);
        headerPanel.add(monthYearPanel, BorderLayout.CENTER);
        add(headerPanel, BorderLayout.NORTH);

        daysPanel = new JPanel(new GridLayout(0, 7, 6, 4));
        daysPanel.setBorder(BorderFactory.createEmptyBorder(6, 40, 10, 40));
        add(daysPanel, BorderLayout.CENTER);

        bottomPanel = new JPanel(new BorderLayout());
        bottomPanel.setPreferredSize(new Dimension(WINDOW_W, 170));

        agendaPanel = new JPanel(new BorderLayout());
        agendaPanel.setPreferredSize(new Dimension(320, 160));
        JList<String> agendaList = new JList<>(agendaModel);
        agendaList.setFont(new Font("SansSerif", Font.PLAIN, 12));
        agendaList.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                int i = agendaList.getSelectedIndex();
                if (i >= 0 && i < agendaDates.size()) openDayMenu(agendaDates.get(i));
            }
        });
        agendaPanel.add(new JScrollPane(agendaList), BorderLayout.CENTER);
        bottomPanel.add(agendaPanel, BorderLayout.WEST);

        JPanel arrows = new JPanel(new FlowLayout(FlowLayout.CENTER, 80, 40));
        arrows.setOpaque(false);
        JButton prevBtn = createSpriteButton(arrowLeftIcon, "◀");
        prevBtn.addActionListener(e -> { currentMonth = currentMonth.minusMonths(1); updateCalendar(); });
        JButton nextBtn = createSpriteButton(arrowRightIcon, "▶");
        nextBtn.addActionListener(e -> { currentMonth = currentMonth.plusMonths(1); updateCalendar(); });
        arrows.add(prevBtn);
        arrows.add(nextBtn);
        bottomPanel.add(arrows, BorderLayout.CENTER);
        add(bottomPanel, BorderLayout.SOUTH);

        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (!fullyExiting) hideToBackground();
            }
        });
    }

    private JButton createSpriteButton(ImageIcon icon, String fallbackText) {
        JButton btn = new JButton();
        if (!useSprites && icon != null) {
            btn.setIcon(icon);
            btn.setPreferredSize(new Dimension(Math.max(icon.getIconWidth() + 16, 70),
                    Math.max(icon.getIconHeight() + 16, 70)));
        } else {
            btn.setText(fallbackText);
            btn.setFont(new Font("SansSerif", Font.BOLD, 32));
            btn.setPreferredSize(new Dimension(80, 70));
        }
        btn.setBorderPainted(false);
        btn.setContentAreaFilled(false);
        btn.setFocusPainted(false);
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return btn;
    }

    private void updateCalendar() {
        updateHeader();
        daysPanel.removeAll();
        for (String d : new String[]{"Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс"}) {
            JLabel lbl = new JLabel(d, SwingConstants.CENTER);
            lbl.setForeground(themeText);
            lbl.setFont(new Font("SansSerif", Font.BOLD, 18));
            daysPanel.add(lbl);
        }
        LocalDate first = currentMonth.atDay(1);
        int dow = first.getDayOfWeek().getValue();
        for (int i = 1; i < dow; i++) {
            JPanel empty = new JPanel();
            empty.setOpaque(false);
            daysPanel.add(empty);
        }
        LocalDate today = LocalDate.now();
        for (int day = 1; day <= currentMonth.lengthOfMonth(); day++) {
            LocalDate date = currentMonth.atDay(day);
            if (isDeleted(date)) {
                JPanel empty = new JPanel();
                empty.setOpaque(false);
                daysPanel.add(empty);
                continue;
            }
            boolean isToday = date.equals(today);
            boolean hasEvents = events.containsKey(date) && !events.get(date).isEmpty();
            boolean hasPoll = polls.containsKey(date);
            JPanel cell = createDayCell(day, isToday, hasEvents, hasPoll);
            final LocalDate cd = date;
            cell.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) { openDayMenu(cd); }
            });
            daysPanel.add(cell);
        }
        daysPanel.revalidate();
        daysPanel.repaint();
        refreshAgenda();
    }

    private void refreshAgenda() {
        agendaModel.clear();
        agendaDates.clear();
        LocalDate today = LocalDate.now();
        TreeSet<LocalDate> dates = new TreeSet<>();
        for (LocalDate d : events.keySet()) {
            if (!isDeleted(d) && !events.get(d).isEmpty() && !d.isBefore(today)) dates.add(d);
        }
        for (LocalDate d : polls.keySet()) {
            if (!isDeleted(d) && !d.isBefore(today)) dates.add(d);
        }
        for (LocalDate d : dates) {
            long diff = ChronoUnit.DAYS.between(today, d);
            String when = diff == 0 ? "сегодня" : diff == 1 ? "завтра" : "+" + diff + " дн.";
            int nEv = events.getOrDefault(d, Collections.emptyList()).size();
            boolean hp = polls.containsKey(d);
            StringBuilder sb = new StringBuilder();
            sb.append(d).append("  (").append(when).append(")");
            if (nEv > 0) sb.append("  · ").append(nEv).append(" соб.");
            if (hp) sb.append("  · опрос");
            agendaModel.addElement(sb.toString());
            agendaDates.add(d);
        }
    }

    private void updateHeader() {
        monthYearPanel.removeAll();
        int month = currentMonth.getMonthValue();
        int year = currentMonth.getYear();
        if (month >= 10) monthYearPanel.add(makeDigitLabel(month / 10));
        monthYearPanel.add(makeDigitLabel(month % 10));
        monthYearPanel.add(Box.createHorizontalStrut(16));
        monthYearPanel.add(makeDigitLabel(year / 1000));
        monthYearPanel.add(makeDigitLabel((year / 100) % 10));
        monthYearPanel.add(makeDigitLabel((year / 10) % 10));
        monthYearPanel.add(makeDigitLabel(year % 10));
        JLabel nameLbl = new JLabel("  " + currentMonth.getMonth()
                .getDisplayName(TextStyle.FULL_STANDALONE, new Locale("ru")));
        nameLbl.setForeground(themeText);
        nameLbl.setFont(new Font("SansSerif", Font.PLAIN, 22));
        monthYearPanel.add(nameLbl);
        monthYearPanel.revalidate();
        monthYearPanel.repaint();
    }

    private JLabel makeDigitLabel(int digit) {
        if (!useSprites && digitIcons[digit] != null) return new JLabel(digitIcons[digit]);
        JLabel lbl = new JLabel(String.valueOf(digit));
        lbl.setFont(new Font("SansSerif", Font.BOLD, 28));
        lbl.setForeground(themeText);
        return lbl;
    }

    private JPanel createDayCell(int day, boolean isToday, boolean hasEvents, boolean hasPoll) {
        JPanel cell = new JPanel(new GridBagLayout());
        cell.setOpaque(false);
        cell.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        ImageIcon bg = null;
        if (!useSprites) {
            if (isToday && dayBgTodayIcon != null) bg = dayBgTodayIcon;
            else {
                int idx = Math.floorMod(day * 31 + currentMonth.getMonthValue() * 7, 3);
                bg = dayBgVariants[idx];
            }
        }
        if (bg != null) {
            JLabel bgLabel = new JLabel(bg);
            bgLabel.setLayout(new GridBagLayout());
            bgLabel.add(buildDayContent(day, hasEvents, hasPoll));
            cell.add(bgLabel);
        } else {
            cell.setBackground(themePanel);
            cell.setOpaque(true);
            cell.setBorder(BorderFactory.createLineBorder(
                    isToday ? themeAccent : new Color(200, 200, 200), isToday ? 2 : 1));
            cell.add(buildDayContent(day, hasEvents, hasPoll));
        }
        return cell;
    }

    private JPanel buildDayContent(int day, boolean hasEvents, boolean hasPoll) {
        JPanel content = new JPanel();
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.setOpaque(false);
        JPanel dig = createDigitPanel(day);
        dig.setAlignmentX(Component.CENTER_ALIGNMENT);
        content.add(dig);
        if (hasEvents || hasPoll) {
            content.add(Box.createVerticalStrut(4));
            JPanel dots = new JPanel(new FlowLayout(FlowLayout.CENTER, 3, 0));
            dots.setOpaque(false);
            if (hasEvents) dots.add(dot(new Color(255, 140, 0)));
            if (hasPoll) dots.add(dot(themeAccent));
            dots.setAlignmentX(Component.CENTER_ALIGNMENT);
            content.add(dots);
        }
        return content;
    }

    private JPanel dot(Color c) {
        JPanel d = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g;
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(c);
                g2.fillOval(0, 0, 8, 8);
            }
        };
        d.setPreferredSize(new Dimension(8, 8));
        d.setOpaque(false);
        return d;
    }

    private JPanel createDigitPanel(int number) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.CENTER, 1, 0));
        p.setOpaque(false);
        if (number >= 10) p.add(makeDigitLabel(number / 10));
        p.add(makeDigitLabel(number % 10));
        return p;
    }

    // ---------- day menu ----------
    private void openDayMenu(LocalDate date) {
        JDialog dialog = new JDialog(this, "День — " + date, true);
        dialog.setSize(560, 620);
        dialog.setLocationRelativeTo(this);
        dialog.setLayout(new BorderLayout(10, 10));
        dialog.getContentPane().setBackground(themeBg);

        JPanel center = new JPanel();
        center.setLayout(new BoxLayout(center, BoxLayout.Y_AXIS));
        center.setBackground(themeBg);
        center.setBorder(new EmptyBorder(12, 16, 8, 16));

        PollItem poll = polls.get(date);
        JPanel pollPanel = new JPanel();
        pollPanel.setLayout(new BoxLayout(pollPanel, BoxLayout.Y_AXIS));
        pollPanel.setBackground(themePanel);
        pollPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(themeAccent), new EmptyBorder(10, 12, 10, 12)));
        pollPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        refreshPollPanel(pollPanel, poll, date, dialog);
        center.add(pollPanel);
        center.add(Box.createVerticalStrut(12));

        JLabel evTitle = new JLabel("События");
        evTitle.setFont(new Font("SansSerif", Font.BOLD, 15));
        evTitle.setForeground(themeText);
        evTitle.setAlignmentX(Component.LEFT_ALIGNMENT);
        center.add(evTitle);
        center.add(Box.createVerticalStrut(6));

        DefaultListModel<String> listModel = new DefaultListModel<>();
        List<EventItem> evList = events.computeIfAbsent(date, k -> new ArrayList<>());
        sortEventList(evList);
        for (EventItem ev : evList) listModel.addElement(formatEventLine(ev));
        JList<String> eventList = new JList<>(listModel);
        eventList.setFont(new Font("SansSerif", Font.PLAIN, 13));
        JScrollPane scroll = new JScrollPane(eventList);
        scroll.setPreferredSize(new Dimension(500, 180));
        scroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        center.add(scroll);
        dialog.add(new JScrollPane(center), BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 8));
        buttons.setBackground(themeBg);
        JButton addEventBtn = new JButton("Добавить");
        JButton editEventBtn = new JButton("Изменить");
        JButton delEventBtn = new JButton("Удалить событие");
        JButton addPollBtn = new JButton("Опрос");
        JButton deleteDayBtn = new JButton("Удалить день");
        deleteDayBtn.setForeground(new Color(180, 40, 40));

        addEventBtn.addActionListener(e -> showEventDialog(date, listModel, evList, -1));
        editEventBtn.addActionListener(e -> {
            int i = eventList.getSelectedIndex();
            if (i < 0) { JOptionPane.showMessageDialog(dialog, "Выбери событие"); return; }
            showEventDialog(date, listModel, evList, i);
        });
        delEventBtn.addActionListener(e -> {
            int i = eventList.getSelectedIndex();
            if (i < 0) { JOptionPane.showMessageDialog(dialog, "Выбери событие"); return; }
            evList.remove(i);
            if (evList.isEmpty()) events.remove(date);
            listModel.clear();
            for (EventItem ev : evList) listModel.addElement(formatEventLine(ev));
            saveAll();
            updateCalendar();
        });
        addPollBtn.addActionListener(e -> showAddPollDialog(date, pollPanel, dialog));
        deleteDayBtn.addActionListener(e -> {
            if (JOptionPane.showConfirmDialog(dialog, "Удалить день?", "Подтверждение",
                    JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                dialog.dispose();
                playDeleteAnimationAndRemove(date);
            }
        });
        buttons.add(addEventBtn);
        buttons.add(editEventBtn);
        buttons.add(delEventBtn);
        buttons.add(addPollBtn);
        buttons.add(deleteDayBtn);
        dialog.add(buttons, BorderLayout.SOUTH);
        dialog.setVisible(true);
    }

    private String formatEventLine(EventItem ev) {
        String t = (ev.time == null || ev.time.isEmpty()) ? "--:--" : ev.time;
        return t + "  [" + IMPORTANCE_NAMES[Math.max(0, Math.min(3, ev.importance))] + "] [" + ev.type + "] " + ev.text;
    }

    private void refreshPollPanel(JPanel pollPanel, PollItem poll, LocalDate date, JDialog dialog) {
        pollPanel.removeAll();
        if (poll == null) {
            JLabel empty = new JLabel("Опроса нет");
            empty.setForeground(Color.GRAY);
            pollPanel.add(empty);
        } else {
            pollPanel.add(new JLabel("<html><b>Опрос:</b> " + poll.question + "</html>"));
            pollPanel.add(Box.createVerticalStrut(6));
            if (!poll.voted) {
                for (int i = 0; i < poll.options.size(); i++) {
                    final int index = i;
                    JButton optBtn = new JButton(poll.options.get(i));
                    optBtn.setAlignmentX(Component.LEFT_ALIGNMENT);
                    optBtn.addActionListener(e -> {
                        while (poll.votes.size() <= index) poll.votes.add(0);
                        poll.votes.set(index, poll.votes.get(index) + 1);
                        poll.voted = true;
                        saveAll();
                        refreshPollPanel(pollPanel, poll, date, dialog);
                        updateCalendar();
                    });
                    pollPanel.add(optBtn);
                    pollPanel.add(Box.createVerticalStrut(3));
                }
            } else {
                int total = 0;
                for (int v : poll.votes) total += v;
                for (int i = 0; i < poll.options.size(); i++) {
                    int v = i < poll.votes.size() ? poll.votes.get(i) : 0;
                    int pct = total > 0 ? v * 100 / total : 0;
                    pollPanel.add(new JLabel(String.format("  %s — %d (%d%%)", poll.options.get(i), v, pct)));
                }
            }
            JPanel pollBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
            pollBtns.setOpaque(false);
            JButton editP = new JButton("Изменить опрос");
            JButton delP = new JButton("Удалить опрос");
            editP.addActionListener(e -> {
                String q = JOptionPane.showInputDialog(dialog, "Вопрос:", poll.question);
                if (q != null && !q.isBlank()) {
                    poll.question = q.trim();
                    poll.voted = false;
                    saveAll();
                    refreshPollPanel(pollPanel, poll, date, dialog);
                    updateCalendar();
                }
            });
            delP.addActionListener(e -> {
                polls.remove(date);
                saveAll();
                refreshPollPanel(pollPanel, null, date, dialog);
                updateCalendar();
            });
            pollBtns.add(editP);
            pollBtns.add(delP);
            pollPanel.add(Box.createVerticalStrut(6));
            pollPanel.add(pollBtns);
        }
        pollPanel.revalidate();
        pollPanel.repaint();
    }

    /** index < 0 = новое, иначе редактирование */
    private void showEventDialog(LocalDate date, DefaultListModel<String> listModel,
                                 List<EventItem> evList, int index) {
        boolean edit = index >= 0;
        EventItem old = edit ? evList.get(index) : null;
        JDialog d = new JDialog(this, edit ? "Изменить событие" : "Новое событие", true);
        d.setSize(460, 420);
        d.setLocationRelativeTo(this);
        d.setLayout(new BorderLayout());
        JPanel form = new JPanel(new GridBagLayout());
        form.setBorder(new EmptyBorder(12, 14, 8, 14));
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(4, 4, 4, 4);
        gc.fill = GridBagConstraints.HORIZONTAL;

        int r = 0;
        gc.gridx = 0; gc.gridy = r; gc.weightx = 0; form.add(new JLabel("Текст:"), gc);
        gc.gridx = 1; gc.weightx = 1;
        JTextField textField = new JTextField(edit ? old.text : "", 22);
        form.add(textField, gc);

        r++; gc.gridx = 0; gc.gridy = r; gc.weightx = 0; form.add(new JLabel("Тип:"), gc);
        gc.gridx = 1; gc.weightx = 1;
        JComboBox<String> typeBox = new JComboBox<>(eventTypes.toArray(new String[0]));
        typeBox.setEditable(true);
        if (edit) typeBox.setSelectedItem(old.type);
        form.add(typeBox, gc);

        r++; gc.gridx = 0; gc.gridy = r; gc.weightx = 0; form.add(new JLabel("Важность:"), gc);
        gc.gridx = 1; gc.weightx = 1;
        JComboBox<String> impBox = new JComboBox<>(IMPORTANCE_NAMES);
        impBox.setSelectedIndex(edit ? Math.max(0, Math.min(3, old.importance)) : 1);
        form.add(impBox, gc);

        r++; gc.gridx = 0; gc.gridy = r; gc.weightx = 0; form.add(new JLabel("Время ЧЧ:ММ:"), gc);
        gc.gridx = 1; gc.weightx = 1;
        JTextField timeField = new JTextField(edit && old.time != null ? old.time : "");
        form.add(timeField, gc);

        String[] colorNames = {"Чёрный", "Красный", "Синий", "Зелёный", "Оранжевый", "Фиолетовый"};
        String[] colorVals = {"#222222", "#CC2222", "#2244AA", "#228822", "#DD6600", "#7722AA"};
        r++; gc.gridx = 0; gc.gridy = r; gc.weightx = 0; form.add(new JLabel("Цвет:"), gc);
        gc.gridx = 1; gc.weightx = 1;
        JComboBox<String> colorBox = new JComboBox<>(colorNames);
        if (edit) {
            for (int i = 0; i < colorVals.length; i++)
                if (colorVals[i].equalsIgnoreCase(old.colorHex)) { colorBox.setSelectedIndex(i); break; }
        }
        form.add(colorBox, gc);

        r++; gc.gridx = 0; gc.gridy = r; gc.weightx = 0; form.add(new JLabel("Файл:"), gc);
        gc.gridx = 1; gc.weightx = 1;
        JPanel fileRow = new JPanel(new BorderLayout(4, 0));
        JTextField fileField = new JTextField(edit ? nullToEmpty(old.openFilePath) : "");
        JButton fb = new JButton("…");
        fb.addActionListener(e -> {
            JFileChooser ch = new JFileChooser();
            if (ch.showOpenDialog(d) == JFileChooser.APPROVE_OPTION)
                fileField.setText(ch.getSelectedFile().getAbsolutePath());
        });
        fileRow.add(fileField, BorderLayout.CENTER);
        fileRow.add(fb, BorderLayout.EAST);
        form.add(fileRow, gc);
        /*
        r++; gc.gridx = 0; gc.gridy = r; gc.weightx = 0; form.add(new JLabel("Команда:"), gc);
        gc.gridx = 1; gc.weightx = 1;
        JTextField appField = new JTextField(edit ? nullToEmpty(old.launchApp) : "");
        form.add(appField, gc);
         */
        d.add(form, BorderLayout.CENTER);
        JButton ok = new JButton(edit ? "Сохранить" : "Добавить");
        ok.addActionListener(e -> {
            String text = textField.getText().trim();
            if (text.isEmpty()) return;
            String type = Objects.toString(typeBox.getSelectedItem(), "Обычное").trim();
            if (type.isEmpty()) type = "Обычное";
            if (!eventTypes.contains(type)) eventTypes.add(type);
            String time = timeField.getText().trim();
            if (!time.isEmpty()) {
                if (!time.matches("\\d{1,2}:\\d{2}")) {
                    JOptionPane.showMessageDialog(d, "Время ЧЧ:ММ");
                    return;
                }
                String[] hm = time.split(":");
                time = String.format("%02d:%02d", Integer.parseInt(hm[0]), Integer.parseInt(hm[1]));
            }
            EventItem item = edit ? old : new EventItem(text, colorVals[colorBox.getSelectedIndex()], type);
            item.text = text;
            item.type = type;
            item.colorHex = colorVals[colorBox.getSelectedIndex()];
            item.importance = impBox.getSelectedIndex();
            item.time = time;
            item.openFilePath = fileField.getText().trim();
            //item.launchApp = appField.getText().trim();
            if (!edit) evList.add(item);
            sortEventList(evList);
            listModel.clear();
            for (EventItem ev : evList) listModel.addElement(formatEventLine(ev));
            saveAll();
            updateCalendar();
            d.dispose();
        });
        JPanel bp = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        bp.add(ok);
        d.add(bp, BorderLayout.SOUTH);
        d.setVisible(true);
    }

    private static String nullToEmpty(String s) { return s == null ? "" : s; }

    private void showAddPollDialog(LocalDate date, JPanel pollPanel, JDialog parent) {
        if (polls.containsKey(date)) {
            JOptionPane.showMessageDialog(parent, "Опрос уже есть. Удалите или измените.");
            return;
        }
        JDialog d = new JDialog(this, "Новый опрос", true);
        d.setSize(420, 300);
        d.setLocationRelativeTo(this);
        d.setLayout(new BorderLayout());
        JPanel form = new JPanel();
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        form.setBorder(new EmptyBorder(12, 14, 8, 14));
        form.add(new JLabel("Вопрос:"));
        JTextField qField = new JTextField();
        form.add(qField);
        form.add(Box.createVerticalStrut(8));
        form.add(new JLabel("Варианты (с новой строки):"));
        JTextArea optsArea = new JTextArea(5, 30);
        form.add(new JScrollPane(optsArea));
        d.add(form, BorderLayout.CENTER);
        JButton ok = new JButton("Создать");
        ok.addActionListener(e -> {
            String q = qField.getText().trim();
            List<String> opts = new ArrayList<>();
            for (String l : optsArea.getText().split("\\r?\\n")) {
                l = l.trim();
                if (!l.isEmpty()) opts.add(l);
            }
            if (q.isEmpty() || opts.size() < 2) {
                JOptionPane.showMessageDialog(d, "Вопрос и ≥2 варианта");
                return;
            }
            List<Integer> votes = new ArrayList<>();
            if (useFakeVotes) {
                int base = 1 + deletedCount();
                int remaining = base + random.nextInt(Math.max(1, base));
                for (int i = 0; i < opts.size(); i++) {
                    if (i == opts.size() - 1) votes.add(Math.max(0, remaining));
                    else {
                        int v = remaining <= 0 ? 0 : random.nextInt(remaining + 1);
                        votes.add(v);
                        remaining -= v;
                    }
                }
                int sum = 0;
                for (int v : votes) sum += v;
                if (sum < base && !votes.isEmpty()) votes.set(0, votes.get(0) + (base - sum));
            } else {
                for (int i = 0; i < opts.size(); i++) votes.add(0);
            }
            polls.put(date, new PollItem(q, opts, votes));
            saveAll();
            refreshPollPanel(pollPanel, polls.get(date), date, parent);
            updateCalendar();
            d.dispose();
        });
        JPanel bp = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        bp.add(ok);
        d.add(bp, BorderLayout.SOUTH);
        d.setVisible(true);
    }

    private void playDeleteAnimationAndRemove(LocalDate date) {
        JDialog anim = new JDialog(this, "", true);
        anim.setUndecorated(true);
        anim.setSize(200, 200);
        anim.setLocationRelativeTo(this);
        anim.getContentPane().setBackground(Color.BLACK);
        JLabel frameLabel = new JLabel("", SwingConstants.CENTER);
        frameLabel.setOpaque(true);
        frameLabel.setBackground(Color.BLACK);
        anim.add(frameLabel);
        if (deleteAnimFrames.isEmpty()) {
            frameLabel.setText("…");
            frameLabel.setForeground(Color.WHITE);
            javax.swing.Timer t = new javax.swing.Timer(800, e -> {
                ((javax.swing.Timer) e.getSource()).stop();
                finishDelete(date, anim);
            });
            t.setRepeats(false);
            t.start();
            anim.setVisible(true);
            return;
        }
        final int[] idx = {0};
        javax.swing.Timer t = new javax.swing.Timer(80, null);
        t.addActionListener(e -> {
            if (idx[0] >= deleteAnimFrames.size()) {
                t.stop();
                finishDelete(date, anim);
                return;
            }
            frameLabel.setIcon(deleteAnimFrames.get(idx[0]++));
        });
        t.start();
        anim.setVisible(true);
    }

    private void finishDelete(LocalDate date, JDialog anim) {
        deletedDayHashes.add(hashDay(date));
        events.remove(date);
        polls.remove(date);
        saveAll();
        anim.dispose();
        updateCalendar();
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {}
            new SpriteCalendar().setVisible(true);
        });
    }
}
