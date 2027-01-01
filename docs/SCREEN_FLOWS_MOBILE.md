# StudyShield Mobile — Screen Flows / Wireframes

Source of truth: `mobile/src/main/java/com/kaushalya/interrupter/` (`MainActivity.kt`, `ui/StudyScreens.kt`, `ui/auth/*`, `ui/*`). Update this doc whenever screens are added or removed — it is the reference for instructing screen changes.

## 1. Flow Map

```
Splash ──► Validating ──► Main App
   │            │
   │            └─(no stored session)──► Welcome
   │            (startup validation saying invalid, 401, or 403 keeps the stored session and opens Main App)
   ├─(first run)──► Feature Carousel ──► Welcome
   └─(returning)──────────────────────► Welcome

Welcome ──"Create Account"──► Sign Up ──┐
         ──"Sign In"───────► Sign In ────┤
         ──"Continue as Guest"───────────┤
                                         ▼
                             [Parent Selection overlay]
                                         │
                                         ▼
 Main App (drawer)
                                    (Guest mode only)
 Guest drawer ──"Create Account"──► Sign Up ──► (migrates guest data) ──► Home (signed in)
 Guest drawer ──"Log Out"──────────► Welcome
 ```

### Main App (drawer navigation)

```
                 ┌──────────── Drawer ────────────┐
                 │ Home · Library · Connected TVs │
                 │ Kids · Results · Quiz Setup*   │
                 │ Parents* · Settings · ProfData │
                 │ Sign Out*                      │
                 │ (Guest mode) Create Account ±  │
                 │             Log Out ∓          │
                 └────────────────────────────────┘
                 (* hidden in Guest mode)
                 (± shown only in Guest mode, replacing Sign Out)

 Library ─"START STUDY NOW"─┬─(no TV selected)─► Start Study ─"Next: Select Content"─► Select Content
                            └─(TV already selected)───────────────────────────────────► Select Content
```

## 2. Pre-Auth Screens

### 2.1 Splash
```
┌──────────────────────────┐
│                          │
│       StudyShield        │
│ Turn TV Ads into         │
│      Learning Time       │
│                          │
│      (2s auto-advance)   │
└──────────────────────────┘
```

### 2.2 Validating
Spinner only — stored session checked against API. Offline → toast + continue. A stored session is kept and Main App opens even when startup validation returns `valid: false`, 401, or 403 (2026-09-05 decision). Only a missing stored session goes to Welcome. Later, a 401/403 on another authenticated non-guest call, or an offline retry that gets `valid: false`, still returns to Welcome. After sign-in or parent selection, the home greeting and drawer show the saved parent name.

### 2.3 Feature Carousel
3 intro slides ("Answer questions right on the TV…"). Buttons: Next/Skip. Sets `hasSeenCarousel`.

### 2.4 Welcome
```
┌──────────────────────────┐
│         Welcome          │
│  [ Create Account ]      │
│  [    Sign In     ]      │
│  [Continue as Guest]     │
└──────────────────────────┘
```

### 2.5 Sign Up
Fields: Name, Email-or-Username, Password, Confirm Password. Actions: "Create Account", "Already have an account? Sign In", Back → Welcome.

### 2.6 Sign In
Fields: Email-or-Username, Password. Actions: "Sign In", Back → Welcome.

### 2.7 Parent Selection (overlay dialog)
Shown when auth responds `ParentSelectionRequired`. List of parent rows; "Add New Parent"; "Skip for now". Any choice proceeds into Main.

## 3. Main App Screens (NavHost routes)

| Route | Screen | File |
|---|---|---|
| home | Stats Dashboard | `StudyScreens.kt` |
| control | Library | `StudyScreens.kt` |
| connected_tvs | Connected TVs | `ui/TvManagementScreen.kt` |
| kids | Kids list | `ui/KidProfileScreen.kt` |
| kid_form | Add/Edit Kid | `ui/KidFormScreen.kt` |
| session_results | Results (+ detail) | `ui/SessionResultScreen.kt` |
| quiz_setup | Quiz Setup (non-guest) | `ui/quiz/QuizSetupScreen.kt` |
| parents | Parents (non-guest) | `ui/parents/ParentManagementScreen.kt` |
| settings | Settings | `StudyScreens.kt` |
| profdata | Debug data | `ui/ProfDataScreen.kt` |
| content | Select Content | `StudyScreens.kt` |
| quiz_review | Quiz Review | `ui/quiz/QuizReviewScreen.kt` |
| guest_signup | Guest → Create Account (guest mode only) | `StudyScreens.kt` + `ui/auth/SignUpScreen.kt` |

