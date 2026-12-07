# OutlookAlerter — UI Components Spec

## Overview

The GUI is a Swing-based desktop application that runs as a system tray icon. The main window displays upcoming calendar events and provides controls for settings, logs, refresh, and test alerts.

---

## OutlookAlerterUI (Main Window)

**Location:** `com.unhuman.outlookalerter.ui.OutlookAlerterUI`  
**Extends:** `JFrame`  
**Entry:** `start(showWindow = false)` — starts schedulers, sets up sleep/wake monitoring, minimizes to tray

### Window Layout

```
┌──────────────────────────────────────────────────────┐
│  Controls                                            │
│ ┌──────────────────────────┐ ┌─────────────────────┐ │
│ │ [Refresh] [Settings]     │ │ Status: Connected   │ │
│ │ [Logs] [Exit] [Test]     │ │ Last update: 2:30pm │ │
│ └──────────────────────────┘ └─────────────────────┘ │
├──────────────────────────────────────────────────────┤
│  Upcoming Calendar Events                            │
│ ┌──────────────────────────────────────────────────┐ │
│ │ == ALL DAY EVENTS ==                             │ │
│ │  • Company Holiday (Non-Alertable)               │ │
│ │                                                  │ │
│ │ == CURRENTLY IN PROGRESS ==                      │ │
│ │ 2:00 PM - 2:30 PM  Team Standup (In progress)   │ │
│ │                                                  │ │
│ │ == NEXT MEETINGS ==                              │ │
│ │ 3:00 PM - 3:30 PM  Design Review (in 28 min)    │ │
│ │ ...                                              │ │
│ └──────────────────────────────────────────────────┘ │
└──────────────────────────────────────────────────────┘
```

### Test Alerts Button

An unlabeled delay dropdown sits to the right of **Test Alerts**: *No Delay*, *5s Delay*,
*10s Delay*, *30s Delay* (`TEST_ALERT_DELAYS_SECONDS`, labels from `testAlertDelayLabel()`). It
defaults to *5s Delay*; the selection is saved on change to `testAlertDelaySeconds` in
`config.properties` and restored on startup (`testAlertDelayIndex()` falls back to 5s for values
not in the list). A delayed test counts down in the status line
(`Status: Test alert in Ns — arrange your desktop now`) so the user can switch apps, enter full
screen or change Space before the alert fires — the way real alerts are missed. While a test is
pending the button reads **Cancel Test**; clicking it cancels. The test fires `performFullAlert()`
with a synthetic "Test Alert - Meeting Alert Demo" event, so the `[AlertVisibility]` and dismissal
logs cover it too.

- **Size:** 800×600, centered
- **Close behavior:** Minimizes to tray (if supported), else prompts to exit
- **Icon:** Programmatically generated via `IconManager`

### Key Fields

| Field | Type | Description |
|---|---|---|
| `configManager` | `ConfigManager` | Singleton config access |
| `outlookClient` | `OutlookClient` | Graph API client |
| `screenFlasher` | `ScreenFlasher` | Platform-specific flasher |
| `eventsTextArea` | `JTextArea` | Monospaced 12pt, non-editable, shows events |
| `statusLabel` | `JLabel` | Connection/alert status |
| `lastUpdateLabel` | `JLabel` | Timestamp of last refresh |
| `trayIcon` | `TrayIcon` | System tray icon |
| `alertScheduler` | `ScheduledExecutorService` | 60s polling for alert checks |
| `calendarScheduler` | `ScheduledExecutorService` | Configurable polling for API fetches |
| `alertedEventIds` | `Set<String>` | ConcurrentHashMap-backed, prevents duplicate alerts |
| `lastFetchedEvents` | `List<CalendarEvent>` | Cached events from last API call |
| `lastCalendarRefresh` | `volatile ZonedDateTime` | Timestamp of last successful fetch |
| `alertBannerWindows` | `List<JFrame>` | Active banner overlay windows |
| `currentIconInvalidState` | `Boolean` | Tracks icon state to avoid redundant updates |

### Public Methods

| Method | Description |
|---|---|
| `start(showWindow)` | Initializes schedulers and sleep/wake monitoring |
| `performFullAlert(banner, title, msg, events)` | Fires all 4 alert components |
| `promptForTokens(signInUrl)` | Shows token dialog, returns `{accessToken, ignoreCertValidation}` |
| `restartSchedulers()` | Stops and restarts both schedulers (called after settings changes) |
| `setTimezone(timezone)` | Updates preferred timezone |
| `updateLastWakeTime()` | Called by sleep/wake monitor |

### Event Categories in Display

