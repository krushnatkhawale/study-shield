# StudyShield TV — Screen Flows / Wireframes

Source of truth: `tv/src/main/java/com/kaushalya/interrupter/MainActivity.kt` (single-activity, `AnimatedContent` keyed by `commandType` state) plus `TvServerService.kt`, `LockPersistenceManager.kt`, `BootReceiver.kt`. Update this doc whenever screens/states change.

## 1. How the TV receives commands

The TV has **no local navigation** — every screen is a remote-driven state:

1. `TvServerService` runs a LAN socket server; the mobile app sends commands to it.
2. Commands also arrive as Activity intents (`handleIntent`, MainActivity.kt:231): `COMMAND_TYPE`, `MESSAGE`, `DURATION`, `CONTENT_NAME`, `CATEGORY`, `MOBILE_IP`, `RESULT_CALLBACK_PORT`, `QUESTIONS_JSON`.
3. `LockPersistenceManager` re-applies an active lock after reboot; `BootReceiver` restarts the service at boot.
4. The idle screen displays device name + IP so the phone can connect.

## 2. State Map

```
                       ┌────────────┐
        app start ────►│    IDLE    │◄─ onExit / UNLOCK / timeout (moveTaskToBack)
                       │ (Ready)    │
                       └─────┬──────┘
                             │ command from mobile
      ┌──────────┬───────────┼────────────┬─────────────┐
      ▼          ▼           ▼            ▼             ▼
   BLOCK       TIMER    STUDY_SESSION    MCQ          FITB
 (lock msg) (countdown) (study pack)  (quiz Q&A)  (fill-in-blank)
                                              │
                                              ▼
                                       QUIZ RESULTS ─[Exit]──► IDLE
```

`UNLOCK` is not a screen — it clears any active state back to Idle.

## 3. States

### 3.1 Idle (`commandType == null`)
```
┌──────────────────────────────────────────────┐
│                                    ⏱ 15s ring│
│         {device name}                        │
│      Interrupter Ready! 🚀                   │
│   Connect using IP: 192.168.x.x              │
└──────────────────────────────────────────────┘
```
15-second countdown then `moveTaskToBack`. Any incoming command fades into its state.

### 3.2 BLOCK — lock screen
```
┌──────────────────────────────────────────────┐
│  (red gradient)                              │
│        Time for a break! ✋                  │
│     {custom message from mobile}             │
└──────────────────────────────────────────────┘
```

### 3.3 TIMER — timed break countdown
```
┌──────────────────────────────────────────────┐
│  See you soon! ⏳                            │
│        {countdown: DURATION}                 │
└──────────────────────────────────────────────┘
```
Returns to Idle when the timer elapses.

### 3.4 STUDY_SESSION — study content display
Full-screen study session for the pack started from mobile Select Content (`CONTENT_NAME` / `CATEGORY` shown). Ends via UNLOCK or session end → Idle.

### 3.5 MCQ — multiple-choice quiz
Renders questions from `QUESTIONS_JSON` full-screen; user answers with remote/D-pad. After all questions → Quiz Results.

### 3.6 FITB — fill in the blank quiz
Same pipeline as MCQ but text-entry answers → Quiz Results.

### 3.7 QUIZ RESULTS (`QuizResultsScreen`, MainActivity.kt:1093)
- Parent-chosen greeting language (from mobile per-kid config → `GREETING_LANGUAGE`) drives both the
  on-screen message and TTS speech; falls back to English.
- Spoken greeting + result sent to mobile (`mobileIp:RESULT_CALLBACK_PORT`) immediately.
- The result (`QuizResultMessage`) carries `kidName` and, since FEAT-1798759301001, an optional `missedQuestions` list with only the questions the child got wrong (question number, question text, the child's answer, the correct answer; at most 20 entries, shortened text, at most 32 KiB). A perfect score sends an empty list. The TV keeps this list in memory only and never shows, speaks, logs, or stores it; the completion screen is unchanged.
- FEAT-1798759301002: if the result cannot be delivered (the phone is not listening, or the quiz was replayed after a TV restart with no callback), the TV keeps the exact result line, including `kidName` and `missedQuestions`, in its `held_results` storage. It holds at most 3 results, dropping the oldest when a 4th is held, and drops a result older than 30 days; a result exactly 30 days old is kept. The limits are checked only when a result is held or a phone connects. The TV sends held results, oldest first, only when a phone connects and sends a command with `heldResultPort`, and only to that command's `mobileIp:heldResultPort`. They are cleared only after all were written; otherwise they stay for the next connection. The TV never retries on its own and has no timer or scheduled work. The completion screen, speech, and 4-second auto-close are unchanged.
- Code-drawn animated mascot (`LiveMascot`): blinking/tracking eyes, waving hand, gentle bounce.
- **No buttons** — auto-closes to IDLE after 4 seconds.

```
┌──────────────────────────────────────────────┐
│            [ animated mascot ]               │
│  "Well done, Rohan! 🏆"  (localized + TTS)   │
│             7 / 10 correct                   │
│                 70%                          │
│           Quiz by {kidName}                  │
│  result sent to mobile → auto-close in 4s    │
└──────────────────────────────────────────────┘
```

### 3.8 TTS_CAP_CHECK (no UI)
Command-only probe: the mobile app asks the TV which languages its TTS engine can speak, so the
parent can be warned (and fall back to English) when their chosen greeting language is unsupported.

- Reply is a `TtsCapabilitiesMessage` (list of locale tags) sent back to `mobileIp:RESULT_CALLBACK_PORT`
  via the same JSON-line channel as quiz results — **not** persisted, **not** shown on the TV.
- Locale list comes from the cached `TtsCapabilities` snapshot (refreshed on TTS init); if the TV
  app hasn't initialised TTS yet, `TvServerService` spins a throwaway engine to enumerate voices.

### 3.9 UNLOCK (no screen)
Command-only transition: clears the active lock/quiz and returns to Idle immediately.

## 4. Edge Summary

```
IDLE ─[BLOCK cmd]──► BLOCK ─[UNLOCK]──► IDLE
IDLE ─[TIMER cmd]──► TIMER ─[timeout]──► IDLE
IDLE ─[STUDY_SESSION cmd]──► Study Session ─[UNLOCK/end]──► IDLE
IDLE ─[MCQ/FITB cmd]──► Quiz ─[all answered]──► Results ─[Exit]──► IDLE
TTS_CAP_CHECK ─► reply TtsCapabilitiesMessage to mobileCallback ─► (no state change)
any active state ─[UNLOCK cmd]──► IDLE
reboot with active lock ─► LockPersistenceManager re-applies previous state
```

## 5. Jargon-free copy (SS-EXP-05, 2026-09-10)

- Launcher label is **StudyShield** (was "Interrupter") — `tv/.../res/values/strings.xml` `app_name`.
- NSD registration uses the `Interrupter-<device>` `serviceName` (the form that was field-proven to
  list in the phone scan); the protocol `serviceType` stays `_interrupter._tcp`. The phone UI shows
  the raw instance name, so a TV registers as e.g. `Interrupter-Living Room TV`.
- Idle screen shows the device name + "Interrupter Ready! 🚀" + "Connect using IP: \<ip>" — the
  manual-IP connect flow (SS-EXP-02 pairing-code UX was reverted 2026-09-11). No
  Interrupter/Activate/EMERGENCY wording remains in parent/kid-facing copy.