### 3.1 Home — Stats Dashboard
Kid filter chips; cards: Study Minutes / Sessions / Correct %; Recent Activity list; one-time Exp-upgrade prompt dialog.
When at least one kid exists **and** a TV has been used before (`lastTvIp` set), a prominent orange **"Start quiz"** CTA card sits at the top → Select Content.
When a result exists and a TV has been used before, a blue **"Play again for {name}"** card (SS-EXP-08) sits below it — one tap re-sends the last session's pack to the TV with shuffled options (`StudyViewModel.replayLastSession()`); if no TV is remembered it routes to Connected TVs instead of no-opping.

### 3.2 Library (Control)
```
┌──────────────────────────┐
│ 🎓 START STUDY NOW       │──► Select Content (always)
│ ─────────────────────    │
│ TV IP field              │
│ Discovered TVs list      │
│ Interruption Setup card  │
│  (mode, message, etc.)   │
│ [🚀 Start on TV]         │──► alert (sends command to TV)
│ [🔓 Unlock TV]           │──► alert (sends command to TV)
└──────────────────────────┘
```

### 3.3 Select Content (`content`)
Packs in a **tabbed view — one tab per kid**; each tab shows only that kid's packs (card subtitle = subject/category, never "Freemium …").
```
┌──────────────────────────┐
│ ← Select Content         │
│ [Aarav] [Riya]           │  ← kid tabs
│ ── Class: 4 ─────────    │
│  [Pack card] [Pack card] │
│   pack card shows attempt history:
│   "Attempted N times • last score X/Y (P%)"
│   each card has a 👁 review icon
│ [ START SESSION ]        │──► "Session Confirmed" dialog
│                          │    (STUDY_SESSION sent to TV)
└──────────────────────────┘
```

Each pack card has a **review (👁) icon** that opens `Quiz Review` (`quiz_review` route) — a listing of the quiz's questions, options, and highlighted correct answers. Reviewing does not record a result and leaves the `Select Content` screen selection untouched.

Each question in the review screen offers icon-only **feedback actions**: **up (👍) / down (👎) / report (🚩)** — no text label, just the glyphs.
- **Up ▲** → comment optional.
- **Down ▼** → category select (wrong answer / typo / offensive / other) + comment optional.
- **Report 🚩** → comment mandatory.
- A user's up/down is recorded **once per question**; tapping the same vote again clears it (`NONE`). Feedback is persisted backend-side via `PUT /api/v1/questions/{id}/feedback`, and the current state is loaded on screen open via `GET /api/v1/questions/{id}/feedback` (JWT auth, current account).

**Offline + sync behavior (all API calls):**
- Every network call has a **7-second timeout** (`OkHttpClient.callTimeout/connectTimeout/readTimeout/writeTimeout = 7s`), so the app stays responsive when the backend is slow or gone.
- With no backend the app keeps working as-is: pack content is cache/asset-first (`PackCache` + bundled quizzes), and mutations degrade gracefully.
- Feedback submits are **queued offline**: if the API can't be reached, the action is stored in Room (`pending_feedback`) and flushed automatically via `ConnectivityObserver` when connectivity returns (`FeedbackRepository.retrySyncFailed`). Quiz results and kid profiles follow the same pending-sync pattern.
- **Quiz results are never re-sent just by opening the app.** Results are only pushed to the server when (a) they were captured offline and are queued for sync, or (b) a quiz finishes on the TV and the mobile record is acknowledged. Rows pulled back from the backend on fetch are inserted locally **without** re-syncing (`QuizResultRepository.insertFromBackend`), and offline-mode rows are deleted locally once the server has acknowledged them — so attempt counts stay correct instead of climbing on every restart.
Empty states: no kid profiles / no packs for a grade (a kid tab with no packs shows an inline "No packs for <kid>" message).

Pack loading is **cache-first** (`data/PackCache.kt`): packs are stored per logged-in user + grade in app-private files; the backend is only fetched on the first download or cache miss, and cache hits are logged (`PackCache: Cache hit ... skipping backend fetch`). Attempt counts and last scores come from the local `quiz_results` Room table, matched by kid name + pack name.

### 3.4 Connected TVs
Opens on the **Current Network** tab and **auto-scans immediately** (`TvManagementViewModel.startDiscovery`) so the discovered-TV list reflects what is on the network without waiting for a manual tap. Scan Now button (spinner while scanning), discovered TV list, Remember toggle, plus previously-connected TVs for the current SSID below.

### 3.5 Kids & Kid Form
Kids: profile rows (name, grade); empty state "Click + to add your first child." Kid Form: add/edit fields, "Save Profile". Class is chosen via **age-labelled chips** (SS-EXP-06) — canonical backend labels with the typical age ("Junior KG · age 4"); birth year pre-selects the matching class; syllabus is only offered when editing an existing kid (new kids default to board `ALL`); name + class required to save.