Events are partitioned by `isAllDay()` first, then sorted by `minutesToStart` and grouped:

1. **ALL DAY EVENTS** — `isAllDay()` is true. Always shown at the top in their own section, regardless of the *Ignore All Day Events* setting. When the setting is enabled, each entry is labelled `(Non-Alertable)`. All-day events are **excluded** from all time-based sections below because their start times are unreliable (Graph API all-day events use non-parseable timezone strings).
2. **CURRENTLY IN PROGRESS** — `isInProgress()` is true (scheduled events only)
3. **NEXT MEETINGS** — starts within current hour (scheduled events only)
4. **TODAY'S MEETINGS** — starts today (scheduled events only)
5. **TOMORROW'S MEETINGS** — starts tomorrow (scheduled events only)
6. **LATER MEETINGS** — everything else (scheduled events only)

### Refresh Flow

```
refreshCalendarEvents()  [daemon thread]
  ├─ statusLabel → "Refreshing..."
  ├─ refreshButton.setEnabled(false)
  ├─ outlookClient.getUpcomingEventsUsingCalendarView()
  ├─ updateIcons(tokenInvalid)
  ├─ updateEventsDisplay(events)     [EDT]
  ├─ lastFetchedEvents = events
  ├─ lastCalendarRefresh = now
  └─ title → "OutlookAlerter - N meetings today"
```

### Staleness Check

`checkAlertsFromCache()` triggers a full refresh if `lastCalendarRefresh` is > 4 hours old.

---

## System Tray

**Setup:** `setupSystemTray()`  
**Popup field:** `trayPopupMenu` (instance field, rebuilt on every event update)

### Tray Menu Structure

The menu is fully rebuilt each time events are refreshed (every fetch and every 60 s cache check).

```
Show Outlook Alerter
Refresh Calendar
─── separator ───                             (only present when ≥1 meeting qualifies)
Meeting A (now)                               clickable — opens join URL via MeetingLauncher
Meeting B (in 7m)                             clickable — opens join URL via MeetingLauncher
Meeting C (now) @ Conference Room 4B          clickable — has URL join link; location shown
Meeting D (now) @ Boardroom (No Link)         disabled — no join URL; physical location shown
─── separator ───
Settings
─── separator ───
Exit
```

**Meeting items appear when:** `!hasEnded()` AND `!isAllDay()` AND (`isInProgress()` OR `getMinutesToStart() <= 10`)

**All-day events are always excluded from the tray meeting list.** Their start times are unreliable and they do not have a meaningful "starts in X minutes" time. The *Ignore All Day Events* setting does not affect this — all-day events are unconditionally excluded from the tray.

**"Next Meeting at" label:** Shown in place of the meeting list when no scheduled meetings qualify. All-day events are excluded from this calculation. Produced by `getNextMeetingTimeLabel()`.

**Join URL lookup priority (`getEffectiveJoinUrl`):**
1. `onlineMeeting.joinUrl` from Graph API
2. `location` field, if it starts with `http` — **only the leading URL token is used** (stops at the first `;` or whitespace); trailing room names in the same field are ignored here and shown via the label instead
3. First Zoom/Teams `href` link extracted from full body HTML
4. First bare URL found in `bodyPreview` plain text

**Sorting:** by `startTime` ascending, then subject alphabetically for ties

**Label format:** `Subject (now)` or `Subject (in Xm)` — subject truncated to 35 chars with `…`. If the event has a `location` that contains physical room tokens (non-URL segments), they are appended as `@ <rooms>`. When `resourceAttendees` data is available, **only accepted rooms** are shown; if no attendee data exists all rooms are shown. Duplicate room names are suppressed.

**No-link items:** label appended with ` (No Link)`, `setEnabled(false)`

### Tray Icon

- **Normal:** Blue rounded rectangle with white "O" + red siren
- **Invalid token:** Red base + blue siren (inverted colors)
- **Double-click:** Shows main window
- **Size:** 16×16 (tray), 32×32 (window icon)
- **Generated by:** `IconManager.getIconImage(isTokenInvalid)`

---

## SettingsDialog

**Location:** `com.unhuman.outlookalerter.ui.SettingsDialog`  
**Extends:** `JDialog` (modal)

### Settings Form

