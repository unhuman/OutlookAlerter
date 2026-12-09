package com.unhuman.outlookalerter.ui;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.AWTEventListener;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import com.unhuman.outlookalerter.core.ConfigManager;
import com.unhuman.outlookalerter.core.OutlookClient;
import com.unhuman.outlookalerter.core.OutlookClient.AuthenticationCancelledException;
import com.unhuman.outlookalerter.model.CalendarEvent;
import com.unhuman.outlookalerter.util.ScreenFlasher;
import com.unhuman.outlookalerter.util.ScreenFlasherFactory;
import com.unhuman.outlookalerter.util.MacScreenFlasher;
import com.unhuman.outlookalerter.util.MacSleepWakeMonitor;
import com.unhuman.outlookalerter.util.MacLockUnlockMonitor;
import com.unhuman.outlookalerter.util.MacJava2DWakeGuard;
import com.unhuman.outlookalerter.util.MacWindowElevator;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import java.util.Objects;
import java.io.OutputStream;
import java.io.PrintStream;
import java.awt.Desktop;
import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.unhuman.outlookalerter.util.LogManager;
import com.unhuman.outlookalerter.util.LogCategory;

/**
 * Main application window for Outlook Alerter
 * Provides a user interface for monitoring upcoming meetings
 */
public class OutlookAlerterUI extends JFrame {
    // Initialize logging interceptor
    static {
        // First store the original streams in LogManager
        final PrintStream originalOut = System.out;
        final PrintStream originalErr = System.err;
        LogManager.setOriginalOutStream(originalOut);
        LogManager.setOriginalErrStream(originalErr);

        // Replace System.out with our intercepting PrintStream
        // Uses ByteArrayOutputStream to correctly handle multi-byte UTF-8 characters
        System.setOut(new PrintStream(new OutputStream() {
            private final java.io.ByteArrayOutputStream byteBuffer = new java.io.ByteArrayOutputStream();

            @Override
            public synchronized void write(int b) {
                originalOut.write(b);
                byteBuffer.write(b);
                if (b == 10) {  // newline
                    flushBuffer();
                }
            }

            @Override
            public synchronized void write(byte[] b, int off, int len) {
                originalOut.write(b, off, len);
                byteBuffer.write(b, off, len);
                // Process any complete lines in the buffer
                for (int i = off; i < off + len; i++) {
                    if (b[i] == (byte) 10) {  // newline
                        flushBuffer();
                        break;  // flushBuffer handles all complete lines
                    }
                }
            }

            private void flushBuffer() {
                String text = byteBuffer.toString(java.nio.charset.StandardCharsets.UTF_8);
                byteBuffer.reset();
                // Process each complete line
                int start = 0;
                int idx;
                while ((idx = text.indexOf('\n', start)) >= 0) {
                    String line = text.substring(start, idx).trim();
                    if (!line.isEmpty()) {
                        LogManager.getInstance().info(line);
                    }
                    start = idx + 1;
                }
                // Put back any trailing incomplete line
                if (start < text.length()) {
                    byte[] remainder = text.substring(start).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    byteBuffer.write(remainder, 0, remainder.length);
                }
            }
        }));

        // Replace System.err with our intercepting PrintStream
        System.setErr(new PrintStream(new OutputStream() {
            private final java.io.ByteArrayOutputStream byteBuffer = new java.io.ByteArrayOutputStream();

            @Override
            public synchronized void write(int b) {
                originalErr.write(b);
                byteBuffer.write(b);
                if (b == 10) {  // newline
                    flushBuffer();
                }
            }

            @Override
            public synchronized void write(byte[] b, int off, int len) {
                originalErr.write(b, off, len);
                byteBuffer.write(b, off, len);
                for (int i = off; i < off + len; i++) {
                    if (b[i] == (byte) 10) {  // newline
                        flushBuffer();
                        break;
                    }
                }
            }

            private void flushBuffer() {
                String text = byteBuffer.toString(java.nio.charset.StandardCharsets.UTF_8);
                byteBuffer.reset();
                int start = 0;
                int idx;
                while ((idx = text.indexOf('\n', start)) >= 0) {
                    String line = text.substring(start, idx).trim();
                    if (!line.isEmpty()) {
                        LogManager.getInstance().error(line);
                    }
                    start = idx + 1;
                }
                if (start < text.length()) {
                    byte[] remainder = text.substring(start).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    byteBuffer.write(remainder, 0, remainder.length);
                }
            }
        }));
    }

    // Time constants
    /** Longest the alert ticker sleeps between wall-clock checks (bounds lateness after a sleep). */
    static final long ALERT_TICK_MAX_MS = 1000L;
    /** Epoch minute of the last alert check, so each minute is checked exactly once. */
    private volatile long lastAlertCheckMinute;

    // Components
    private final ConfigManager configManager;
    private final OutlookClient outlookClient;
    private ScreenFlasher screenFlasher;

    // Tracks the active JoinMeetingDialog session (one per screen). Calling this Runnable
    // closes all open dialogs in the current session (coordinated dismiss).
    private final java.util.concurrent.atomic.AtomicReference<Runnable> activeDismissAll =
            new java.util.concurrent.atomic.AtomicReference<>(null);

    // Reference to the currently-running beep thread so it can be interrupted when
    // the user interacts with a dialog before the beep sequence finishes.
    private volatile Thread activeBeepThread = null;

    // UI Components
    private JTextArea eventsTextArea;
    private JButton refreshButton;
    private JLabel statusLabel;
    private JLabel lastUpdateLabel;
    private TrayIcon trayIcon;
    private SystemTray systemTray;
    private PopupMenu trayPopupMenu;
    private javax.swing.Timer trayFlashTimer;
    private volatile boolean trayIconFlashing = false;

    // Schedulers for periodic tasks
    private ScheduledExecutorService alertScheduler;
    private ScheduledExecutorService calendarScheduler;
    private volatile boolean schedulersRunning = false;

    // Track which events we've already alerted for
    private final Set<String> alertedEventIds = new java.util.concurrent.ConcurrentHashMap<String, Boolean>().keySet(true);

    // Track events the user has explicitly opened (joined) or dismissed — but NOT snoozed.
    // Events in this set will not trigger a new alert until the meeting has ended.
    // On system wake, alertedEventIds is cleared so meetings can re-alert, but
    // interactedEventIds is preserved so user-dismissed meetings stay quiet.
    private final Set<String> interactedEventIds = new java.util.concurrent.ConcurrentHashMap<String, Boolean>().keySet(true);

    // Store last fetched events to avoid frequent API calls (volatile for cross-thread visibility)
    private volatile List<CalendarEvent> lastFetchedEvents = new ArrayList<>();

    // Events of the most recent performFullAlert(), named in banner dismissal logs
    private volatile List<CalendarEvent> lastAlertedEvents = Collections.emptyList();

    // Fired once on startup after the first successful calendar fetch to alert for
    // any meetings already in progress when the application launches.
    private volatile boolean initialAlertCheckDone = false;

    // Throttle token validation checks (every 5 minutes instead of every minute)
    private volatile long lastTokenValidationTime = 0L;
    private static final long TOKEN_VALIDATION_INTERVAL_MS = 5 * 60 * 1000L; // 5 minutes

    /** How many times longer the tray icon flashes compared to the screen flash duration. */
    private static final int TRAY_FLASH_DURATION_MULTIPLIER = 3;

    // Track last calendar refresh time
    private volatile ZonedDateTime lastCalendarRefresh = null;