### 3.6 Results
Session Results list → Result Details; Edit Kid entry. Result Details (FEAT-1798759301001) adds a plain-words missed-question section between the score summary and the sync status: **Questions to practise.** with "{child} missed N questions." and, for each missed question in quiz order, "Question {n}", the question, "{child}'s answer: …" and "Correct answer: …"; "Showing {stored} of {N} missed questions." when the stored list is shorter than the number missed; "Nothing was missed. {child} answered every question correctly." for a perfect score reported by an updated TV; or "Details of missed questions aren't available for this result." for older results, results from an older TV, results pulled from the backend, or unreadable stored details. The details are stored only on this phone (Room `quiz_results.missedQuestionsJson`, database version 16) and are never sent to the backend.

Held results (FEAT-1798759301002): every command the phone sends, and the TTS probe, carries `heldResultPort`, the port of a listener that stays open while the app runs. When the app comes to the foreground, and when the network returns while the app is open, the phone sends one `TTS_CAP_CHECK` with `mobileIp` and `heldResultPort` to the TV it last used, if one is known. The TV answers by delivering results it held, one JSON line each. Each is stored under its own `kidName`, with its missed questions, unless a stored result already has the same `completedAt`, child, content, score, and total; then it is skipped. A malformed line is skipped and later lines on the same connection are still stored. A recovered result appears in the Results list and Result Details like any other result. There is no new screen. Both the list (top card) and the detail view show a **"Play again for {name}"** button (SS-EXP-08): one tap re-sends the last session's pack to the TV with shuffled options; routes to Connected TVs if no TV is remembered.

### 3.7 Quiz Setup (non-guest)
Per-kid quiz configuration; prompts to add a kid first if none exist. Kid tabs pick the child. Each quiz card has a **Select** button that sends that quiz to the selected TV for the child on the selected tab, through the same send path as Content Selection (StudyViewModel.startStudySession), so the command carries that child's name as kidName. A successful send shows "Session Confirmed". If no TV is selected, or the TV cannot be reached, Quiz Setup shows an "Error" dialog and nothing is reported as sent.

### 3.8 Parents (non-guest)
Parent list; "Add Parent" dialog (Name required); Retry on failure.

### 3.9 Settings
TV connection selection + General settings (Parental PIN, Auto-Discovery).

### 3.10 ProfData (dev/debug)
Internal data inspection screen.

### 3.11 Guest-mode controls (in the drawer when in Guest mode)
In Guest mode the drawer replaces "Sign Out" with two actions:
- **Create Account** — navigates to the `guest_signup` route (reuses the standard Sign Up form, plus a notice that guest progress is saved to the new account, and a "Cancel" back label). Submitting calls `AuthViewModel.signUpFromGuest(...)` which:
  1. signs up with the backend (new account + JWT),
  2. calls `POST /api/migrate/guest-data {deviceId}` with the new JWT so the backend moves the guest account's quiz results/kids/attempts to the new account (same rows — no duplicates),
  3. re-owns the local Room data to the new account (`AccountDataGuard.reown`) so the account switch does not wipe it,
  4. switches the session to the new account and re-pushes anything that was never synced.
  The migration is best-effort: if the backend is unreachable the sign-up still completes (guest mode turns off, local data stays on-device) and the UI reflects that migration did not run.
- **Log Out** — ends the Guest session and returns to Welcome while keeping local progress on the device (`AuthViewModel.guestLogout()`); the carousel-seen flag is preserved.

## 4. Edge Summary

```
Library ─[START STUDY NOW]──► content (always)
content ─[START SESSION]──► session confirmed on TV (dialog, stays on screen)
content ─[review icon]──► quiz_review ─[back]──► content
kids/kid row ─[tap]──► kid_detail ─[Edit]──► kid_form ─[Save]──► back
kids/kid row ─[+]──► kid_form ─[Save]──► back
kid_detail ─[Delete]──► (confirm) ─► back to kids
results ─[tap]──► result detail ─[back]──► results
drawer item ─► target route (popUpTo home)
Sign Out ─► welcome
Guest drawer Log Out ─► welcome (keeps local data + carousel-seen flag)
Guest drawer Create Account ─► guest_signup ─► (backend moves guest data → re-own local Room → session switch) ─► Home
```

## 5. Quiz Learning Countermeasures

### Implemented (2026-09-03)
- **Fast-answer detection**: TV silently captures `fastAnswerCount` (answers under the threshold),
  sent with every quiz result, never shown to the kid.