| Setting | Control | Range | Config Key |
|---|---|---|---|
| Preferred Timezone | `JTextField` | Valid timezone ID | `preferredTimezone` |
| Resync Interval (min) | `JSpinner` | 5–1440 | `resyncIntervalMinutes` |
| Ignore All Day Events | `JCheckBox` | boolean | `ignoreAllDayEvents` |
| *(separator)* | — | — | — |
| Alert Minutes Before | `JSpinner` | 1–60 | `alertMinutes` |
| Alert Flash Duration (sec) | `JSpinner` | 1–30 | `flashDurationSeconds` |
| Alert Flash Color | `JButton` (swatch) | Color chooser | `flashColor` |
| Alert Flash Text Color | `JButton` (swatch) | Color chooser | `flashTextColor` |
| Alert Flash Opacity (%) | `JSpinner` | 10–100 (step 10) | `flashOpacity` |
| Alert Banner Color | `JButton` (swatch) | Color chooser | `alertBannerColor` |
| Alert Beep Count | `JSpinner` | 0–20 | `alertBeepCount` |
| Alert Beep After Flash | `JCheckBox` | boolean | `alertBeepAfterFlash` |
| Alert Sound File (macOS) | `JCheckBox` + `JTextField` + Preview + Browse button | Checkbox enables/disables sound; file path string | `alertSoundEnabled`, `alertSoundPath` |
| *(separator)* | — | — | — |
| Sign-in URL | `JTextField` | URL | `signInUrl` |
| Client ID (Azure AD App) | `JTextField` | UUID string | `clientId` |
| Tenant ID | `JTextField` | UUID / `common` | `tenantId` |
| Test OAuth Sign-in | `JButton` | — | (action) |
| Ignore SSL Cert | `JCheckBox` | boolean | `defaultIgnoreCertValidation` |
| Okta SSO Email | `JTextField` | Email address | `userEmail` |

### Save Flow

```
Save button →
  ├─ Validate timezone (via ZoneId.of())
  ├─ configManager.update*() for each setting
  ├─ outlookClient.updateCertificateValidation()
  ├─ parent.restartSchedulers()
  └─ dispose()
```

---

## JoinMeetingDialog

**Location:** `com.unhuman.outlookalerter.ui.JoinMeetingDialog`  
**Extends:** `JDialog` (modeless, `MODELESS`)  
**Trigger:** Shown by `OutlookAlerterUI.showJoinMeetingDialogOnAllScreens()` **immediately** when
a meeting alert fires — one dialog per connected screen. No user action on the flash is required.

### Multi-Screen Behavior

- One `JoinMeetingDialog` is created per `GraphicsDevice` and displayed simultaneously on all screens.
- All dialogs in a session share a coordinated-close `Runnable` (`dismissAll`): interacting with
  **any** one dialog (join, cancel, Escape, or auto-dismiss timer) closes **all** dialogs in the
  group and calls `screenFlasher.forceCleanup()` to stop the flash.
- When a new alert fires while dialogs are already open, the previous session is closed first and a
  fresh set is opened for the new event list.

### Dialog Layout

```
┌────────────────────────────────────────┐
│  Join Meeting?  (or "Join a Meeting")  │
│                                        │
│  [Team Standup (in 1m)]                │  ← enabled (has join URL)
│  [Design Review (now)]                 │  ← enabled
│  [Budget Review (in 3m) (No Link)]     │  ← inert (no URL found)
│                                        │
│  [Dismiss (Ns)]  (or [Dismiss] if timeout=0) │
└────────────────────────────────────────┘
```

- **Events with a join URL:** enabled `JButton`; clicking opens the URL via
  `MeetingLauncher.open(url)` then calls `closeAll()` to close all group dialogs + stop flash
- **Events without a join URL:** inert `JButton` (italic, no action; never `setEnabled(false)` so it stays legible) with `" (No Link)"` suffix
- **`MeetingLauncher` (util):** shared by the join dialog and the tray menu. Zoom links
  (`https://[sub.]zoom.us/{j|s|w}/<id>[?pwd=…]`, also `zoomgov.com`) are rewritten to
  `zoommtg://<host>/{join|start}?action=…&confno=<id>&<original query>` so the OS hands them straight to
  the Zoom client and no browser tab is left behind. On macOS, non-web URIs are opened with
  `/usr/bin/open <uri>` because `Desktop.browse` gives every URI to the default browser regardless of
  scheme (a `zoommtg://` link would land in a browser tab with a launch prompt); a non-zero exit from
  `open` counts as a failed native launch. Zoom personal links (`/my/<name>`) have no meeting
  number, so the launcher requests the link without following redirects (3 s timeout, background thread),
  reads Zoom's `Location: …/j/<id>` redirect, drops `_x_zm_*` tracking parameters, keeps any `pwd` from
  the original link, and converts that. If a launch throws (e.g. Zoom not installed), the personal-link
  lookup fails, or the link is not convertible (Teams), the original URL is opened with
  `Desktop.getDesktop().browse(URI)`.