    // Guard against overlapping calendar fetch threads
    private final java.util.concurrent.atomic.AtomicBoolean fetchInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);

    // Track when the current fetch started (for stale-fetch watchdog)
    private volatile long fetchStartTimeMs = 0L;
    private static final long FETCH_TIMEOUT_MS = 5 * 60 * 1000L; // 5 minutes max for a fetch

    // Track the current icon state
    private Boolean currentIconInvalidState = null;

    // Track settings dialog instance
    private SettingsDialog settingsDialog = null;

    // Track logs dialog instance
    private LogViewer logViewer = null;

    // Added a flag to track if the token dialog is active (volatile for cross-thread visibility)
    private volatile boolean isTokenDialogActive = false;

    // Track last system wake time for safe UI display (volatile for cross-thread visibility)
    // Initialized to 0 so that isSafeToShowUI() returns true at app startup.
    // Only actual system wake events (from MacSleepWakeMonitor) update this value.
    private volatile long lastSystemWakeTime = 0L;

    // Banner components (CopyOnWriteArrayList for thread-safe access from EDT and timer callbacks)
    private final List<JFrame> alertBannerWindows = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Returns the application version from the jar manifest, e.g. "v2.3.1", or "" when running from source. */
    static String getAppVersion() {
        String v = OutlookAlerterUI.class.getPackage().getImplementationVersion();
        return v != null ? "v" + v : "";
    }

    /** Builds the base window title including the version when available. */
    private static String baseTitle() {
        String version = getAppVersion();
        return version.isEmpty() ? "Outlook Alerter" : "Outlook Alerter - " + version;
    }

    /**
     * Create a new OutlookAlerterUI
     */
    public OutlookAlerterUI(String configPath) {
        super(baseTitle() + " - Meeting Alerts");

        // Initialize components first so we can check token status
        this.configManager = new ConfigManager(configPath);
        this.configManager.loadConfiguration();
        this.outlookClient = new OutlookClient(configManager, this);

        // Set window icon based on initial token validity
        boolean tokenInvalid = !outlookClient.isTokenAlreadyValid(); // Use isTokenAlreadyValid for initial check
        updateIcons(tokenInvalid);
        this.screenFlasher = ScreenFlasherFactory.createScreenFlasher();

        // Initialize schedulers with daemon threads to prevent blocking JVM shutdown
        this.alertScheduler = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "AlertScheduler");
            t.setDaemon(true);
            return t;
        });
        this.calendarScheduler = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "CalendarScheduler");
            t.setDaemon(true);
            return t;
        });

        // Set up the UI
        initializeUI();

        // Register global key/mouse listener to dismiss active alerts immediately
        Toolkit.getDefaultToolkit().addAWTEventListener(event -> {
            if (alertBannerWindows.isEmpty() && !trayIconFlashing) return;
            int id = event.getID();
            if (id == KeyEvent.KEY_PRESSED || id == MouseEvent.MOUSE_PRESSED) {
                String input = (id == MouseEvent.MOUSE_PRESSED)
                    ? "mousePressed"
                    : "keyPressed (" + KeyEvent.getKeyText(((KeyEvent) event).getKeyCode()) + ")";
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                    "AlertBanner: DISMISSED by user " + input + " — clearing banner/tray flash for: "
                    + CalendarEvent.describeForLog(lastAlertedEvents));
                SwingUtilities.invokeLater(this::dismissAlerts);
            }
        }, AWTEvent.KEY_EVENT_MASK | AWTEvent.MOUSE_EVENT_MASK);

        // Configure window behavior for system tray support
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);  // We'll handle window closing ourselves
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                // If system tray is supported, just minimize to tray
                if (systemTray != null && trayIcon != null) {
                    setVisible(false);
                    trayIcon.displayMessage(
                        "Outlook Alerter - Meeting Alerts",
                        "Outlook Alerter is still running in the background. Right-click the tray icon to exit.",
                        TrayIcon.MessageType.INFO
                    );
                } else {
                    // If no system tray, prompt to exit
                    int option = JOptionPane.showConfirmDialog(
                        OutlookAlerterUI.this,
                        "Do you want to exit Outlook Alerter?\nYou will no longer receive meeting alerts.",
                        "Confirm Exit",
                        JOptionPane.YES_NO_OPTION,
                        JOptionPane.QUESTION_MESSAGE
                    );

                    if (option == JOptionPane.YES_OPTION) {
                        shutdown();
                        System.exit(0);
                    }
                }
            }
        });

        // Set size and position
        setSize(800, 600);
        setLocationRelativeTo(null); // Center on screen

        // Set up system tray if supported
        setupSystemTray();
    }

    private void updateIcons(boolean invalidToken) {
        // Update icons based on token validity and state change
        if (currentIconInvalidState == null || invalidToken != currentIconInvalidState) {
            IconManager.clearIconCaches(); // Force regeneration of icons
            currentIconInvalidState = invalidToken;
            if (!invalidToken) {
                dismissTokenDialogIfActive();
            }
            final boolean finalInvalidToken = invalidToken;
            SwingUtilities.invokeLater(() -> {
                setIconImage(IconManager.getLargeIconImage(finalInvalidToken));
                // Skip tray icon update while alert flash is running — restoreTrayIcon() will apply it
                if (trayIcon != null && !trayIconFlashing) {
                    trayIcon.setImage(IconManager.getIconImage(finalInvalidToken));
                }
            });
        }
    }

    /**
     * Set up system tray icon and menu if supported by the platform
     */
    private void setupSystemTray() {
        try {
            if (SystemTray.isSupported()) {
                systemTray = SystemTray.getSystemTray();

                // Create a popup menu (populated by buildTrayPopupMenu)
                trayPopupMenu = new PopupMenu();
                buildTrayPopupMenu(null);

                // Create tray icon with the popup menu
                try {
                    // Remove existing tray icon if present to prevent leaks
                    if (trayIcon != null) {
                        systemTray.remove(trayIcon);
                        trayIcon = null;
                    }

                    // Use the token validity state already determined in the constructor
                    // (stored in currentIconInvalidState) rather than an optimistic default.
                    // This avoids a brief blue flash when the token is actually invalid.
                    boolean trayIconInvalid = currentIconInvalidState != null ? currentIconInvalidState : false;
                    Image trayIconImage = IconManager.getIconImage(trayIconInvalid);

                    trayIcon = new TrayIcon(trayIconImage, "Outlook Alerter - Meeting Alerts", trayPopupMenu);
                    trayIcon.setImageAutoSize(true);

                    // Add double-click action to show window
                    trayIcon.addActionListener(new ActionListener() {
                        @Override
                        public void actionPerformed(ActionEvent e) {
                            activateWindow();
                        }
                    });

                    // Add tray icon to the system tray
                    systemTray.add(trayIcon);

                    // Add window listener to minimize to tray on iconify
                    // Note: windowClosing is already handled by the WindowAdapter in the constructor
                    addWindowListener(new WindowAdapter() {
                        @Override
                        public void windowIconified(WindowEvent e) {
                            setVisible(false);
                            trayIcon.displayMessage(
                                "Outlook Alerter - Meeting Alerts",
                                "Outlook Alerter is still running. Click here to open.",
                                TrayIcon.MessageType.INFO
                            );
                        }
                    });

                    // Note: Default close operation is already set in constructor
                    LogManager.getInstance().info(LogCategory.GENERAL, "System tray integration enabled successfully");

                    // Async token check: validate off-EDT and update the tray icon
                    calendarScheduler.submit((Runnable) () -> {
                        try {
                            boolean tokenInvalid = !outlookClient.hasValidToken();
                            if (tokenInvalid) {
                                SwingUtilities.invokeLater(() -> updateIcons(true));
                            }
                        } catch (Exception ex) {
                            LogManager.getInstance().error(LogCategory.GENERAL,
                                "Error checking initial token validity: " + ex.getMessage());
                        }
                    });
                } catch (Exception e) {
                    LogManager.getInstance().error(LogCategory.GENERAL, "Error adding system tray icon: " + e.getMessage(), e);
                    LogManager.getInstance().info(LogCategory.GENERAL, "Will continue without system tray integration");
                }
            } else {
                // System tray not supported, keep default behavior
                LogManager.getInstance().info(LogCategory.GENERAL, "System tray is not supported on this platform");
            }
        } catch (Exception e) {
            LogManager.getInstance().error(LogCategory.GENERAL, "Error setting up system tray: " + e.getMessage(), e);
        }
    }

    /**
     * Display a notification message in the system tray
     */
    public void showTrayNotification(String title, String message, TrayIcon.MessageType type) {
        if (trayIcon != null) {
            try {
                trayIcon.displayMessage(title, message, type);
            } catch (Exception e) {
                // Some platforms might not support notifications
                LogManager.getInstance().error(LogCategory.GENERAL, "Could not display tray notification: " + e.getMessage());
                // Fall back to console output
                LogManager.getInstance().info(LogCategory.GENERAL, "[NOTIFICATION] " + title + ": " + message);
            }
        } else {
            // No tray icon available, fall back to console output
            LogManager.getInstance().info(LogCategory.GENERAL, "[NOTIFICATION] " + title + ": " + message);
        }
    }

    /**
     * Initialize the user interface components
     */
    private void initializeUI() {
        // Main content panel
        final JFrame thisFrame = this;
        JPanel contentPanel = new JPanel(new BorderLayout(10, 10));
        contentPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        // Top control panel
        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        refreshButton = new JButton("Refresh Now");
        refreshButton.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                alertedEventIds.clear(); // Clear alerted events cache
                refreshCalendarEvents();
            }
        });
        buttonPanel.add(refreshButton);

        JButton settingsButton = new JButton("Settings");
        settingsButton.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                showSettingsDialog();
            }
        });
        buttonPanel.add(settingsButton);

        JButton logsButton = new JButton("Logs");
        logsButton.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                showLogsDialog();
            }
        });
        buttonPanel.add(logsButton);

        JButton exitButton = new JButton("Exit");
        exitButton.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                int option = JOptionPane.showConfirmDialog(
                    thisFrame,
                    "Do you want to exit Outlook Alerter?\nYou will no longer receive meeting alerts.",
                    "Confirm Exit",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.QUESTION_MESSAGE
                );

                if (option == JOptionPane.YES_OPTION) {
                    shutdown();
                    System.exit(0);
                }
            }
        });
        buttonPanel.add(exitButton);

        // Button for testing all alert components (flash, banner, beeps).
        // The unlabeled delay dropdown to its right lets the user arrange their desktop
        // first (switch apps, enter full screen, change Space) to test real-world visibility.
        // The chosen delay is remembered in the config.
        testAlertsButton = new JButton(TEST_ALERTS_LABEL);
        testAlertsButton.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (pendingTestAlertTimer != null) {
                    cancelPendingTestAlert();
                } else {
                    scheduleTestAlert(TEST_ALERT_DELAYS_SECONDS[testAlertDelayCombo.getSelectedIndex()]);
                }
            }
        });
        buttonPanel.add(testAlertsButton);

        String[] delayLabels = new String[TEST_ALERT_DELAYS_SECONDS.length];
        for (int i = 0; i < delayLabels.length; i++) {
            delayLabels[i] = testAlertDelayLabel(TEST_ALERT_DELAYS_SECONDS[i]);
        }
        testAlertDelayCombo = new JComboBox<>(delayLabels);
        testAlertDelayCombo.setSelectedIndex(testAlertDelayIndex(configManager.getTestAlertDelaySeconds()));
        testAlertDelayCombo.addActionListener(e ->
            configManager.updateTestAlertDelaySeconds(TEST_ALERT_DELAYS_SECONDS[testAlertDelayCombo.getSelectedIndex()]));
        buttonPanel.add(testAlertDelayCombo);

        statusLabel = new JLabel("Status: Ready");
        lastUpdateLabel = new JLabel("Last update: Never");
        JPanel controlPanel = buildControlPanel(buttonPanel, statusLabel, lastUpdateLabel);

        // Events display area
        eventsTextArea = new JTextArea();
        eventsTextArea.setEditable(false);
        eventsTextArea.setFont(new Font("Monospaced", Font.PLAIN, 12));
        JScrollPane scrollPane = new JScrollPane(eventsTextArea);
        scrollPane.setBorder(BorderFactory.createTitledBorder("Upcoming Calendar Events"));

        // Add components to main panel
        contentPanel.add(controlPanel, BorderLayout.NORTH);
        contentPanel.add(scrollPane, BorderLayout.CENTER);

        // Set as content pane
        setContentPane(contentPanel);
    }

    /**
     * Start the application with window hidden by default
     */
    public void start() {
        start(false);
    }

    /**
     * Start the application
     * @param showWindow Whether to show the main window at startup
     */
    public void start(boolean showWindow) {
        // Set up sleep/wake monitoring for macOS
        if (System.getProperty("os.name").toLowerCase().contains("mac")) {
            MacSleepWakeMonitor sleepMonitor = MacSleepWakeMonitor.getInstance();
            sleepMonitor.startMonitoring();

            MacJava2DWakeGuard wakeGuard = new MacJava2DWakeGuard();
            wakeGuard.registerWindow(OutlookAlerterUI.this);
            sleepMonitor.addWakeListener(wakeGuard::activateGuard);

            sleepMonitor.addWakeListener(() -> {
                LogManager.getInstance().info(LogCategory.GENERAL, "[OutlookAlerterUI] Wake event detected - restarting schedulers");
                lastSystemWakeTime = System.currentTimeMillis();

                // Proactively refresh the token before hitting the calendar API.
                // After sleep the access token is likely expired; silent refresh
                // via the MSAL cache (or Okta DCF cache) avoids an unnecessary
                // user prompt.
                try {
                    if (!outlookClient.hasValidToken()) {
                        LogManager.getInstance().info(LogCategory.GENERAL,
                                "[OutlookAlerterUI] Post-wake: token expired, attempting silent refresh...");
                        com.unhuman.outlookalerter.core.MsalAuthProvider msalProv = outlookClient.getMsalAuthProvider();
                        String refreshed = (msalProv != null) ? msalProv.acquireTokenSilently() : null;
                        if (refreshed == null && msalProv != null) {
                            refreshed = msalProv.acquireTokenSilentlyFromOktaCache();
                        }
                        if (refreshed != null) {
                            configManager.updateTokens(refreshed, null, configManager.getIgnoreCertValidation());
                            LogManager.getInstance().info(LogCategory.GENERAL,
                                    "[OutlookAlerterUI] Post-wake: silent token refresh successful");
                            dismissTokenDialogIfActive();
                        } else {
                            LogManager.getInstance().info(LogCategory.GENERAL,
                                    "[OutlookAlerterUI] Post-wake: silent refresh failed — will prompt on next calendar fetch");
                        }
                    }
                } catch (Exception tokenEx) {
                    LogManager.getInstance().info(LogCategory.GENERAL,
                            "[OutlookAlerterUI] Post-wake: token refresh error (non-fatal): " + tokenEx.getMessage());
                }

                // Restart schedulers to ensure they're not stuck
                SwingUtilities.invokeLater(() -> {
                    try {
                        restartSchedulers();

                        // Also force a calendar refresh after wake
                        refreshCalendarEvents();

                        // After a short stabilization delay, alert for any in-progress or
                        // upcoming meetings. The 3-second delay lets the display settle;
                        // MacScreenFlasher's own 5-second post-wake guard absorbs the rest.
                        Timer wakeAlertTimer = new Timer(3000, evt -> checkAlertsOnWake());
                        wakeAlertTimer.setRepeats(false);
                        wakeAlertTimer.start();
                    } catch (Exception e) {
                        LogManager.getInstance().error(LogCategory.GENERAL, "[OutlookAlerterUI] Error restarting after wake: " + e.getMessage(), e);
                    }
                });
            });

            // ---- Screen lock/unlock monitoring ----
            MacLockUnlockMonitor lockMonitor = MacLockUnlockMonitor.getInstance();
            lockMonitor.startMonitoring();
            lockMonitor.addUnlockListener(() -> {
                LogManager.getInstance().info(LogCategory.GENERAL,
                    "[OutlookAlerterUI] Screen unlock detected — checking for pending meeting alerts");
                // Brief delay so the display is fully active before flashing
                SwingUtilities.invokeLater(() -> {
                    Timer unlockAlertTimer = new Timer(1500, evt -> checkAlertsOnWake());
                    unlockAlertTimer.setRepeats(false);
                    unlockAlertTimer.start();
                });
            });
        }//end mac block

        // Start periodic tasks if not already running
        if (!schedulersRunning) {
            // Schedule calendar refreshes using the configured interval
            int resyncIntervalSeconds = configManager.getResyncIntervalMinutes() * 60;
            calendarScheduler.scheduleAtFixedRate(
                () -> safeRunScheduledTask("CalendarRefresh", () -> refreshCalendarEvents()),
                0, // Start immediately
                resyncIntervalSeconds,
                TimeUnit.SECONDS
            );

            // Schedule alert checks (at each wall-clock minute boundary)
            startAlertTicker(alertScheduler);

            schedulersRunning = true;
        }

        // Only show window if explicitly requested
        if (showWindow) {
            setVisible(true);
        } else {
            minimizeToTray();
        }
    }

    /**
     * Minimize the application to the system tray
     */
    private void minimizeToTray() {
        setVisible(false);
        if (systemTray != null && trayIcon != null) {
            trayIcon.displayMessage(
                "Outlook Alerter",
                "Running in background. Double-click to show window.",
                TrayIcon.MessageType.INFO
            );
        }
    }

    /**
     * Clean up resources and shut down schedulers
     */
    private void shutdown() {
        // Stop schedulers
        if (schedulersRunning) {
            try {
                alertScheduler.shutdown();
                calendarScheduler.shutdown();

                // Wait a bit for tasks to complete
                alertScheduler.awaitTermination(5, TimeUnit.SECONDS);
                calendarScheduler.awaitTermination(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                LogManager.getInstance().error(LogCategory.GENERAL, "Error shutting down schedulers: " + e.getMessage());
            }
            schedulersRunning = false;
        }

        // Other cleanup...
        if (systemTray != null && trayIcon != null) {
            systemTray.remove(trayIcon);
        }
    }

    /**
     * Refresh calendar events from Outlook
     */
    private void refreshCalendarEvents() {
        // If token dialog is active, bring it to the front instead of starting a new refresh
        if (isTokenDialogActive) {
            LogManager.getInstance().info(LogCategory.DATA_FETCH, "Skipping calendar refresh — token dialog is active, bringing it to front");
            bringTokenDialogToFront();
            return;
        }

        // Prevent overlapping fetch threads — if one is already running, skip
        // But also check for stale fetches that may have gotten stuck
        if (!fetchInProgress.compareAndSet(false, true)) {
            long elapsed = System.currentTimeMillis() - fetchStartTimeMs;
            if (elapsed > FETCH_TIMEOUT_MS) {
                LogManager.getInstance().warn(LogCategory.DATA_FETCH, "Calendar fetch appears stuck (running for " + (elapsed / 1000) + "s). Force-resetting fetchInProgress flag.");
                fetchInProgress.set(false);
                if (!fetchInProgress.compareAndSet(false, true)) {
                    LogManager.getInstance().info(LogCategory.DATA_FETCH, "Calendar refresh already in progress after reset, skipping");
                    return;
                }
            } else {
                LogManager.getInstance().info(LogCategory.DATA_FETCH, "Calendar refresh already in progress (" + (elapsed / 1000) + "s elapsed), skipping");
                return;
            }
        }
        fetchStartTimeMs = System.currentTimeMillis();

        LogManager.getInstance().info(LogCategory.DATA_FETCH, "Starting calendar refresh...");

        // Update status label
        SwingUtilities.invokeLater(() -> {
            statusLabel.setText("Status: Refreshing calendar events...");
            refreshButton.setEnabled(false);
        });

        // Perform the API call in a background thread
        Thread fetchThread = new Thread(() -> {
            try {
                // Fetch events and store them
                LogManager.getInstance().info(LogCategory.DATA_FETCH, "Fetching events from Outlook API...");
                java.util.Optional<List<CalendarEvent>> eventsOpt = outlookClient.getUpcomingEventsUsingCalendarView();

                // Update token status based on refresh result
                boolean tokenInvalid = false;

                // Check token validator result
                String tokenResult = outlookClient.getLastTokenValidationResult();
                if (tokenResult == OutlookClient.TOKEN_REFRESHED) {
                    tokenInvalid = false;
                } else if (tokenResult == OutlookClient.TOKEN_NEW_AUTHENTICATION) {
                    tokenInvalid = false;
                } else if (!outlookClient.isTokenAlreadyValid()) {
                    tokenInvalid = true;
                }

                // Update icons based on token validity
                updateIcons(tokenInvalid);

                // Check if we got any events (Optional.empty() means network/API error)
                if (eventsOpt.isPresent()) {
                    List<CalendarEvent> events = eventsOpt.get();
                    LogManager.getInstance().info(LogCategory.DATA_FETCH, "Retrieved " + events.size() + " events from Outlook");
                    // Update the UI with the results
                    final List<CalendarEvent> finalEvents = events;
                    SwingUtilities.invokeLater(() -> {
                        try {
                            updateEventsDisplay(finalEvents);

                            // Also update our cache for alert checking and track refresh time
                            // Use Collections.unmodifiableList to make the snapshot immutable
                            lastFetchedEvents = Collections.unmodifiableList(new ArrayList<>(finalEvents));
                            lastCalendarRefresh = ZonedDateTime.now();
                            buildTrayPopupMenu(finalEvents);

                            // On startup, fire a wake-style check for in-progress meetings
                            // so the user is immediately alerted if a meeting started before launch.
                            if (!initialAlertCheckDone) {
                                initialAlertCheckDone = true;
                                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                                    "[Startup] First calendar fetch complete — checking for in-progress meetings");
                                checkAlertsOnWake();
                            } else {
                                // On subsequent refreshes, immediately check for events that entered
                                // the alert window since the last scheduler tick. Without this, a meeting
                                // that first appears in the cache after the alert snapshot was taken would
                                // be missed until the next 60-second tick — causing tray/alert divergence.
                                checkForEventAlerts(finalEvents);
                            }

                            // Update status to successful
                            String now = lastCalendarRefresh.format(DateTimeFormatter.ofPattern("hh:mm:ss a"));
                            statusLabel.setText("Status: Ready");
                            lastUpdateLabel.setText("Last update: " + now);
                            refreshButton.setEnabled(true);

                            // Count only today's meetings for the window title
                            LocalDate today = LocalDate.now();
                            long todayMeetingsCount = finalEvents.stream()
                                .filter(event -> event.getStartTime() != null
                                        && event.getStartTime().toLocalDate().equals(today))
                                .count();
                            setTitle(baseTitle() + " - " + todayMeetingsCount + " meetings today");

                        } catch (Exception e) {
                            LogManager.getInstance().error(LogCategory.DATA_FETCH, "Error updating UI after refresh: " + e.getMessage(), e);
                        }
                    });

                } else {
                    // Optional.empty() means a network/API error occurred — preserve the cache.
                    // Reset lastCalendarRefresh to null so checkAlertsFromCache() (running every
                    // 60 s) will retry refreshCalendarEvents() on the next tick, giving us an
                    // effective 1-minute retry cadence until service is restored.
                    lastCalendarRefresh = null;
                    final int cachedCount = lastFetchedEvents != null ? lastFetchedEvents.size() : 0;
                    final String cacheMsg = cachedCount > 0
                            ? "Network error - retrying in ~1m (" + cachedCount + " cached event(s))"
                            : "Network error - retrying in ~1m (no cached events)";
                    LogManager.getInstance().warn(LogCategory.DATA_FETCH,
                            "Calendar fetch failed (network/API error). Preserving " + cachedCount
                            + " cached event(s). Will retry in ~1 minute.");
                    SwingUtilities.invokeLater(() -> {
                        statusLabel.setText("Status: " + cacheMsg);
                        refreshButton.setEnabled(true);
                        setTitle(baseTitle() + " - Meeting Alerts");
                    });
                }
            } catch (AuthenticationCancelledException ace) {
                LogManager.getInstance().warn(LogCategory.DATA_FETCH, "Authentication was cancelled: " + ace.getMessage() + " (reason: " + ace.getReason() + ")");
                SwingUtilities.invokeLater(() -> {
                    statusLabel.setText("Status: Authentication cancelled");
                    refreshButton.setEnabled(true);
                    // Never show additional messages for authentication cancellation
                    // SimpleTokenDialog already shows the appropriate message

                    // Update events display with what we have in cache
                    updateEventsList(lastFetchedEvents);
                });
            } catch (Exception e) {
                LogManager.getInstance().error(LogCategory.DATA_FETCH, "Error fetching calendar events: " + e.getMessage(), e);

                // Handle specific network errors more gracefully
                String errorMsg;
                String msg = e.getMessage();
                if (msg != null && (msg.contains("Connection refused") || msg.contains("UnknownHostException"))) {
                    errorMsg = "Network error: Cannot connect to Microsoft servers.";
                } else if (msg != null && (msg.contains("authentication") || msg.contains("401"))) {
                    errorMsg = "Authentication error: Token may be invalid.";
                } else if (msg != null && (msg.contains("request timed out") || msg.contains("HttpTimeoutException"))) {
                    errorMsg = "Request timed out. Will retry on next refresh.";
                } else {
                    errorMsg = "Error refreshing calendar: " + msg;
                }

                // Use non-blocking status update instead of modal dialog
                // Modal JOptionPane can block the EDT and go unseen when minimized to tray
                final String statusMsg = errorMsg;
                SwingUtilities.invokeLater(() -> {
                    statusLabel.setText("Status: " + statusMsg);
                    refreshButton.setEnabled(true);

                    // Show tray notification instead of blocking modal dialog
                    showTrayNotification("Calendar Refresh Error", statusMsg, TrayIcon.MessageType.ERROR);
                });
            } finally {
                // Always release the fetch guard so future refreshes can proceed
                fetchInProgress.set(false);
                // Always re-enable the refresh button — the catch blocks above
                // already do this, but this covers unexpected Error types too.
                SwingUtilities.invokeLater(() -> refreshButton.setEnabled(true));
            }
        }, "CalendarFetchThread");

        fetchThread.setDaemon(true);
        fetchThread.start();
    }

    /**
     * Update the events display with the latest calendar events
     */
    private void updateEventsDisplay(List<CalendarEvent> events) {
        // Filter to include upcoming events and in-progress events
        List<CalendarEvent> relevantEvents = events.stream()
            .filter(event -> {
                int minutesToStart = event.getMinutesToStart();
                boolean isUpcoming = minutesToStart >= 0;  // Future event
                boolean isInProgress = event.isInProgress(); // Currently happening event
                return isUpcoming || isInProgress;
            })
            .collect(Collectors.toList());

        if (relevantEvents.isEmpty()) {
            SwingUtilities.invokeLater(() -> eventsTextArea.setText("No current or upcoming events found."));
            return;
        }

        // Sort events by minutes to start (ascending) so closest events are first
        relevantEvents.sort((a, b) -> Integer.compare(a.getMinutesToStart(), b.getMinutesToStart()));

        // All-day events always go in their own dedicated section at the top.
        // They are excluded from all scheduled sections regardless of the setting.
        boolean ignoreAllDay = configManager.getIgnoreAllDayEvents();
        List<CalendarEvent> allDayEvents = relevantEvents.stream()
            .filter(CalendarEvent::isAllDay)
            .collect(Collectors.toList());
        List<CalendarEvent> scheduledEvents = relevantEvents.stream()
            .filter(event -> !event.isAllDay())
            .collect(Collectors.toList());

        // Build the display text
        StringBuilder displayText = new StringBuilder();

        // Show all-day events first in their own section
        if (!allDayEvents.isEmpty()) {
            displayText.append("\n-- ALL DAY EVENTS --\n\n");
            for (CalendarEvent event : allDayEvents) {
                displayText.append("  \u2022 ").append(event.getSubject())
                          .append(event.getOrganizer() != null ? " - Organized by: " + event.getOrganizer() : "")
                          .append(event.getResponseStatus() != null ? " - Status: " + event.getResponseStatus() : "")
                          .append(ignoreAllDay ? " (Non-Alertable)" : "")
                          .append("\n");
            }
        }

        // Separate in-progress events from upcoming events (scheduled events only)
        List<CalendarEvent> inProgressEvents = scheduledEvents.stream()
            .filter(CalendarEvent::isInProgress)
            .collect(Collectors.toList());
        List<CalendarEvent> upcomingEvents = scheduledEvents.stream()
            .filter(event -> !event.isInProgress())
            .collect(Collectors.toList());

        // Show in-progress events
        if (!inProgressEvents.isEmpty()) {
            displayText.append("\n-- CURRENTLY IN PROGRESS --\n\n");
            for (CalendarEvent event : inProgressEvents) {
                displayText.append("  \u2022 ").append(event.getSubject())
                          .append(event.getIsOnlineMeeting() ? " (Online)" : "")
                          .append(event.getOrganizer() != null ? " - Organized by: " + event.getOrganizer() : "")
                          .append(event.getResponseStatus() != null ? " - Status: " + event.getResponseStatus() : "")
                          .append(" (started ").append(-event.getMinutesToStart()).append(" minutes ago)")
                          .append("\n");
            }
        }

        // Show upcoming events
        if (!upcomingEvents.isEmpty()) {
            // Get the minutes to start for the earliest upcoming event
            int earliestMinutesToStart = upcomingEvents.get(0).getMinutesToStart();

            // Determine which events should be in the "next meetings" section
            List<CalendarEvent> nextTimeEvents = upcomingEvents.stream()
                .filter(event -> {
                    int minutesToStart = event.getMinutesToStart();
                    return (minutesToStart <= 60) || (minutesToStart <= earliestMinutesToStart + 5);
                })
                .collect(Collectors.toList());

            // Get remaining events
            List<CalendarEvent> laterEvents = upcomingEvents.stream()
                .filter(event -> !nextTimeEvents.contains(event))
                .collect(Collectors.toList());

            // Ensure all meetings are properly sorted by start time
            nextTimeEvents.sort((a, b) -> Integer.compare(a.getMinutesToStart(), b.getMinutesToStart()));
            laterEvents.sort((a, b) -> Integer.compare(a.getMinutesToStart(), b.getMinutesToStart()));

            // Include time information in the header
            ZonedDateTime now = ZonedDateTime.now();
            String displayTime = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            String displayZone = now.getZone().toString();

            displayText.append("\n-- NEXT MEETINGS at ").append(displayTime).append(" (").append(displayZone).append(") --\n\n");
            for (CalendarEvent event : nextTimeEvents) {
                displayText.append("  \u2022 ").append(event.getSubject())
                          .append(event.getIsOnlineMeeting() ? " (Online)" : "")
                          .append(event.getOrganizer() != null ? " - Organized by: " + event.getOrganizer() : "")
                          .append(event.getResponseStatus() != null ? " - Status: " + event.getResponseStatus() : "")
                          .append(" at ").append(event.getStartTime().format(DateTimeFormatter.ofPattern("HH:mm")))
                          .append(" (starts in ").append(event.getMinutesToStart() + 1).append(" minutes)") // + 1 minute to account for current time
                          .append("\n");
            }

            // Split later events into today, tomorrow, and beyond
            if (!laterEvents.isEmpty()) {
                LocalDate today = LocalDate.now();
                LocalDate tomorrow = today.plusDays(1);

                // Split events into today, tomorrow and later
                List<CalendarEvent> todayEvents = laterEvents.stream()
                    .filter(event -> event.getStartTime().toLocalDate().equals(today))
                    .collect(Collectors.toList());

                List<CalendarEvent> tomorrowEvents = laterEvents.stream()
                    .filter(event -> event.getStartTime().toLocalDate().equals(tomorrow))
                    .collect(Collectors.toList());

                List<CalendarEvent> beyondTomorrowEvents = laterEvents.stream()
                    .filter(event -> event.getStartTime().toLocalDate().isAfter(tomorrow))
                    .collect(Collectors.toList());

                // Show today's later events
                if (!todayEvents.isEmpty()) {
                    displayText.append("\n-- TODAY'S MEETINGS --\n\n");
                    for (CalendarEvent event : todayEvents) {
                        displayText.append("  \u2022 ").append(event.getSubject())
                                  .append(" at ").append(event.getStartTime().format(DateTimeFormatter.ofPattern("HH:mm")))
                                  .append(event.getIsOnlineMeeting() ? " (Online)" : "")
                                  .append(event.getResponseStatus() != null ? " - Status: " + event.getResponseStatus() : "")
                                  .append(" (starts in ").append(event.getMinutesToStart() + 1).append(" minutes)") // + 1 minute to account for current time
                                  .append("\n");
                    }
                }

                // Show tomorrow's events
                if (!tomorrowEvents.isEmpty()) {
                    displayText.append("\n-- TOMORROW'S MEETINGS --\n\n");
                    for (CalendarEvent event : tomorrowEvents) {
                        displayText.append("  \u2022 ").append(event.getSubject())
                                  .append(" at ").append(event.getStartTime().format(DateTimeFormatter.ofPattern("HH:mm")))
                                  .append(event.getIsOnlineMeeting() ? " (Online)" : "")
                                  .append(event.getResponseStatus() != null ? " - Status: " + event.getResponseStatus() : "")
                                  .append(" (starts in ").append(event.getMinutesToStart() + 1).append(" minutes)") // + 1 minute to account for current time
                                  .append("\n");
                    }
                }

                // Show events beyond tomorrow
                if (!beyondTomorrowEvents.isEmpty()) {
                    displayText.append("\n-- LATER MEETINGS --\n\n");
                    int limit = Math.min(10, beyondTomorrowEvents.size());
                    for (int i = 0; i < limit; i++) {
                        CalendarEvent event = beyondTomorrowEvents.get(i);
                        displayText.append("  \u2022 ").append(event.getSubject())
                                  .append(" at ").append(event.getStartTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
                                  .append(event.getResponseStatus() != null ? " - Status: " + event.getResponseStatus() : "")
                                  .append(" (starts in ").append(event.getMinutesToStart()).append(" minutes)")
                                  .append("\n");
                    }

                    if (beyondTomorrowEvents.size() > 10) {
                        displayText.append("  \u2022 ...and ").append(beyondTomorrowEvents.size() - 10).append(" more later events\n");
                    }
                }
            }
        }

        // Update UI on the EDT and ensure scroll to top
        final String finalText = displayText.toString();
        SwingUtilities.invokeLater(() -> {
            eventsTextArea.setText(finalText);
            eventsTextArea.setCaretPosition(0); // Scroll back to top
            eventsTextArea.scrollRectToVisible(new Rectangle(0, 0)); // Double ensure scroll to top
        });
    }

    /**
     * Updates the events list in the UI (fallback for when full display is not needed).
     * Delegates to updateEventsDisplay() to avoid duplicating display logic.
     * @param events List of CalendarEvent objects to display
     */
    private void updateEventsList(List<CalendarEvent> events) {
        updateEventsDisplay(events != null ? events : new ArrayList<>());
    }

    /**
     * Check for events that need alerts
     */
    private void checkForEventAlerts(List<CalendarEvent> events) {
        // Suppress alerts while the token dialog is active (e.g., MSAL OAuth flow in progress)
        if (isTokenDialogActive) {
            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "Skipping alert check — token dialog is active");
            return;
        }

        // Debug log
        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "Checking " + events.size() + " events for alerts...");

        // Check each event for alerts
        List<CalendarEvent> eventsToAlert = new ArrayList<>();
        for (CalendarEvent event : events) {
            // Skip / cleanup events that have already ended
            if (event.hasEnded()) {
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, event.getSubject() + " Skipping: Event has ended");
                alertedEventIds.remove(event.getId()); // Remove from list if already ended
                interactedEventIds.remove(event.getId()); // Clean up interacted set when meeting ends
                continue;
            }
            // Effectively-all-day events (Graph API all-day flag, or duration >= 24 h)
            // never participate in time-based alerting. All-day events use a non-standard
            // timezone ("tzone://Microsoft/Custom") that fails to parse, giving unreliable
            // minutesToStart. Multi-day events are always in-progress and have no actionable
            // join URL. Wake/startup alerts are handled separately by checkAlertsOnWake().
            if (event.isEffectivelyAllDay()) {
                String reason = configManager.getIgnoreAllDayEvents()
                        ? " Skipping: Effectively all-day event (non-alertable per setting)"
                        : " Skipping: Effectively all-day event (time-based alert not applicable)";
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                    event.getSubject() + reason);
                continue;
            }
            // Log integer minutes for readability; the alert condition uses milliseconds
            // to avoid truncation (e.g. 59s rounds to 0 min, which would fire 1 minute early).
            int minutesToStart = event.getMinutesToStart();
            LogManager.getInstance().info(LogCategory.MEETING_INFO, event.getSubject() + " Minutes to start: " + minutesToStart);
            // Skip events we've already alerted for
            if (alertedEventIds.contains(event.getId())) {
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, event.getSubject() + " Skipping: Already alerted for this event");
                continue;
            }
            // Skip events the user has explicitly opened (joined) or dismissed (but not snoozed).
            // If there are 2 meetings and one is opened, the other is implicitly dismissed here.
            if (interactedEventIds.contains(event.getId())) {
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, event.getSubject() + " Skipping: Already opened or dismissed by user");
                continue;
            }
            // Millisecond comparison: alertWindowMs=0 for alertMinutes=0 means only fire
            // when the meeting has actually reached its start time (msToStart <= 0).
            long msToStart = event.getStartTime() != null
                ? event.getStartTime().toInstant().toEpochMilli() - System.currentTimeMillis()
                : Long.MIN_VALUE;
            long alertWindowMs = (long) configManager.getAlertMinutes() * 60_000L;
            if (msToStart <= alertWindowMs && msToStart >= -60_000L) {
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, event.getSubject() + " Alerting");
                eventsToAlert.add(event);
            }
        }
        if (!eventsToAlert.isEmpty()) {
            String alertSubjects = eventsToAlert.stream()
                .map(CalendarEvent::getSubject)
                .collect(Collectors.joining(", "));
            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "*** Triggering alert for events: " + alertSubjects);

            // Mark events as alerted FIRST to avoid duplicate alerts if any component fails
            for (CalendarEvent event : eventsToAlert) {
                alertedEventIds.add(event.getId());
            }

            // Prepare alert text (compute once, use in multiple components)
            String bannerText;
            String notificationTitle;
            String notificationMessage;
            if (eventsToAlert.size() == 1) {
                CalendarEvent ev = eventsToAlert.get(0);
                bannerText = "Upcoming meeting: " + ev.getSubject();
                notificationTitle = "Upcoming meeting";
                notificationMessage = ev.getSubject() + " in " + (ev.getMinutesToStart() + 1) + " minute(s)";
            } else {
                bannerText = eventsToAlert.size() + " upcoming meetings starting soon";
                notificationTitle = "Upcoming meetings";
                notificationMessage = eventsToAlert.size() + " meetings starting soon";
            }

            // Update status label (specific to meeting alerts)
            final int alertCount = eventsToAlert.size();
            SwingUtilities.invokeLater(() -> {
                try {
                    statusLabel.setText("Status: Alerting for " + alertCount + " event(s)");
                    LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertStatus: Status label updated");
                } catch (Exception ex) {
                    LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertStatus: Error updating status label: " + ex.getMessage());
                }
            });

            // Fire all alert components via the common method
            performFullAlert(bannerText, notificationTitle, notificationMessage, eventsToAlert);
        }

        // Check token validity periodically (throttled to every 5 minutes to avoid
        // ~1,440 HTTP calls/day). hasValidToken() makes an HTTP call to /me.
        // IMPORTANT: MUST NOT run on the EDT — hasValidToken() is blocking HTTP,
        // and promptForTokens() uses invokeAndWait internally.
        long now = System.currentTimeMillis();
        if (now - lastTokenValidationTime >= TOKEN_VALIDATION_INTERVAL_MS) {
            lastTokenValidationTime = now;
            alertScheduler.submit((Runnable) () -> {
                try {
                    if (!outlookClient.hasValidToken()) {
                        LogManager.getInstance().info(LogCategory.DATA_FETCH, "Token is invalid or expired. Attempting silent refresh...");
                        // Try the silent refresh cascade (MSAL silent → Okta cache → legacy refresh)
                        // before falling back to showing the interactive dialog
                        if (outlookClient.attemptSilentTokenRefresh()) {
                            LogManager.getInstance().info(LogCategory.DATA_FETCH, "Token refreshed successfully via silent authentication.");
                            dismissTokenDialogIfActive();
                        } else {
                            LogManager.getInstance().info(LogCategory.DATA_FETCH, "Silent refresh failed. Prompting for new token.");
                            if (!isTokenDialogActive) {
                                promptForTokens(configManager.getSignInUrl());
                            }
                        }
                    }
                } catch (Exception ex) {
                    LogManager.getInstance().error(LogCategory.DATA_FETCH, "Error checking token validity: " + ex.getMessage());
                }
            });
        }

        // Clean up alerted events list periodically
        synchronized (alertedEventIds) {
            if (alertedEventIds.size() > 100) {
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "Clearing alertedEventIds list (size > 100)");
                alertedEventIds.clear();
            }
        }
    }

    /**
     * Called immediately after a system wake event.
     * Re-enables alerting for any non-ended events (clears their "already alerted" status),
     * then fires an immediate alert for meetings currently in progress, and runs the normal
     * upcoming-event check for meetings about to start.
     *
     * Must be called on the EDT.
     */
    private void checkAlertsOnWake() {
        try {
            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                "[Wake] Checking for events that need immediate alert after wake");

            List<CalendarEvent> events = new ArrayList<>(lastFetchedEvents);
            if (events.isEmpty()) {
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                    "[Wake] No cached events available for wake check");
                return;
            }

            // Clear alertedEventIds for all non-ended events so they can be re-evaluated.
            // Events alerted before sleep would otherwise be silently skipped.
            List<String> idsToReset = events.stream()
                .filter(e -> !e.hasEnded())
                .map(CalendarEvent::getId)
                .collect(Collectors.toList());
            idsToReset.forEach(id -> alertedEventIds.remove(id));
            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                "[Wake] Reset " + idsToReset.size() + " non-ended event(s) in alerted cache");

            // Alert immediately for any meeting currently in progress.
            // checkForEventAlerts() uses minutesToStart >= -1 and would miss meetings that
            // started more than ~1 minute ago — those must be handled here explicitly.
            // All-day events are excluded when "Ignore All Day Events" is enabled because
            // isInProgress() returns true for them all day, and they should never alert.
            boolean ignoreAllDay = configManager.getIgnoreAllDayEvents();
            List<CalendarEvent> inProgressEvents = events.stream()
                .filter(CalendarEvent::isInProgress)
                .filter(e -> !(ignoreAllDay && e.isEffectivelyAllDay()))
                .filter(e -> !interactedEventIds.contains(e.getId())) // skip meetings user already dismissed/opened
                .collect(Collectors.toList());

            // Also collect events that are about to start (same filter as checkForEventAlerts).
            // We gather them here so we can combine them with in-progress events into a single
            // performFullAlert call. Two separate performFullAlert calls would each register a
            // MacScreenFlasher.setOnFlashReady callback, and the second would overwrite the first
            // (it's an AtomicReference), silently dropping the in-progress alert dialog on Mac.
            List<CalendarEvent> upcomingEvents = events.stream()
                .filter(e -> !e.hasEnded())
                .filter(e -> !e.isEffectivelyAllDay())
                .filter(e -> !alertedEventIds.contains(e.getId()))
                .filter(e -> !interactedEventIds.contains(e.getId()))
                .filter(e -> {
                    if (e.getStartTime() == null) return false;
                    long msToStart = e.getStartTime().toInstant().toEpochMilli() - System.currentTimeMillis();
                    long alertWindowMs = (long) configManager.getAlertMinutes() * 60_000L;
                    return msToStart <= alertWindowMs && msToStart >= -60_000L;
                })
                .filter(e -> inProgressEvents.stream().noneMatch(ip -> Objects.equals(ip.getId(), e.getId())))
                .collect(Collectors.toList());

            List<CalendarEvent> allEventsToAlert = new ArrayList<>(inProgressEvents);
            allEventsToAlert.addAll(upcomingEvents);

            if (!allEventsToAlert.isEmpty()) {
                String subjects = allEventsToAlert.stream()
                    .map(CalendarEvent::getSubject)
                    .collect(Collectors.joining(", "));
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                    "[Wake] Alerting for " + allEventsToAlert.size() + " event(s): " + subjects);

                boolean allInProgress = upcomingEvents.isEmpty();
                String bannerText = (allEventsToAlert.size() == 1)
                    ? (allInProgress ? "Meeting in progress: " : "Upcoming meeting: ") + allEventsToAlert.get(0).getSubject()
                    : allEventsToAlert.size() + (allInProgress ? " meetings in progress" : " meetings starting or in progress");
                String notifTitle = (allEventsToAlert.size() == 1)
                    ? (allInProgress ? "Meeting in progress" : "Upcoming meeting")
                    : (allInProgress ? "Meetings in progress" : "Meetings starting");
                String notifMsg = (allEventsToAlert.size() == 1)
                    ? allEventsToAlert.get(0).getSubject() + (allInProgress ? " is in progress" : " is starting")
                    : allEventsToAlert.size() + (allInProgress ? " meetings are in progress" : " meetings are starting or in progress");

                // Mark ALL as alerted before the single performFullAlert call so that
                // checkForEventAlerts below (run for side effects) finds nothing left to alert.
                allEventsToAlert.forEach(e -> alertedEventIds.add(e.getId()));

                performFullAlert(bannerText, notifTitle, notifMsg, allEventsToAlert);
            }

            // Run checkForEventAlerts for its side effects: removing ended events from the
            // suppression sets, token validity check, and alertedEventIds cleanup. All events
            // that would qualify for an alert are already in alertedEventIds above, so no
            // second performFullAlert call will fire from here.
            checkForEventAlerts(events);

        } catch (Exception e) {
            LogManager.getInstance().error(LogCategory.ALERT_PROCESSING,
                "[Wake] Error during wake alert check: " + e.getMessage(), e);
        }
    }

    /**
     * Check for alerts using the cached calendar events
     * This runs more frequently but doesn't make API calls
     */
    /**
     * Lays out the Controls box: the button row on top and a status row beneath it, with the
     * status text on the left and the last-update time on the right.
     *
     * The status labels used to sit to the right of the buttons (BorderLayout WEST/EAST). Both
     * sides take their full preferred width there, so once the button row grew wide enough the
     * two overlapped and the buttons painted over the start of the labels ("us: Ready").
     * Giving the labels their own row means they can never collide with the buttons; a status
     * message too long for the row is shortened with an ellipsis instead.
     */
    static JPanel buildControlPanel(JPanel buttonPanel, JLabel statusLabel, JLabel lastUpdateLabel) {
        JPanel statusPanel = new JPanel(new BorderLayout(12, 0));
        statusPanel.setBorder(BorderFactory.createEmptyBorder(0, 8, 4, 8));
        statusPanel.add(statusLabel, BorderLayout.CENTER);
        statusPanel.add(lastUpdateLabel, BorderLayout.EAST);

        JPanel controlPanel = new JPanel(new BorderLayout());
        controlPanel.setBorder(BorderFactory.createTitledBorder("Controls"));
        controlPanel.add(buttonPanel, BorderLayout.CENTER);
        controlPanel.add(statusPanel, BorderLayout.SOUTH);
        return controlPanel;
    }

    /**
     * Starts the alert ticker on the given scheduler. The first check runs at the next
     * wall-clock minute boundary.
     *
     * A fixed-rate schedule is not used because it is driven by the JVM's monotonic clock,
     * which does not advance while the machine sleeps. Every sleep too short to trip the
     * sleep/wake monitor (which restarts the schedulers) pushed the once-a-minute check later
     * by the length of that sleep, so after a day of lid closes and dark wakes the check ran
     * many seconds past the minute — and alerts (most visibly with alertMinutes=0) came late.
     * Instead, each tick re-reads the wall clock: it sleeps until the next minute boundary, but
     * never longer than ALERT_TICK_MAX_MS, so after a sleep the check is at most that late once
     * and then back on the boundary.
     */
    private void startAlertTicker(ScheduledExecutorService scheduler) {
        lastAlertCheckMinute = System.currentTimeMillis() / 60_000L;
        scheduleNextAlertTick(scheduler);
    }

    private void scheduleNextAlertTick(ScheduledExecutorService scheduler) {
        if (scheduler.isShutdown()) {
            return;
        }
        try {
            scheduler.schedule(() -> {
                long minute = System.currentTimeMillis() / 60_000L;
                if (minute != lastAlertCheckMinute) {
                    lastAlertCheckMinute = minute;
                    safeRunScheduledTask("AlertCheck", () -> checkAlertsFromCache());
                }
                scheduleNextAlertTick(scheduler);
            }, msUntilNextAlertTick(System.currentTimeMillis()), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Scheduler was shut down (e.g. restartSchedulers); its replacement runs its own ticker.
        }
    }

    /**
     * Milliseconds to wait before the next alert tick: the time left until the next wall-clock
     * minute boundary, capped at ALERT_TICK_MAX_MS.
     */
    static long msUntilNextAlertTick(long nowMs) {
        return Math.min(60_000L - Math.floorMod(nowMs, 60_000L), ALERT_TICK_MAX_MS);
    }

    private void checkAlertsFromCache() {
        // Since this runs on a background thread, wrap everything in try-catch
        try {
            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "=== Checking Alerts (using cached events) ===");

            // Watchdog: detect and recover from stuck fetch threads
            if (fetchInProgress.get()) {
                long elapsed = System.currentTimeMillis() - fetchStartTimeMs;
                if (elapsed > FETCH_TIMEOUT_MS) {
                    LogManager.getInstance().warn(LogCategory.DATA_FETCH, "Watchdog: fetch has been stuck for " + (elapsed / 1000) + "s. Force-resetting fetchInProgress and updating UI.");
                    fetchInProgress.set(false);
                    SwingUtilities.invokeLater(() -> {
                        statusLabel.setText("Status: Refresh recovered from timeout");
                        refreshButton.setEnabled(true);
                    });
                }
            }

            // Check if refresh needed (more than resyncInterval since last refresh)
            // this is to capture if device has been asleep for some time (ie weekend)
            long resyncMinutes = (long) configManager.getResyncIntervalMinutes();
            if (lastCalendarRefresh == null ||
                ZonedDateTime.now().minusMinutes(resyncMinutes).isAfter(lastCalendarRefresh)) {
                LogManager.getInstance().info(LogCategory.DATA_FETCH, "More than " + resyncMinutes + " minutes since last refresh, triggering calendar update");
                refreshCalendarEvents();
                // If the cache is only slightly overdue (the periodic refresh is running a little
                // late), still alert from it now rather than waiting on the network — otherwise a
                // meeting starting this minute is alerted late by however long the fetch takes.
                // A badly stale cache (e.g. after a weekend asleep) waits for the fresh data.
                if (lastCalendarRefresh == null ||
                    ZonedDateTime.now().minusMinutes(resyncMinutes * 2).isAfter(lastCalendarRefresh)) {
                    return;
                }
            }

            // Make sure cached events exist
            if (lastFetchedEvents == null || lastFetchedEvents.isEmpty()) {
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "No cached events to check");
                return;
            }

            // Snapshot the cached events for thread-safe iteration
            final List<CalendarEvent> updatedEvents = new ArrayList<>(lastFetchedEvents);

            // Update UI and check alerts on the EDT since we're accessing Swing components
            SwingUtilities.invokeLater(() -> {
                try {
                    // Update the UI with recalculated times
                    updateEventsDisplay(updatedEvents);

                    // Refresh tray meeting links (status changes each minute)
                    buildTrayPopupMenu(updatedEvents);

                    // Check for alerts
                    checkForEventAlerts(updatedEvents);
                } catch (Exception e) {
                    LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "Error in EDT processing cached alerts: " + e.getMessage(), e);
                }
            });

        } catch (Exception e) {
            LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "Error checking alerts from cache: " + e.getMessage(), e);
        }
    }

    /**
     * Show settings dialog
     */
    private synchronized void showSettingsDialog() {
        // Token dialog is non-modal, so settings can coexist with it

        if (settingsDialog == null || !settingsDialog.isShowing()) {
            // If the main window is already visible, bring it to the current Space
            // so the new settings dialog appears alongside it.
            // Only do this when already showing — we must not force it visible.
            if (OutlookAlerterUI.this.isShowing()) {
                bringToCurrentSpace(OutlookAlerterUI.this, null);
            } else {
                moveWindowToMouseScreen(OutlookAlerterUI.this);
            }

            settingsDialog = new SettingsDialog(this, configManager, outlookClient);

            // Clean up the reference when closed
            settingsDialog.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(WindowEvent e) {
                    settingsDialog = null;
                }
            });

            // On macOS, use always-on-top temporarily to help bring focus
            if (System.getProperty("os.name").toLowerCase().contains("mac")) {
                settingsDialog.setAlwaysOnTop(true);
                settingsDialog.toFront();
                settingsDialog.requestFocusInWindow();
            }

            settingsDialog.pack();
            moveWindowToMouseScreen(settingsDialog);
            settingsDialog.setVisible(true);
        } else {
            // Both windows are showing. Move them together to the current Space,
            // same as activateWindow() does in the other direction.
            bringToCurrentSpace(OutlookAlerterUI.this, settingsDialog);
            settingsDialog.toFront();
        }
    }

    /**
     * Set the preferred timezone
     * @param timezone The timezone ID to use (e.g., "America/New_York")
     */
    public void setTimezone(String timezone) {
        if (timezone == null || timezone.isEmpty()) {
            return;
        }

        try {
            // Validate the timezone ID
            ZoneId zoneId = ZoneId.of(timezone);
            configManager.updatePreferredTimezone(timezone);
        } catch (Exception e) {
            JOptionPane.showMessageDialog(
                this,
                "Invalid timezone: " + timezone + "\nError: " + e.getMessage(),
                "Timezone Error",
                JOptionPane.ERROR_MESSAGE
            );
        }
    }

    /**
     * Restart all schedulers with the current configuration settings
     * This method is called by the SettingsDialog when settings are saved
     */
    public void restartSchedulers() {
        LogManager.getInstance().info(LogCategory.GENERAL, "[OutlookAlerterUI] Restarting schedulers...");

        stopSchedulers();

        // Reinitialize schedulers to avoid using terminated executors
        // Use daemon threads to ensure they don't prevent JVM shutdown
        alertScheduler = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "AlertScheduler");
            t.setDaemon(true);
            return t;
        });

        calendarScheduler = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "CalendarScheduler");
            t.setDaemon(true);
            return t;
        });

        // Clean up the old screen flasher before creating a new one
        if (screenFlasher != null) {
            try {
                screenFlasher.forceCleanup();
            } catch (Exception e) {
                LogManager.getInstance().error(LogCategory.GENERAL, "[OutlookAlerterUI] Error cleaning up old screen flasher: " + e.getMessage());
            }
            try {
                screenFlasher.dispose();
            } catch (Exception e) {
                LogManager.getInstance().error(LogCategory.GENERAL, "[OutlookAlerterUI] Error disposing old screen flasher: " + e.getMessage());
            }
        }

        // Recreate the screen flasher to pick up new configuration
        screenFlasher = ScreenFlasherFactory.createScreenFlasher();

        startSchedulers();

        LogManager.getInstance().info(LogCategory.GENERAL, "[OutlookAlerterUI] Schedulers restarted successfully");
    }

    /**
     * Start periodic schedulers for calendar refresh and alerts
     */
    private void startSchedulers() {
        if (schedulersRunning) {
            LogManager.getInstance().info(LogCategory.GENERAL, "Schedulers already running");
            return;
        }

        int resyncIntervalSeconds = configManager.getResyncIntervalMinutes() * 60;

        LogManager.getInstance().info(LogCategory.GENERAL, "Starting schedulers... Resync interval: " + resyncIntervalSeconds + " seconds");

        // Schedule periodic calendar data refresh
        calendarScheduler.scheduleAtFixedRate(
            () -> safeRunScheduledTask("CalendarRefresh", () -> refreshCalendarEvents()),
            resyncIntervalSeconds,
            resyncIntervalSeconds,
            TimeUnit.SECONDS
        );

        // Run alert checks at each wall-clock minute boundary so polls fire at :00 seconds.
        // This means alertMinutes=0 fires exactly at meeting start rather than up to 59s early.
        startAlertTicker(alertScheduler);

        schedulersRunning = true;
    }

    /**
     * Stop all schedulers
     */
    private void stopSchedulers() {
        LogManager.getInstance().info(LogCategory.GENERAL, "Stopping schedulers...");

        if (!schedulersRunning) {
            LogManager.getInstance().info(LogCategory.GENERAL, "Schedulers not running");
            return;
        }

        try {
            // Attempt to shut down gracefully
            if (calendarScheduler != null) {
                calendarScheduler.shutdown();
            }
            if (alertScheduler != null) {
                alertScheduler.shutdown();
            }

            // Wait for schedulers to finish their current tasks (reduced timeout for faster recovery)
            if (calendarScheduler != null && !calendarScheduler.awaitTermination(3, TimeUnit.SECONDS)) {
                LogManager.getInstance().info(LogCategory.GENERAL, "Forcing shutdown of calendar scheduler");
                List<Runnable> pending = calendarScheduler.shutdownNow();
                if (pending != null && !pending.isEmpty()) {
                    LogManager.getInstance().info(LogCategory.GENERAL, "Cancelled " + pending.size() + " pending calendar tasks");
                }
            }
            if (alertScheduler != null && !alertScheduler.awaitTermination(3, TimeUnit.SECONDS)) {
                LogManager.getInstance().info(LogCategory.GENERAL, "Forcing shutdown of alert scheduler");
                List<Runnable> pending = alertScheduler.shutdownNow();
                if (pending != null && !pending.isEmpty()) {
                    LogManager.getInstance().info(LogCategory.GENERAL, "Cancelled " + pending.size() + " pending alert tasks");
                }
            }
        } catch (InterruptedException e) {
            LogManager.getInstance().error(LogCategory.GENERAL, "Schedulers interrupted during shutdown: " + e.getMessage());
            if (calendarScheduler != null) {
                calendarScheduler.shutdownNow();
            }
            if (alertScheduler != null) {
                alertScheduler.shutdownNow();
            }
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LogManager.getInstance().error(LogCategory.GENERAL, "Error stopping schedulers: " + e.getMessage(), e);
            // Force shutdown on any error
            if (calendarScheduler != null) {
                try { calendarScheduler.shutdownNow(); } catch (Exception ignored) {}
            }
            if (alertScheduler != null) {
                try { alertScheduler.shutdownNow(); } catch (Exception ignored) {}
            }
        }

        schedulersRunning = false;
        LogManager.getInstance().info(LogCategory.GENERAL, "Schedulers stopped");
    }

    /**
     * Wrapper for scheduled tasks that catches ALL Throwable (including Error).
     * ScheduledExecutorService.scheduleAtFixedRate() silently cancels future executions
     * if the Runnable throws any uncaught exception. This wrapper prevents that.
     */
    private void safeRunScheduledTask(String taskName, Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            // Catch Throwable (not just Exception) to prevent silent scheduler death.
            // ScheduledExecutorService will cancel future executions on uncaught exceptions.
            LogManager.getInstance().error(LogCategory.GENERAL, "[" + taskName + "] Uncaught error in scheduled task (scheduler will continue): " + t.getMessage());
            t.printStackTrace();
        }
    }

    /**
     * Activate window and request user attention, with special handling for macOS
     */
    /**
     * Moves a window to the screen that currently contains the mouse cursor,
     * centering it there. Falls back to the primary screen if detection fails.
     */
    private void moveWindowToMouseScreen(Window window) {
        try {
            Point mousePos = MouseInfo.getPointerInfo().getLocation();
            GraphicsConfiguration targetGC = null;
            for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                Rectangle bounds = gd.getDefaultConfiguration().getBounds();
                if (bounds.contains(mousePos)) {
                    targetGC = gd.getDefaultConfiguration();
                    break;
                }
            }
            if (targetGC == null) {
                targetGC = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration();
            }
            Rectangle screenBounds = targetGC.getBounds();
            Dimension wSize = window.getSize();
            int x = screenBounds.x + (screenBounds.width  - wSize.width)  / 2;
            int y = screenBounds.y + (screenBounds.height - wSize.height) / 2;
            window.setLocation(x, y);
        } catch (Exception ex) {
            // ignore — window stays wherever it was
        }
    }

    /**
     * Moves a window to the mouse screen and forces it into the currently active
     * macOS Space (desktop / full-screen app) by toggling visibility.
     * Safe to call whether the window is already visible or not.
     */
    private void bringToCurrentSpace(Window window) {
        bringToCurrentSpace(window, null);
    }

    /**
     * Moves two windows to the mouse screen and forces both into the currently
     * active macOS Space.
     *
     * Key invariant: each window must receive exactly ONE show event from the
     * macOS window server. The double-close bug is caused by a window receiving
     * two show events (the close button then needs a click to "consume" the
     * extra show before it can actually close).
     *
     * Strategy:
     *   1. If companion is visible, hide it BEFORE hiding the primary, so that
     *      primary.setVisible(true) does NOT auto-restore it (Swing only
     *      auto-restores owned windows whose java visible flag is still true).
     *   2. Toggle primary (hide→show) to reassign it to the current Space.
     *   3. Reposition and show companion manually — exactly 1 show event.
     */
    private void bringToCurrentSpace(Window primary, Window companion) {
        if (primary == null) return;
        boolean isMac = System.getProperty("os.name", "").toLowerCase().contains("mac");
        // 1. Hide companion first so JFrame auto-restore won't re-show it
        boolean companionWasShowing = companion != null && companion.isShowing();
        if (isMac && companionWasShowing) {
            companion.setVisible(false);
        }
        // 2. Reposition and toggle primary
        moveWindowToMouseScreen(primary);
        if (isMac) {
            primary.setVisible(false);
        }
        primary.setVisible(true);
        // 3. Reposition and show companion — exactly 1 show event
        if (companionWasShowing) {
            moveWindowToMouseScreen(companion);
            companion.setVisible(true);
        }
    }

    private void activateWindow() {
        SwingUtilities.invokeLater(() -> {
            try {
                // Bring main window (and any open settings dialog) to current Space together
                Window companion = (settingsDialog != null && settingsDialog.isShowing()) ? settingsDialog : null;
                bringToCurrentSpace(OutlookAlerterUI.this, companion);
                setExtendedState(JFrame.NORMAL);

                // If token dialog is active, just make the main window visible
                // and bring the modal dialog to front — skip the main window's
                // focus-grabbing timers to avoid a focus war on macOS.
                if (isTokenDialogActive) {
                    toFront();
                    bringTokenDialogToFront();
                    return;
                }

                // On macOS, we need special handling to ensure the window comes to front
                if (System.getProperty("os.name").toLowerCase().contains("mac")) {
                    // Set window always-on-top temporarily to help with focus
                    setAlwaysOnTop(true);

                    // First focus attempt
                    toFront();
                    requestFocusInWindow();

                    // Multiple focus requests with delays to ensure window stays on top
                    Timer focusTimer = new Timer(50, e -> {
                        toFront();
                        requestFocusInWindow();
                    });
                    focusTimer.setRepeats(false);
                    focusTimer.start();

                    // Final focus request and cleanup
                    Timer finalFocusTimer = new Timer(200, e -> {
                        toFront();
                        requestFocusInWindow();
                        setAlwaysOnTop(false);  // Remove always-on-top after final focus
                    });
                    finalFocusTimer.setRepeats(false);
                    finalFocusTimer.start();

                } else {
                    // For non-macOS platforms, simple activation is enough
                    toFront();
                    requestFocusInWindow();
                }
            } catch (Exception e) {
                LogManager.getInstance().error(LogCategory.GENERAL, "Error during window activation: " + e.getMessage(), e);
            }
        });
    }

    /**
     * Check if it's safe to show UI dialogs
     * Prevents showing dialogs immediately after system wake which can cause EDT deadlock
     */
    private boolean isSafeToShowUI() {
        long timeSinceWake = System.currentTimeMillis() - lastSystemWakeTime;
        if (timeSinceWake < 10000) {
            LogManager.getInstance().info(LogCategory.GENERAL, "UI: Delaying UI display - system recently woke (" + timeSinceWake + "ms ago)");
            return false;
        }
        return true;
    }

    /**
     * Rebuilds the tray popup menu. Must be called on the EDT.
     * Pass null on startup (before any events are fetched) to build the static menu only.
     */
    private void buildTrayPopupMenu(List<CalendarEvent> events) {
        if (trayPopupMenu == null) return;
        trayPopupMenu.removeAll();

        // --- Static top items ---
        MenuItem showItem = new MenuItem("Show Outlook Alerter");
        showItem.addActionListener(e -> activateWindow());
        trayPopupMenu.add(showItem);

        MenuItem refreshItem = new MenuItem("Refresh Calendar");
        refreshItem.addActionListener(e -> {
            alertedEventIds.clear();
            refreshCalendarEvents();
        });
        trayPopupMenu.add(refreshItem);

        // --- Dynamic meeting items (show up to 10 min before start, through end) ---
        if (events != null) {
            // Effectively-all-day events are excluded from the tray's time-based upcoming list.
            // They do not have reliable start times and do not meaningfully "start in X minutes".
            List<CalendarEvent> upcoming = events.stream()
                    .filter(e -> !e.hasEnded())
                    .filter(e -> !e.isEffectivelyAllDay())
                    .filter(e -> e.isInProgress() || e.getMinutesToStart() <= 10)
                    .sorted((a, b) -> {
                        if (a.getStartTime() == null) return 1;
                        if (b.getStartTime() == null) return -1;
                        int cmp = a.getStartTime().compareTo(b.getStartTime());
                        if (cmp != 0) return cmp;
                        String sa = a.getSubject() != null ? a.getSubject() : "";
                        String sb = b.getSubject() != null ? b.getSubject() : "";
                        return sa.compareToIgnoreCase(sb);
                    })
                    .collect(Collectors.toList());
            if (!upcoming.isEmpty()) {
                trayPopupMenu.addSeparator();
                for (CalendarEvent event : upcoming) {
                    String url = getEffectiveJoinUrl(event);
                    MenuItem item;
                    if (url != null) {
                        item = new MenuItem(buildMeetingTrayLabel(event));
                        item.addActionListener(ev -> {
                            try {
                                com.unhuman.outlookalerter.util.MeetingLauncher.open(url);
                            } catch (Exception ex) {
                                LogManager.getInstance().error(LogCategory.GENERAL, "Failed to open meeting URL: " + ex.getMessage(), ex);
                            }
                        });
                    } else {
                        item = new MenuItem(buildMeetingTrayLabel(event) + " (No Link)");
                        item.setEnabled(false);
                    }
                    trayPopupMenu.add(item);
                }
            } else {
                // No near-future meetings — show when the next one begins
                String nextLabel = getNextMeetingTimeLabel(events);
                if (nextLabel != null) {
                    trayPopupMenu.addSeparator();
                    MenuItem nextItem = new MenuItem(nextLabel);
                    nextItem.setEnabled(false);
                    trayPopupMenu.add(nextItem);
                }
            }
        }

        // --- Static bottom items ---
        trayPopupMenu.addSeparator();
        MenuItem settingsItem = new MenuItem("Settings");
        settingsItem.addActionListener(e -> showSettingsDialog());
        trayPopupMenu.add(settingsItem);
        trayPopupMenu.addSeparator();
        MenuItem exitItem = new MenuItem("Exit");
        exitItem.addActionListener(e -> {
            shutdown();
            System.exit(0);
        });
        trayPopupMenu.add(exitItem);
    }

    // Patterns for extracting meeting join URLs from body HTML / bodyPreview.
    // Anchor href first (highest fidelity — includes ?pwd= and full path).
    private static final Pattern HREF_PATTERN =
            Pattern.compile("href=[\"']?(https?://[^\"'\\s>]+)[\"']?", Pattern.CASE_INSENSITIVE);
    // Fallback: bare URLs in plain text / bodyPreview
    private static final Pattern URL_PATTERN =
            Pattern.compile("https?://[^\\s<>\"']+", Pattern.CASE_INSENSITIVE);

    /**
     * Returns the best URL to join a meeting using a four-tier priority:
     *  1. Graph API onlineMeeting.joinUrl  (set for Teams / Zoom "Make Online" meetings)
     *  2. location field, if it is an HTTP URL
     *  3. href extracted from full body HTML  (catches "Click Here to Join" anchor links, incl. ?pwd=)
     *  4. Bare URL from bodyPreview plain text (last-resort fallback)
     */
    private String getEffectiveJoinUrl(CalendarEvent event) {
        // 1 — Graph joinUrl
        String onlineUrl = event.getOnlineMeetingUrl();
        if (onlineUrl != null && !onlineUrl.isBlank()) {
            return onlineUrl;
        }
        // 2 — scan all semicolon-delimited location tokens for a URL
        // (the URL may appear between room names, not just at the start)
        String loc = event.getLocation();
        if (loc != null) {
            String firstLocUrl = null;
            for (String token : loc.split(";")) {
                String t = token.trim();
                if (t.startsWith("https://") || t.startsWith("http://")) {
                    String urlToken = t.split("\\s")[0];
                    if (isMeetingUrl(urlToken)) return urlToken;
                    if (firstLocUrl == null) firstLocUrl = urlToken;
                }
            }
            if (firstLocUrl != null) return firstLocUrl;
        }
        // 2b — resource attendee display names that are URLs
        // (Zoom added as a conference room may surface here instead of / in addition to location)
        for (String name : event.getResourceAttendees().keySet()) {
            if (name != null && (name.startsWith("https://") || name.startsWith("http://"))) {
                String urlToken = name.split("[;\\s]")[0];
                if (isMeetingUrl(urlToken)) return urlToken;
            }
        }
        // 3 — first meeting-URL href in full body HTML
        String html = event.getBodyHtml();
        if (html != null) {
            Matcher m = HREF_PATTERN.matcher(html);
            String firstHref = null;
            while (m.find()) {
                String url = m.group(1);
                if (isMeetingUrl(url)) return url;
                if (firstHref == null) firstHref = url;
            }
            if (firstHref != null) return firstHref;
        }
        // 4 — bare URL in bodyPreview plain text
        String preview = event.getBodyPreview();
        if (preview != null) {
            Matcher m = URL_PATTERN.matcher(preview);
            if (m.find()) return m.group();
        }
        return null;
    }

    /** Returns true if the URL is a Zoom or Teams meeting join link. */
    private static boolean isMeetingUrl(String url) {
        return url.contains("zoom.us/j/") || url.contains("zoom.us/s/") || url.contains("zoom.us/my/")
                || url.contains("teams.microsoft.com/l/meetup")
                || url.contains("teams.live.com");
    }

    /**
     * Shows the join meeting dialog after a flash is dismissed by user interaction.
     * Presents each alerted event with a join button (clickable if a URL was found,
     * inert with a "(No Link)" suffix otherwise).
     */
    /** Owner window for join dialogs; a seam so tests can show dialogs without a constructed frame. */
    Window joinDialogOwner() {
        return this;
    }

    private void showJoinMeetingDialogOnAllScreens(List<CalendarEvent> events) {
        if (events == null || events.isEmpty()) return;
        if (configManager.getIgnoreAllDayEvents()) {
            events = events.stream().filter(e -> !e.isEffectivelyAllDay()).collect(Collectors.toList());
            if (events.isEmpty()) return;
        }
        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
            "JoinMeetingDialog: showing on all screens for " + events.size() + " event(s)");
        // Close any previously-open dialog session before opening a new one.
        Runnable existing = activeDismissAll.getAndSet(null);
        if (existing != null) existing.run();

        final List<CalendarEvent> snoozedEvents = events;
        // Shared cleanup: stop beeps, mark flash dismissed, clear dismiss reference.
        // Called on both dismiss and snooze paths.
        Runnable cleanup = () -> {
            Thread bt = activeBeepThread;
            if (bt != null) bt.interrupt();
            screenFlasher.markUserDismissed();
            screenFlasher.forceCleanup();
            activeDismissAll.set(null);
        };
        Runnable onDismiss = () -> {
            cleanup.run();
            // Mark all displayed events as interacted (opened or explicitly dismissed, NOT snoozed).
            // If multiple meetings were in the same alert and one was opened, the others are
            // implicitly dismissed here — they will not alert again until their meeting ends.
            for (CalendarEvent event : snoozedEvents) {
                if (event.getId() != null) {
                    interactedEventIds.add(event.getId());
                    LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                        "Marking event as interacted (dismissed/opened): " + event.getSubject());
                }
            }
        };
        Runnable onSnooze = () -> {
            // Only cleanup — do NOT mark events as interacted so they can be re-alerted after snooze.
            cleanup.run();
            int snoozeMin = configManager.getSnoozeMinutes();
            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                "JoinMeetingDialog: snoozed — will re-show in " + snoozeMin + " minute(s)");
            alertScheduler.schedule(() -> {
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
                    "JoinMeetingDialog: snooze timer fired — re-showing dialog");
                SwingUtilities.invokeLater(() -> showJoinMeetingDialogOnAllScreens(snoozedEvents));
            }, snoozeMin, java.util.concurrent.TimeUnit.MINUTES);
        };
        Runnable dismissAll = JoinMeetingDialog.showOnAllScreens(
            joinDialogOwner(), events, this::getEffectiveJoinUrl, onDismiss, onSnooze, cleanup);
        activeDismissAll.set(dismissAll);
    }

    /**
     * Builds a concise tray menu label for a meeting join item.
     * Format:  "Subject (now)"  or  "Subject (in 5m)"
     */
    /**
     * Returns a "Next Meeting at h:mm a" label for the nearest non-ended event in the list,
     * or null when the list is null/empty or all events have ended.
     * Package-private for testing.
     */
    String getNextMeetingTimeLabel(List<CalendarEvent> events) {
        if (events == null) return null;
        // Effectively-all-day events are always excluded from "next meeting starts at" calculations.
        // They span all day and have no specific/reliable start time in this context.
        return events.stream()
                .filter(e -> !e.hasEnded())
                .filter(e -> !e.isEffectivelyAllDay())
                .filter(e -> e.getStartTime() != null)
                .min(Comparator.comparing(CalendarEvent::getStartTime))
                .map(e -> "Next Meeting at " + e.getStartTime()
                        .format(DateTimeFormatter.ofPattern("h:mm a")))
                .orElse(null);
    }

    /**
     * Extracts the physical (non-URL) portion of a location field, de-duplicated.
     * The location may be a composite like
     *   "https://zoom.us/j/123; ~ Room A~ Room B".
     * Splits on ";", discards URL segments, strips leading "~" chars, and
     * joins remaining unique room tokens with ", ".
     * When the event carries resource-attendee data, only rooms whose status is
     * "accepted" are included. When there is no attendee data the full set of
     * physical room tokens is returned (no filtering).
     * Returns null when there is no non-URL content after filtering.
     */
    private String extractPhysicalLocation(CalendarEvent event) {
        String location = event.getLocation();
        if (location == null || location.isBlank()) return null;
        java.util.Map<String, String> resourceAttendees = event.getResourceAttendees();
        boolean hasAttendeeData = !resourceAttendees.isEmpty();
        // Collect unique room names in encounter order
        java.util.LinkedHashSet<String> rooms = new java.util.LinkedHashSet<>();
        for (String part : location.split(";")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty() || trimmed.toLowerCase().startsWith("http")) continue;
            // Each non-URL segment may itself be "~" delimited (e.g. "~ Room A~ Room B")
            for (String sub : trimmed.split("~")) {
                String room = sub.trim();
                if (!room.isEmpty()) rooms.add(room);
            }
        }
        if (rooms.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String room : rooms) {
            if (hasAttendeeData) {
                // Only show rooms that have explicitly accepted
                String status = null;
                for (java.util.Map.Entry<String, String> entry : resourceAttendees.entrySet()) {
                    if (entry.getKey().equalsIgnoreCase(room)) { status = entry.getValue(); break; }
                }
                if (!"accepted".equalsIgnoreCase(status)) continue;
            }
            if (sb.length() > 0) sb.append(", ");
            sb.append(room);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    private String buildMeetingTrayLabel(CalendarEvent event) {
        String subject = event.getSubject() != null ? event.getSubject() : "Meeting";
        if (subject.length() > 35) {
            subject = subject.substring(0, 34) + "\u2026";
        }
        String timeHint = event.isInProgress() ? "now" : "in " + event.getMinutesToStart() + "m";
        String label = subject + " (" + timeHint + ")";
        String physicalLocation = extractPhysicalLocation(event);
        if (physicalLocation != null) {
            label += " @ " + physicalLocation;
        }
        return label;
    }

    /**
     * Bring the token dialog to the front if it's currently active.
     * Safe to call from any thread.
     */
    private void bringTokenDialogToFront() {
        SimpleTokenDialog dialog = SimpleTokenDialog.getCurrentInstance();
        if (dialog != null) {
            dialog.bringToFront();
        }
    }

    /**
     * Dismiss the login/token dialog automatically when a background
     * silent re-authentication has already succeeded.
     * If the dialog is not currently showing this is a no-op.
     * Safe to call from any thread.
     */
    private void dismissTokenDialogIfActive() {
        if (isTokenDialogActive) {
            SimpleTokenDialog dialog = SimpleTokenDialog.getCurrentInstance();
            if (dialog != null && dialog.isVisible()) {
                LogManager.getInstance().info(LogCategory.DATA_FETCH,
                        "Auto-dismissing token dialog — background authentication succeeded");
                dialog.dismissWithBackgroundSuccess();
            }
        }
    }

    /**
     * Check if EDT is responsive
     * @return true if EDT is responsive, false otherwise
     */
    private boolean isEDTResponsive() {
        try {
            final boolean[] completed = new boolean[]{false};
            final CountDownLatch latch = new CountDownLatch(1);

            SwingUtilities.invokeLater(() -> {
                completed[0] = true;
                latch.countDown();
            });

            // Wait up to 2 seconds for EDT to respond
            boolean responded = latch.await(2, TimeUnit.SECONDS);
            return responded && completed[0];
        } catch (Exception e) {
            LogManager.getInstance().error(LogCategory.GENERAL, "EDT responsiveness check failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Prompt the user for tokens using the SimpleTokenDialog.
     * Backwards-compatible overload that auto-resolves the MSAL provider from outlookClient.
     * @param signInUrl The URL for signing in.
     * @return A map containing the tokens, or null if the user cancels.
     */
    public Map<String, String> promptForTokens(String signInUrl) {
        com.unhuman.outlookalerter.core.MsalAuthProvider provider =
                (outlookClient != null) ? outlookClient.getMsalAuthProvider() : null;
        return promptForTokens(signInUrl, provider);
    }

    /**
     * Prompt the user for tokens using the SimpleTokenDialog.
     * @param signInUrl The URL for signing in.
     * @param msalAuthProvider The MSAL authentication provider (may be null).
     * @return A map containing the tokens, or null if the user cancels.
     */
    public Map<String, String> promptForTokens(String signInUrl, com.unhuman.outlookalerter.core.MsalAuthProvider msalAuthProvider) {
        try {
            // Wait until it's safe to show UI (e.g., after system wake stabilizes).
            // Block the calling thread instead of returning null, because returning
            // null is treated as "user cancelled" by getTokensFromUser() and the
            // dialog would never be shown.
            int safetyWaitAttempts = 0;
            while (!isSafeToShowUI() && safetyWaitAttempts < 10) {
                LogManager.getInstance().info(LogCategory.DATA_FETCH,
                        "UI: Waiting for system to stabilize before showing token dialog (attempt " + (safetyWaitAttempts + 1) + ")");
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                safetyWaitAttempts++;
            }

            // Check EDT responsiveness
            // Wait for EDT to become responsive (flash/banner creation may temporarily
            // saturate the EDT, but that's transient — wait rather than give up).
            int edtWaitAttempts = 0;
            while (!isEDTResponsive() && edtWaitAttempts < 5) {
                LogManager.getInstance().info(LogCategory.DATA_FETCH,
                        "UI: EDT busy, waiting before showing token dialog (attempt " + (edtWaitAttempts + 1) + ")");
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                edtWaitAttempts++;
            }

            isTokenDialogActive = true;
            SwingUtilities.invokeLater(() -> updateIcons(true));  // Show invalid token state

            // Make sure we have a valid sign-in URL, default to Microsoft Graph URL if not
            String effectiveSignInUrl = signInUrl;
            if (effectiveSignInUrl == null || effectiveSignInUrl.trim().isEmpty()) {
                effectiveSignInUrl = SimpleTokenDialog.DEFAULT_GRAPH_URL;
                LogManager.getInstance().info(LogCategory.DATA_FETCH, "UI mode: Using default sign-in URL: " + effectiveSignInUrl);
            }

            SimpleTokenDialog dialog = SimpleTokenDialog.getInstance(effectiveSignInUrl, msalAuthProvider);
            dialog.show();
            Map<String, String> tokens = dialog.getTokens();

            LogManager.getInstance().info(LogCategory.DATA_FETCH, "UI mode: Token dialog returned: " + (tokens != null ? "tokens" : "null (cancelled)"));

            // If tokens were obtained and certificate validation setting might have changed,
            // ensure the HTTP client is updated
            if (tokens != null && outlookClient != null) {
                if (tokens.containsKey("ignoreCertValidation")) {
                    // Parse the string value explicitly by comparing to "true"
                    boolean ignoreCertValidation = "true".equalsIgnoreCase(tokens.get("ignoreCertValidation"));
                    LogManager.getInstance().info(LogCategory.DATA_FETCH, "UI mode: Certificate validation from dialog: " +
                           (ignoreCertValidation ? "disabled" : "enabled") +
                           " (Raw value: '" + tokens.get("ignoreCertValidation") + "')");
                    outlookClient.updateCertificateValidation(ignoreCertValidation);
                } else {
                    LogManager.getInstance().info(LogCategory.DATA_FETCH, "UI mode: No certificate validation setting in tokens, updating HTTP client anyway");
                    outlookClient.updateHttpClient();
                }
            } else {
                // Only update status if dialog was cancelled or failed
                SwingUtilities.invokeLater(() -> {
                    statusLabel.setText("Status: Authentication cancelled");
                    refreshButton.setEnabled(true);
                });
            }

            // Ensure the dialog is properly disposed
            try {
                if (dialog != null) {
                    dialog.dispose();
                }
            } catch (Exception e) {
                LogManager.getInstance().error(LogCategory.DATA_FETCH, "UI mode: Error disposing token dialog: " + e.getMessage());
            }

            return tokens;
        } catch (Exception e) {
            LogManager.getInstance().error(LogCategory.DATA_FETCH, "UI mode: Error in promptForTokens: " + e.getMessage(), e);
            return null;
        } finally {
            isTokenDialogActive = false;
        }
    }

    /** Delay choices (seconds) in the Test Alerts dropdown; 0 = fire immediately. */
    static final int[] TEST_ALERT_DELAYS_SECONDS = {0, 5, 10, 30};

    /** Dropdown selection used when the saved delay is not one of the choices. */
    static final int DEFAULT_TEST_ALERT_DELAY_SECONDS = 5;

    private static final String TEST_ALERTS_LABEL = "Test Alerts";
    private static final String CANCEL_TEST_LABEL = "Cancel Test";

    private JButton testAlertsButton;
    private JComboBox<String> testAlertDelayCombo;

    /** Countdown timer for a delayed test alert; null when none is pending. EDT only. */
    private Timer pendingTestAlertTimer;

    /** Dropdown label for a test alert delay choice (self-describing, so no separate label). */
    static String testAlertDelayLabel(int delaySeconds) {
        return delaySeconds <= 0 ? "No Delay" : delaySeconds + "s Delay";
    }

    /** Dropdown index for a saved delay; falls back to the default choice if not offered. */
    static int testAlertDelayIndex(int savedDelaySeconds) {
        int fallback = 0;
        for (int i = 0; i < TEST_ALERT_DELAYS_SECONDS.length; i++) {
            if (TEST_ALERT_DELAYS_SECONDS[i] == savedDelaySeconds) return i;
            if (TEST_ALERT_DELAYS_SECONDS[i] == DEFAULT_TEST_ALERT_DELAY_SECONDS) fallback = i;
        }
        return fallback;
    }

    /** Status line shown while a delayed test alert counts down. */
    static String testAlertCountdownStatus(int secondsRemaining) {
        return "Status: Test alert in " + secondsRemaining + "s — arrange your desktop now";
    }

    /**
     * Fires a test alert now, or after {@code delaySeconds} with a countdown in the status line.
     * Must be called on the EDT.
     */
    void scheduleTestAlert(int delaySeconds) {
        cancelPendingTestAlert();
        if (delaySeconds <= 0) {
            fireTestAlert();
            return;
        }
        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING,
            "Test Alerts: test alert scheduled in " + delaySeconds + "s");
        final int[] remaining = {delaySeconds};
        statusLabel.setText(testAlertCountdownStatus(remaining[0]));
        testAlertsButton.setText(CANCEL_TEST_LABEL);
        Timer countdown = new Timer(1000, null);
        countdown.addActionListener(tick -> {
            remaining[0]--;
            if (remaining[0] <= 0) {
                countdown.stop();
                pendingTestAlertTimer = null;
                testAlertsButton.setText(TEST_ALERTS_LABEL);
                statusLabel.setText("Status: Ready");
                fireTestAlert();
            } else {
                statusLabel.setText(testAlertCountdownStatus(remaining[0]));
            }
        });
        pendingTestAlertTimer = countdown;
        countdown.start();
    }

    /** Cancels a pending delayed test alert, if any. Must be called on the EDT. */
    void cancelPendingTestAlert() {
        Timer pending = pendingTestAlertTimer;
        if (pending != null) {
            pending.stop();
            pendingTestAlertTimer = null;
            testAlertsButton.setText(TEST_ALERTS_LABEL);
            statusLabel.setText("Status: Ready");
            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "Test Alerts: pending test alert cancelled");
        }
    }

    /** Fires all alert components for a synthetic test meeting. */
    private void fireTestAlert() {
        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "Test Alerts: Starting test alert sequence");

        // Create a test event for the flash
        CalendarEvent testEvent = new CalendarEvent();
        testEvent.setSubject("Test Alert - Meeting Alert Demo");
        testEvent.setLocation("Test Location");
        testEvent.setStartTime(java.time.ZonedDateTime.now().plusMinutes(1));
        testEvent.setEndTime(java.time.ZonedDateTime.now().plusMinutes(31));
        testEvent.setIsOnlineMeeting(false);

        List<CalendarEvent> testEvents = new ArrayList<>();
        testEvents.add(testEvent);

        performFullAlert(
            "Test meeting alert - All alert components",
            "Test Alert",
            "This is a test of all alert components",
            testEvents
        );
    }

    /**
     * Fire all alert components: audio beep, banner frame, tray notification, and screen flash.
     * This is the single consistent entry point for ALL alerts (meeting alerts, token failures, test alerts).
     * Can be called from any thread — EDT and background operations are handled internally.
     *
     * @param bannerText Text shown in the on-screen banner frame
     * @param notificationTitle Title for the system tray notification
     * @param notificationMessage Body text for the system tray notification
     * @param events Calendar events to flash on screen (may be synthetic for non-meeting alerts)
     */
    public void performFullAlert(String bannerText, String notificationTitle, String notificationMessage, List<CalendarEvent> events) {
        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "performFullAlert: banner='" + bannerText + "' events=" + (events != null ? events.size() : 0));
        lastAlertedEvents = (events != null) ? new ArrayList<>(events) : Collections.emptyList();

        // ========== ALERT COMPONENT 1: Audio beep (highest priority, separate thread) ==========
        Thread beepThread = new Thread(() -> {
            try {
                int count = Math.max(0, configManager.getAlertBeepCount());
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertBeep: Starting beep sequence (count: " + count + ")");
                int successCount = 0;
                // Note: afplay is NOT launched here. It is launched from the onFlashReady
                // callback (Mac) or banner delay timer so that audio only plays when flash
                // windows are confirmed visible.  Firing afplay here would play sound even
                // when MacScreenFlasher silently skips the flash due to validation failure.

                for (int i = 0; i < count; i++) {
                    try {
                        Toolkit.getDefaultToolkit().beep();
                        successCount++;
                        if (i < count - 1) {
                            Thread.sleep(250);
                        }
                    } catch (InterruptedException ie) {
                        LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertBeep: Interrupted during beep sequence");
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Exception ex) {
                        LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertBeep: Error during beep " + (i + 1) + ": " + ex.getMessage());
                    }
                }
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertBeep: Beep sequence completed (" + successCount + "/" + count + " beeps)");
            } catch (Exception ex) {
                LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertBeep: Error in beep sequence: " + ex.getMessage());
            }
        }, "AlertBeepThread");
        beepThread.setDaemon(true);
        beepThread.start();
        activeBeepThread = beepThread;

        // ========== ALERT COMPONENT 3: Banner frame (shown once flash is visible) ==========
        final String bannerTextFinal = bannerText;

        // ========== ALERT COMPONENT 2: Screen flash (separate thread, started FIRST) ==========
        // Flash starts before the banner so when the banner appears it renders
        // directly on top of an already-visible flash — no z-order reversal flicker.
        if (events != null && !events.isEmpty()) {
            // On Mac, register a callback so the banner appears right after flash windows render,
            // avoiding both a guessed delay and z-order reversal flicker.
            // On other platforms, show the banner after a short delay.
            if (screenFlasher instanceof MacScreenFlasher) {
                MacScreenFlasher.setOnFlashReady(() -> {
                    try {
                        showAlertBanner(bannerTextFinal);
                        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertBanner: Banner shown successfully (Mac callback)");
                    } catch (Exception ex) {
                        LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertBanner: Error showing banner: " + ex.getMessage(), ex);
                    }
                    // Play afplay here — flash windows are confirmed visible at this point.
                    // Firing it from the beep thread would play sound even when the flash
                    // silently fails validation (display not ready, headless, etc).
                    playMacAudio("AlertBeep: Started macOS afplay (flash confirmed visible)");
                    showJoinMeetingDialogOnAllScreens(events);
                });
            } else {
                // Non-Mac: show banner and dialogs after a brief delay to let flash windows render first
                Timer bannerDelayTimer = new Timer(300, (ActionEvent timerEvt) -> {
                    try {
                        showAlertBanner(bannerTextFinal);
                        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertBanner: Banner shown successfully (delayed)");
                    } catch (Exception ex) {
                        LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertBanner: Error showing banner: " + ex.getMessage(), ex);
                    }
                    showJoinMeetingDialogOnAllScreens(events);
                });
                bannerDelayTimer.setRepeats(false);
                bannerDelayTimer.start();
            }

            new Thread(() -> {
                try {
                    LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "ScreenFlasher: Starting flashMultiple for " + events.size() + " events");
                    screenFlasher.flashMultiple(events);
                    LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "ScreenFlasher: Finished flashMultiple");
                    // Post-flash beep if enabled.
                    // flashMultiple() is now a blocking call on MacScreenFlasher: it returns only
                    // after forceCleanup() has run (i.e. the flash windows have been disposed).
                    // No extra sleep is needed here — the flash duration has already elapsed.
                    if (configManager.getAlertBeepAfterFlash() && !screenFlasher.wasUserDismissed()) {
                        int postBeepCount = Math.max(0, configManager.getAlertBeepCount());
                        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertBeep: Starting post-flash beep sequence (count: " + postBeepCount + ")");

                        // Play afplay fallback again so audio is heard even when Alert Volume is 0.
                        // Unlike the initial afplay (which is tied to flash confirmation), we know
                        // the flash was shown because we just waited flashDurationMs for it to complete.
                        if (postBeepCount > 0) {
                            playMacAudio("AlertBeep: Started macOS afplay (post-flash)");
                        }

                        for (int i = 0; i < postBeepCount; i++) {
                            try {
                                Toolkit.getDefaultToolkit().beep();
                                if (i < postBeepCount - 1) {
                                    Thread.sleep(250);
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            } catch (Exception bex) {
                                LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertBeep: Post-flash beep error: " + bex.getMessage());
                            }
                        }
                        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertBeep: Post-flash beep sequence completed");
                    }
                } catch (Exception ex) {
                    LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "ScreenFlasher: Exception during flashMultiple: " + ex.getMessage(), ex);
                }
            }, "ScreenFlasherThread").start();
        } else {
            // No flash events — show banner immediately
            SwingUtilities.invokeLater(() -> {
                try {
                    showAlertBanner(bannerText);
                    LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertBanner: Banner shown (no flash)");
                } catch (Exception ex) {
                    LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertBanner: Error showing banner: " + ex.getMessage());
                }
            });
        }

        // ========== ALERT COMPONENT 4: Tray notification + icon flash (EDT required) ==========
        SwingUtilities.invokeLater(() -> {
            try {
                showTrayNotification(notificationTitle, notificationMessage, TrayIcon.MessageType.INFO);
                LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, "AlertTray: Tray notification shown successfully");
            } catch (Exception ex) {
                LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "AlertTray: Error showing tray notification: " + ex.getMessage());
            }
            // Flash tray icon yellow/blue for TRAY_FLASH_DURATION_MULTIPLIER times the screen flash duration
            int durationMs = Math.max(1000, configManager.getFlashDurationSeconds() * 1000) * TRAY_FLASH_DURATION_MULTIPLIER;
            startTrayIconFlash(durationMs);
        });
    }

    /**
     * Flash the tray icon between yellow and blue at 0.5-second intervals for
     * {@code durationMs} milliseconds, then restore the health-based icon.
     * Must be called on the EDT.
     */
    private void startTrayIconFlash(int durationMs) {
        if (trayIcon == null) return;
        // Stop any in-progress flash first
        if (trayFlashTimer != null && trayFlashTimer.isRunning()) {
            trayFlashTimer.stop();
        }
        trayIconFlashing = true;
        final boolean[] yellowPhase = {true};
        trayIcon.setImage(IconManager.getAlertFlashIconImage(true)); // immediate first frame
        trayFlashTimer = new javax.swing.Timer(500, e -> {
            yellowPhase[0] = !yellowPhase[0];
            if (trayIcon != null) {
                trayIcon.setImage(IconManager.getAlertFlashIconImage(yellowPhase[0]));
            }
        });
        trayFlashTimer.start();
        // Restore normal icon when flash duration expires
        javax.swing.Timer stopTimer = new javax.swing.Timer(durationMs, e -> {
            trayFlashTimer.stop();
            restoreTrayIcon();
        });
        stopTimer.setRepeats(false);
        stopTimer.start();
    }

    /** Restore the tray icon to reflect the current connection health. Must be called on the EDT. */
    private void restoreTrayIcon() {
        trayIconFlashing = false;
        if (trayIcon != null) {
            boolean invalid = currentIconInvalidState != null && currentIconInvalidState;
            trayIcon.setImage(IconManager.getIconImage(invalid));
        }
    }

    /**
     * Play macOS audio via {@code afplay} so the alert sound is heard even when
     * System Preferences → Sound → Alert Volume is set to 0 (which silences
     * {@link java.awt.Toolkit#beep()}).  This is intentionally separated from
     * the beep thread so it can be called only after flash windows are confirmed
     * visible, preventing sound from playing when the flash silently fails.
     *
     * @param logMessage context string written to the ALERT_PROCESSING log
     */
    private void playMacAudio(String logMessage) {
        if (!System.getProperty("os.name", "").toLowerCase().contains("mac")) {
            return;
        }
        // Respect the "alert sound enabled" setting
        if (configManager != null && !configManager.getAlertSoundEnabled()) {
            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, logMessage + ": alert sound disabled by user setting");
            return;
        }
        try {
            // Use the configured path first; fall back to the built-in chain if the file is missing.
            String configured = (configManager != null) ? configManager.getAlertSoundPath() : null;
            String[] soundPaths;
            if (configured != null && !configured.isBlank()) {
                soundPaths = new String[]{
                    configured,
                    "/System/Library/Sounds/Glass.aiff",
                    "/System/Library/Sounds/Funk.aiff",
                    "/System/Library/Sounds/Submarine.aiff"
                };
            } else {
                soundPaths = new String[]{
                    "/System/Library/Sounds/Glass.aiff",
                    "/System/Library/Sounds/Funk.aiff",
                    "/System/Library/Sounds/Submarine.aiff"
                };
            }
            for (String soundPath : soundPaths) {
                if (new java.io.File(soundPath).exists()) {
                    try {
                        // Use ProcessBuilder for better cross-JDK compatibility on macOS
                        // (avoids "posix_spawn failed" errors on some JDK installations)
                        ProcessBuilder pb = new ProcessBuilder("afplay", soundPath);
                        pb.inheritIO();
                        pb.start();
                        LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, logMessage + ": " + soundPath);
                    } catch (java.io.IOException pbEx) {
                        // ProcessBuilder also failed — try the deprecated Runtime.exec() as fallback
                        try {
                            Runtime.getRuntime().exec(new String[]{"afplay", soundPath});
                            LogManager.getInstance().info(LogCategory.ALERT_PROCESSING, logMessage + " (fallback): " + soundPath);
                        } catch (Exception runtimeEx) {
                            // Both methods failed — log at warning level since alert audio is non-critical
                            LogManager.getInstance().warn(LogCategory.ALERT_PROCESSING,
                                "AlertBeep: Could not start afplay via ProcessBuilder or Runtime.exec(): " +
                                pbEx.getMessage() + " / " + runtimeEx.getMessage());
                            continue;  // Try next sound file
                        }
                    }
                    break;
                }
            }
        } catch (Exception afEx) {
            LogManager.getInstance().warn(LogCategory.ALERT_PROCESSING,
                "AlertBeep: Unexpected error in playMacAudio: " + afEx.getMessage());
        }
    }

    /**
     * Immediately dismiss any active alert flash windows and banner overlays.
     * Called when the user presses a key or clicks the mouse during an alert.
     */
    private void dismissAlerts() {
        if (screenFlasher != null) {
            screenFlasher.forceCleanup();
        }
        for (JFrame banner : alertBannerWindows) {
            banner.dispose();
        }
        alertBannerWindows.clear();
        if (trayFlashTimer != null && trayFlashTimer.isRunning()) {
            trayFlashTimer.stop();
        }
        restoreTrayIcon();
    }

    /**
     * Show a prominent notification banner at the top of the screen when an alert fires.
     * Creates a frame border around each monitor plus a text banner at the top.
     */
    private void showAlertBanner(String message) {
        try {
            // Note: This method is already called on the EDT by the orchestration code,
            // so no additional invokeLater wrapper is needed (double-nesting delays rendering).

            // Close any existing banners first
            for (JFrame banner : alertBannerWindows) {
                banner.dispose();
            }
            alertBannerWindows.clear();

            String bannerColorHex = (configManager != null && configManager.getAlertBannerColor() != null)
                    ? configManager.getAlertBannerColor() : "#dc0000";
            Color bgTemp;
            try { bgTemp = Color.decode(bannerColorHex); } catch (Exception colorEx) { bgTemp = new Color(220, 0, 0); }
            final Color bg = bgTemp;
            String bannerTextColorHex = (configManager != null && configManager.getAlertBannerTextColor() != null)
                    ? configManager.getAlertBannerTextColor() : "#ffffff";
            Color fgTemp;
            try { fgTemp = Color.decode(bannerTextColorHex); } catch (Exception colorEx) { fgTemp = Color.WHITE; }
            final Color fg = fgTemp;

            // Use a single full-screen transparent window per monitor to paint the
            // border frame + top text banner. This eliminates seam artifacts that
            // occur when multiple overlapping windows are composited by macOS.
            // The top banner text is ALSO rendered inside the flash window's HTML
            // as a fallback in case the banner window gets obscured by z-order.
            GraphicsDevice[] screens = GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices();
            for (GraphicsDevice screen : screens) {
                try {
                    Rectangle bounds = screen.getDefaultConfiguration().getBounds();

                    // Account for macOS menu bar (and any other OS chrome) so the
                    // top banner text isn't clipped behind it on regular desktops.
                    // Full-screen apps hide the menu bar, so insets will be 0 there.
                    Insets screenInsets = Toolkit.getDefaultToolkit().getScreenInsets(screen.getDefaultConfiguration());
                    int frameX = (int) bounds.getX();
                    int frameY = (int) bounds.getY() + screenInsets.top;
                    int frameW = (int) bounds.getWidth();
                    int frameH = (int) bounds.getHeight() - screenInsets.top;

                    // Calculate border thickness from text height
                    JLabel sizeRef = new JLabel("X");
                    sizeRef.setFont(sizeRef.getFont().deriveFont(Font.BOLD, 18f));
                    sizeRef.setBorder(BorderFactory.createEmptyBorder(10, 20, 10, 20));
                    final int borderThickness = (int) (sizeRef.getPreferredSize().height + 10);
                    final String bannerMessage = message;

                    JFrame frameWindow = new JFrame(screen.getDefaultConfiguration());
                    // Title identifies the NSWindow for MacWindowElevator (undecorated, so never displayed)
                    frameWindow.setTitle(MacWindowElevator.BANNER_WINDOW_TITLE);
                    frameWindow.setUndecorated(true);
                    frameWindow.setType(JFrame.Type.POPUP);
                    frameWindow.setBackground(new Color(0, 0, 0, 0));  // fully transparent

                    // Custom panel that paints only the border regions and top text
                    JPanel framePanel = new JPanel() {
                        @Override
                        protected void paintComponent(Graphics g) {
                            // Do NOT call super — we want transparency in the center
                            Graphics2D g2 = (Graphics2D) g.create();
                            int w = getWidth();
                            int h = getHeight();

                            g2.setColor(bg);

                            // Top bar
                            g2.fillRect(0, 0, w, borderThickness);
                            // Left strip
                            g2.fillRect(0, borderThickness, borderThickness, h - borderThickness);
                            // Right strip
                            g2.fillRect(w - borderThickness, borderThickness, borderThickness, h - borderThickness);
                            // Bottom strip
                            g2.fillRect(0, h - borderThickness, w, borderThickness);

                            // Draw banner text in the top bar
                            g2.setColor(fg);
                            g2.setFont(getFont().deriveFont(Font.BOLD, 18f));
                            FontMetrics fm = g2.getFontMetrics();
                            int textWidth = fm.stringWidth(bannerMessage);
                            int textX = (int) ((w - textWidth) / 2);
                            int textY = (int) ((borderThickness + fm.getAscent() - fm.getDescent()) / 2);
                            g2.drawString(bannerMessage, textX, textY);

                            g2.dispose();
                        }
                    };
                    framePanel.setOpaque(false);
                    frameWindow.setContentPane(framePanel);
                    frameWindow.setBounds(frameX, frameY, frameW, frameH);
                    frameWindow.setAlwaysOnTop(true);
                    frameWindow.setVisible(true);
                    alertBannerWindows.add(frameWindow);

                } catch (Exception screenEx) {
                    // Per-screen isolation: one monitor failure must not prevent others
                    LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "Error creating banner for screen '" + screen.getIDstring() + "': " + screenEx.getMessage());
                }
            }

            // Auto-hide after a few seconds (always set up, even if some screens failed)
            if (!alertBannerWindows.isEmpty()) {
                // Register banner windows with the flash's elevation timer so it
                // re-elevates them after each of its own toFront() calls.
                // This cooperative approach avoids two timers fighting each other.
                if (screenFlasher instanceof MacScreenFlasher) {
                    MacScreenFlasher.registerOverlayWindows(alertBannerWindows);
                }

                int bannerDurationMs = configManager.getFlashDurationSeconds() * 1000;
                Timer hideTimer = new Timer(bannerDurationMs, (ActionEvent e) -> {
                    if (screenFlasher instanceof MacScreenFlasher) {
                        MacScreenFlasher.clearOverlayWindows();
                    }
                    for (JFrame banner : alertBannerWindows) {
                        banner.dispose();
                    }
                    alertBannerWindows.clear();
                });
                hideTimer.setRepeats(false);
                hideTimer.start();
            }
        } catch (Exception e) {
            LogManager.getInstance().error(LogCategory.ALERT_PROCESSING, "Error showing alert banner: " + e.getMessage());
        }
    }

    /**
     * Show the log viewer dialog
     * Creates a new one if none exists or reuses the existing one
     */
    private synchronized void showLogsDialog() {
        if (logViewer == null || !logViewer.isDisplayable()) {
            // Create and show the new log viewer dialog
            logViewer = new LogViewer(this);

            // Clean up the reference when closed
            logViewer.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosed(WindowEvent e) {
                    logViewer = null;
                }
            });

            // Display the dialog
            logViewer.setVisible(true);

            // Request user attention on macOS
            if (System.getProperty("os.name").toLowerCase().contains("mac")) {
                try {
                    Taskbar taskbar = Taskbar.getTaskbar();
                    taskbar.requestUserAttention(true, false);
                } catch (Exception e) {
                    LogManager.getInstance().info(LogCategory.GENERAL, "Could not request user attention: " + e.getMessage());
                }
            }
        } else {
            // Bring to front if it already exists
            logViewer.toFront();
            logViewer.repaint();
        }
    }
}