- **Kid Detail page (new)** — krushnat UX (2026-09-03): the **Kids** list is now clean info-only
  cards (no per-row edit/delete buttons); tapping a kid opens a full-screen **Kid Detail** page
  (`KidDetailScreen.kt`) that contains:
  - Profile summary header with an Edit action (→ existing kid form).
  - **Performance section** (charts drawn with Compose Canvas, no new dependency): a bar chart of
    quiz % across attempts, a donut of score distribution (Great ≥80 / Good 50–79 / Needs practice
    <50), and a **fast-answer insight** comparing the configured threshold vs the latest attempt's
    fast-answer share.
  - **Quiz presentation** controls (moved here from Select Content).
  - **Delete profile** button (error-color) at the very end with a confirmation dialog.
- **Configurable threshold + Features 4/5**: the per-kid "Quiz presentation" card
  (`QuizPresentationConfigCard`, moved from Select Content to Kid Detail) with:
  - **Lock answers until read** (reveal/read-lock) — switch
  - **Read questions aloud (TTS)** — switch
  - **Fast-answer threshold** slider (0–5s, default 1.5s)
  Persisted per kid via `SessionManager.getKidQuizConfig/setKidQuizConfig` and pushed to the TV in
  the `InterruptionCommand` (`revealReadLock`, `autoDictation`, `fastAnswerThresholdMs`).
- **Feature 6 — kid performance insight**: the **Kids page** now shows on each kid card the latest
  quiz % and a ⚠ "N fast" flag when any recent result has `fastAnswerCount > 0` (via
  `QuizResultDao.getResultsByChild`).
- Results screen already flags "Fast answers: N" in the list + detail.

### Note — threshold-vs-actual chart data
The TV currently stores only a fast-answer **count**, not per-answer response times. So the
fast-answer insight on Kid Detail compares the configured threshold against the observed fast
*share*. A true "threshold vs actual time per answer" chart requires the TV to record and send
per-answer timestamps (not stored today) — flagged to krushnat.

### Backlog
Previously-deferred parent-config items (reveal/read-lock, TTS) are now implemented as above. See
`docs/PLANS/MOBILE_PARENT_CONFIG_BACKLOG.md` for the design rationale.

## 6. Plain-Words Performance (SS-EXP-04, 2026-09-10)

- **Kid Detail** now leads with a plain-words hero sentence for the latest quiz — "Rohan did well — 8
  out of 10" (bands: ≥80 "did well", 50–79 "did OK", <50 "needs practice"); phrases localized
  EN/HI/MR via a shared `bandStringRes()` helper.
- Charts (bar chart, score-distribution donut, fast-answer insight) are collapsed under a **See more**
  toggle; the donut's band labels now reuse the same plain-words phrases instead of "Great/Good".
- **Empty state** gained a "Start their first quiz" button → Content Selection (`onStartQuiz`).
- **Kids list** card shows the same plain-words summary ("Latest: 8 out of 10 — did well") plus the
  ⚠ fast flag, instead of only a %.
- **Session Results** list row reads "8 out of 10 — did well" (same band phrases) instead of "8/10
  correct".
- TV `QuizResultsScreen` stays praise-only; fast-answer counts never reach the kid UI.
- Band strategy unchanged (≥80 / 50–79 / <50); no new chart library, no percentiles.

## 7. Jargon-free copy (SS-EXP-05, 2026-09-10)

- Library Control card header → "⚙️ Set up a session"; **"🚀 Start on TV"** and **"🔓 Unlock TV"**
  (was ACTIVATE INTERRUPTER / EMERGENCY UNLOCK); mode "Fill In The Blank" → "Fill in the blanks".
  All four localized EN/HI/MR. Emergency unlock behaviour unchanged (one tap + confirm).
- Select Content pack card subtitle shows the plain subject/category (`pack.category`, fallback
  "Quiz") — no more "Freemium …" label. `QuizLoader` still strips a legacy "Freemium " prefix from
  existing content-pack names for display.
- TV-launcher `app_name` → "StudyShield"; NSD lists the `Interrupter-<device>` instance name under
  `_interrupter._tcp` (see SCREEN_FLOWS_TV.md §5).

## 8. Age-based class picker (SS-EXP-06, 2026-09-10)

- `KidFormScreen` class field is now a **chip grid** — "Nursery · age 3", "Junior KG · age 4",
  "Sr KG · age 5", "Class N · age N+5" (1…10) — using the exact backend class-grades values
  (`bandForClassName` normalises synonyms server-side). Field order: Name → Class → Gender →
  Birth year → Birthday → Mascot.
- Entering a **birth year pre-selects** the class whose typical age matches (same rule as backend
  `classNameForAge`). Birth year is optional for saving; only **name + class are required**.
- Syllabus/board is **omitted on first add** (editing an existing kid still shows it); the backend
  board `ALL` default already drives the bank.
- Default Kid 1 / Trial rename prompt already ships in the first-run stepper (SS-EXP-01: per-kid
  "Edit" + `kid_rename_tip`), so no `KidProfileRepository` change was needed.