- Events are sorted by start time (earliest first)
- Button label format: `"Subject (in Nm)"` or `"Subject (now)"` for current/past meetings
- Escape key and Dismiss button call `closeAll()` (all group dialogs close + flash stops)
- URL resolution delegates to `OutlookAlerterUI.getEffectiveJoinUrl()` (same four-tier logic used by the tray menu)
- **All-day events are excluded from the dialog when "Ignore All Day Events" is enabled** — if filtering removes all events the dialog is suppressed entirely

### Auto-Dismiss Timeout

Controlled by `ConfigManager.getJoinDialogTimeoutSeconds()` (default `15`).
Users can change this in Settings → **Join Dialog Timeout (seconds, 0=indefinite)**.
When `0`: countdown timer is not started; progress bar is hidden; Dismiss button shows plain "Dismiss".

### Factory Methods

```java
// Show a single dialog on one screen (non-blocking since MODELESS).
JoinMeetingDialog.show(Window parent, List<CalendarEvent> events,
                       Function<CalendarEvent, String> urlResolver)

// Show one dialog per screen; returns a Runnable that closes the whole group.
Runnable dismissAll = JoinMeetingDialog.showOnAllScreens(
    Window parent, List<CalendarEvent> events,
    Function<CalendarEvent, String> urlResolver,
    Runnable onDismiss);
```

The `urlResolver` parameter is injected to keep the dialog testable in headless environments.

### Visibility (macOS)

The dialog title is `MacWindowElevator.DIALOG_WINDOW_TITLE`, which lets `MacWindowElevator` find its
NSWindow. After showing, `showOnAllScreens()` elevates the dialogs natively (status window level,
all Spaces, over full-screen apps), re-asserts that every `REASSERT_INTERVAL_MS` (2 s) while any
dialog is open, and logs `[AlertVisibility]` checks at 750 ms and 10 s. See ALERT_SYSTEM.md.

### Session Logging

Each `showOnAllScreens()` call is a session with id `J<n>`. Sibling dialogs share a close-reason
recorder (first reason wins), and exactly one line is logged when the session ends:

```
JoinMeetingDialog[J3]: DISMISSED by Dismiss button via keyboard (Enter) after 0.4s — events: 'Standup' @ 11:00 AM
```

`describeInput(AWTEvent)` uses `EventQueue.getCurrentEvent()` to distinguish mouse from keyboard
triggers. The `Runnable` returned by `showOnAllScreens()` records `replaced by a newer alert` before
closing silently.

---

## SimpleTokenDialog

**Location:** `com.unhuman.outlookalerter.ui.SimpleTokenDialog`  
**Pattern:** Singleton (`getInstance(signInUrl)`)  
**Extends:** Uses internal `JDialog`

### Dialog Layout

```
┌─────────────────────────────────────────────┐
│  Token Entry Required                       │
│                                             │
│  <HTML instructions for getting token>      │
│                                             │
│  Access Token: [________________________]   │
│  ☐ Ignore SSL Certificate Validation        │
│                                             │
│  [Open Graph Explorer] [Open Sign-in Page]  │
│  [Submit] [Cancel]                          │
└─────────────────────────────────────────────┘
```

- **Size:** 550×400, always on top, modal
- **Shown via:** `invokeAndWait(createUI())` (EDT-safe)
- **Token validation:** Non-empty, strips "Bearer " prefix; manual entry requires JWT 3-part format, MSAL-acquired tokens (compact/opaque) are accepted without format check

### Token Retrieval Flow

```
Caller                     SimpleTokenDialog
  │                              │
  ├─ getInstance(url) ──────────▶│
  ├─ show() ────────────────────▶│ (blocks on EDT, shows UI)
  ├─ getTokens() ───────────────▶│ (blocks on CountDownLatch, 5 min timeout)
  │                              ├─ user enters token
  │                              ├─ submitToken() validates
  │                              ├─ latch.countDown()
  │◀──── tokens map ─────────────┤
```

**Returns:** `{accessToken: "...", ignoreCertValidation: "true"/"false"}` or `null` on cancel/timeout.

### Auto-dismiss on Background Authentication

If a background silent re-authentication succeeds while the dialog is already visible (e.g. the periodic token-validation timer in `checkForEventAlerts()` or a post-wake silent refresh call refreshes the token without user interaction), the dialog is automatically dismissed without requiring any input:

1. `OutlookAlerterUI.dismissTokenDialogIfActive()` is called after any successful silent refresh.
2. `SimpleTokenDialog.dismissWithBackgroundSuccess()` releases the latch, sets a sentinel entry `{backgroundAuthSuccess: "true"}` in the tokens map, marks `isShowing = false`, and disposes the frame.
3. `getTokens()` returns the sentinel map (non-null, no `accessToken` key).
4. `OutlookClient.performDirectAuthentication()` detects `backgroundAuthSuccess = "true"` and returns `true` immediately, treating the token already stored in `ConfigManager` as authoritative.

**Constants:**
- `SimpleTokenDialog.BACKGROUND_AUTH_SUCCESS_KEY = "backgroundAuthSuccess"` — sentinel key placed in the returned map when auto-dismissed.

---

## LogViewer

**Location:** `com.unhuman.outlookalerter.ui.LogViewer`  
**Extends:** `JFrame`  
**Size:** 900×600

### Layout

```
┌─────────────────────────────────────────────────┐
│  Filters: ☑DATA_FETCH ☑MEETING_INFO            │
│           ☑ALERT_PROCESSING ☑GENERAL [All][None]│
├─────────────────────────────────────────────────┤
│  [Monospaced log output with auto-scroll]       │
│  ...                                            │
│  ...                                            │
├─────────────────────────────────────────────────┤
│  [Clear Logs] [Refresh] [Save Logs]             │
└─────────────────────────────────────────────────┘
```

- **Auto-scroll:** `DefaultCaret.ALWAYS_UPDATE`
- **Save:** `JFileChooser`, timestamped filename
- **Connection:** Links to `LogManager.getInstance().setLogTextArea()`
- **On close:** Detaches from `LogManager`

### Log Categories

| Category | Content |
|---|---|
| `DATA_FETCH` | API calls, responses, parsing |
| `MEETING_INFO` | Event details, times, status |
| `ALERT_PROCESSING` | Alert decisions, component execution |
| `GENERAL` | Startup, config, misc |

---

## IconManager

**Location:** `com.unhuman.outlookalerter.ui.IconManager`  
**Pattern:** Static utility with 4-variant cache

### Icon Design

```
  Valid Token          Invalid Token
  ┌─────────┐          ┌─────────┐
  │ 🔴 siren│          │ 🔵 siren│
  │┌───────┐│          │┌───────┐│
  ││ 🔵    ││          ││ 🔴    ││
  ││  "O"  ││          ││  "O"  ││
  │└───────┘│          │└───────┘│
  └─────────┘          └─────────┘
```

- **Blue:** `Color(0, 114, 198)` (Outlook blue)
- **Red:** `Color(220, 0, 0)` (alert red)
- **Sizes:** 16×16 (tray), 32×32 (window)
- **Rendering:** Anti-aliased, scaled from 16px base

---

## OutlookAlerterConsole

**Location:** `com.unhuman.outlookalerter.ui.OutlookAlerterConsole`

Headless mode that prints events to stdout and fires screen flash only (no beep, no banner, no tray).

- **Polling:** Every 1 minute
- **Display:** Console text with dedicated all-day section (`-- ALL DAY EVENTS --`) at top, followed by in-progress/upcoming/later categories for scheduled events only
- **Alerts:** `screenFlasher.flashMultiple(events)` only
- **Exit:** Enter key (non-daemon) or signal (daemon)

---

## Component Interaction Map

```
                    ┌──────────────┐
                    │ OutlookAlerter│ (entry point)
                    │  main()      │
                    └──────┬───────┘
                           │
              ┌────────────┼────────────┐
              ▼                         ▼
    ┌─────────────────┐      ┌───────────────────┐
    │ OutlookAlerterUI│◀────▶│  OutlookClient    │
    │                 │      │                    │
    │ • performFullAlert()   │ • authenticate()   │
    │ • promptForTokens()    │ • getUpcoming...() │
    │ • restartSchedulers()  │ • getTokensFromUser()→UI
    └────┬──┬──┬──┬───┘      └────────┬───────────┘
         │  │  │  │                    │
    ┌────┘  │  │  └──────┐        ┌───┘
    ▼       │  │         ▼        ▼
┌────────┐  │  │  ┌──────────┐ ┌──────────────┐
│Settings│  │  │  │LogViewer │ │SimpleToken   │
│Dialog  │  │  │  │          │ │Dialog        │
└────────┘  │  │  └──────────┘ └──────────────┘
            │  │
    ┌───────┘  └──────────┐
    ▼                     ▼
┌──────────────┐  ┌───────────┐
│MacScreen     │  │IconManager│
│Flasher       │  │           │
│              │  └───────────┘
│• overlayWindows (shared with banner)
│• onFlashReady   (callback from UI)
└──────────────┘

All components share: ConfigManager (singleton), LogManager (singleton)
```
