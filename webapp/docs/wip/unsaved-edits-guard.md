# Unsaved edits guard: as built, and the follow-ups

Branch `feat/unsaved-edits-guard`. Lipas now asks before the user leaves an
open edit in the map's forms (an existing sports site, a new site, an existing
or new LOI) and loses it. v1 plus follow-ups 1, 3 and 6 are built; 2, 4 and 5
remain (end of this file).

## What it does

| User action while editing | What happens |
|---|---|
| Menu link, a link in the page, any `::navigate` from code | Our dialog, before the URL changes |
| Browser Back / Forward | The browser travels back to the shown page, our dialog; leaving travels on (history unchanged) |
| An assistant action that leaves (not a map pan/zoom) | Our dialog; the action runs if the user leaves |
| An external page opened from code (`navigate!` "https://…") | Our dialog (not the browser's too) |
| Log out, exit impersonation (both reset app-db) | Our dialog |
| The session dies (expired token, 401) | A login dialog; the edits stay, a stopped Save carries on (see follow-up 3) |
| Reload, close the tab, type an address, an `<a>` to another site | The browser's own "Leave site?" prompt (its text can't be set) |
| Save, and a failed save returning to the site | Nothing asked (the save flow's own navigations) |
| Map pan/zoom, tabs inside the form | Nothing asked (no navigation) |

The dialog: **"Haluatko poistua tallentamatta?"** / "Jos poistut nyt,
mahdolliset tallentamattomat muutokset menetetään." with **Jatka
muokkaamista** (focused, also Esc and click-outside) and **Poistu
tallentamatta**. sv: "Vill du lämna utan att spara?" / "Om du lämnar nu går
eventuella osparade ändringar förlorade." / Fortsätt redigera / Lämna utan
att spara. en: "Leave without saving?" / "If you leave now, any unsaved
changes will be lost." / Keep editing / Leave without saving. The message
says "any" changes on purpose: v1 asks whenever a form is open, changed or
not, so it must not claim there are changes. When follow-up 2 lands, it can
say so plainly ("Sinulla on tallentamattomia muutoksia."). Keys `:confirm/leave-unsaved-title`, `-message`,
`:confirm/keep-editing`, `:confirm/leave-without-saving`.

"Leave without saving" runs the same discard events as the forms' own Discard
buttons (now split into an asking event and a `-confirmed` one that doesn't
ask) and then continues where the user was going.

### What counts as unsaved (`lipas.ui.unsaved/unsaved-edits`)

- An existing site: `[:sports-sites <id> :editing]` is set, i.e. from Edit until
  Save/Discard, **changed or not**. That matches the forms' own Discard, which
  asks either way. Not while a save is in flight: the map's save unselects
  the site (a navigation) before the save request, so `map.events/save-edits`
  now sets `[:sports-sites :save-in-progress?]` first.
- A new site: the add is open (`[:new-sports-site :adding?]`) **and a type has
  been chosen**. An empty add form has nothing to lose.
- An existing LOI: `[:loi :view-mode]` is `:editing`.
- A new LOI: the add is open, the LOI form is `:adding` and a LOI type is
  chosen. `:view-mode :adding` stays after the add ends, so `adding?` is the
  real "still open" signal (verified: after a LOI add is discarded the site
  `adding?` flag stays true, but nothing counts as unsaved).

### Where it hooks in

- `lipas.ui.unsaved`: the predicate, the dialog (`::ask-to-leave` over
  `::confirm-with`), `leave-edits!`, `*leaving?*` (a leave the user agreed to
  doesn't ask again), and the `beforeunload` listener. The listener exists only
  while there are unsaved edits (an app-db watch toggles it), because in
  Firefox any `beforeunload` listener keeps the page out of the back/forward
  cache. `release-page!` drops it for a leave already agreed to.
- `lipas.ui.routes`: `navigate!` (asks before the push), `on-navigate`
  (Back/Forward, see follow-up 6), reitit's `:ignore-anchor-click?`
  (internal `<a href>`s). Only a change of *path* asks; another query string
  or fragment on the same page doesn't, and neither does the page of the
  site whose edit is open (`edited-site-page?`: a failed save's
  `on-failure-default` returns there; v1 asked "leave?" at that point and
  left the user on the list with a hidden edit).
- `navbar/logout!` and the impersonation banner: `leave-edits!` with
  `:discard? false`, because the session change resets app-db anyway.
- `dialogs/confirmation-dialog`: new `:dismissible?` (Esc/outside click =
  cancel, cancel button focused); `::confirm-with` takes `:cancel-label`.
- `assistant.events/::run-action`, `login.events/::session-expired`,
  `interceptors/check-token`: follow-ups 3 and 6 below.

### Verified end to end (Playwright, local, 2026-12-06)

The harness `.claude/skills/lipas-e2e/scenarios/unsaved-edits-guard.{md,js}`:
143 checks pass, also with the tab's history at Chrome's 50-entry limit. v1:
menu link (keep / Esc / leave), focus on Keep editing, internal `<a>` click,
reload → native prompt (dismiss keeps the edit), the forms' Discard
unchanged, Save doesn't ask (revision written), new site / new LOI without a
type don't ask and with one do, existing LOI edit, logout, impersonation
exit, sv and en texts. Follow-ups: S2/S2b/S2c (Back and Forward travel, the
fallback), S13 (LOI Discard), S14 (assistant), S15 (external page), S16a–e
(session death), S17 (a failed save), S18–S21 (the review's fixes). The password path of the login dialog
was run by hand (wrong password → error; right one → the stopped save wrote
its revision).

## Follow-ups built (2026-12-06)

### 1. LOI Discard kept the discarded values (fixed)

`loi.events/::start-editing` now starts the edit from `[:loi :selected-loi]`,
as it already did for the geometry. Before, Edit after Discard showed the
discarded values.

### 3. The session dying doesn't lose the edits

Paths that ended a session, all of them resetting app-db: `check-token` (an
expired token on Save or the name check: dispatched `::logout`),
`::refresh-login` finding the token expired (`::logout`), and any 401 (the
global `::session-expiry` interceptor → `::session-expired`). Now all go to
`login.events/::session-expired`, which:

- with unsaved edits (and not impersonating) opens a login dialog
  (`login.views/relogin-dialog`, `[:session-relogin]` in app-db) and keeps
  app-db. `check-token` passes the event it stopped; those are made again
  after the login, so a Save carries on. A stopped save hasn't started, so
  `[:sports-sites :save-in-progress?]` is reset (the map's save sets it before
  its request; otherwise the predicate would hide the edit).
- The dialog: the account's email (read-only, for password managers), the
  password, "send a login link" (the existing magic link), *Kirjaudu ulos
  tallentamatta* and *Kirjaudu*. Not dismissible. The login is
  `POST /actions/login` with the session's email; a wrong password shows the
  login form's own error. A login in another tab (the magic link, or the
  login page) resumes too: a `storage` listener, only while the dialog is up,
  takes a login of the same user id with a live token from local storage.
- without edits: as before (logout, or back to the admin when
  impersonating), and the "Istuntosi on päättynyt" notification. New for the
  check-token and refresh paths, which logged out silently.
- Impersonation keeps the old behaviour (returns to the admin's session,
  which resets app-db): an admin's test session, not a user's work.

Texts: `:login/session-expired-title`, `:login/relogin-message` ("…Mahdolliset
tallentamattomat muutoksesi säilyvät.", "any" as in the leave dialog),
`:login/relogin-other-tab`, `:login/logout-without-saving`. Also fixed the en
`:login/magic-link-ordered`, which said "Password".

### 6. Polish

- **Assistant**: `assistant.events/::run-action` no longer refuses with the
  hard-coded Finnish notification while a form is open. An action other than
  a map pan/zoom asks via `:lipas.ui.unsaved/ask-to-leave` and runs (and is
  marked executed) only if the user leaves. An empty add form (no type, so
  nothing to lose) is closed first so the map shows what the action shows.
- **External pages from code** (`navigate!` with "http…"): our dialog, then
  `unsaved/release-page!` drops the `beforeunload` listener so the browser
  doesn't ask again. `tel:`/`mailto:` don't leave the page and don't ask.
- **Back/Forward travel**: a blocked Back or Forward travels back to the
  shown page's entry (`navigation.traverseTo`), and leaving travels on to the
  target, so the history stays as it was. Entries are told apart by the
  Navigation API's keys (reitit leaves `history.state` nil). Not by index:
  right after a push at Chrome's 50-entry limit `currentEntry.index` still
  counts the entry the push drops, and the delta then pointed past the end.
  Without the Navigation API (older Firefox/Safari) it falls back to v1:
  push the shown URL back, push the target on leaving.

### Independent review (2026-12-06)

A `/code-review high` of the branch found, fixed:

- Two async results wrote into a site's edit after it had closed (Save or
  Discard first): a PTV service created from the site's PTV tab
  (`ptv.events/::create-ptv-service-success`) and the address found by
  reverse geocoding (`map.events/::populate-address-with-reverse-geocoding-results`).
  Each made a partial `:editing` nobody sees, which the guard then asked
  about. Old races that the guard made visible; both now write only into an
  open edit.
- `::session-expired` reset `save-in-progress?` for any stopped event; now
  only for a stopped save (`commit-rev`), not the name check.
- A failed login-link order in the login dialog said nothing; it shows the
  error now.
- An event stopped while app-db is logged out cleared the expired login
  from local storage before (check-token's logout); it does so again.

Left as they are: a renewed session can leave two 15-minute refresh timers
running (an extra refresh request; a logout and a new login in the same page
load do the same today), and an assistant action after "leave" dispatches
the add form's discard events twice (they are idempotent, and one of the
dispatches is needed when only a new LOI was unsaved).

## Remaining follow-ups

### 2. Ask only when something actually changed

The biggest remaining UX gain: entering edit mode and leaving without touching
anything should not ask (and the forms' own Discard could skip its question
too).

- Site: snapshot the edit at start (`map.events/::edit-site`), e.g.
  `[:sports-sites <id> :editing-base]`, and compare with what the form would
  save. Compare normalised: run both through `utils/make-saveable`, take the
  geometries from `[:map :mode :geoms]` (as `::editing-rev` does), and strip Z
  from both sides (`map-utils/strip-z` is applied on edit start).
  For a site with a `:ptv` map, `calc-derived-fields` merges the PTV default
  settings on the first field edit, so either take the snapshot *after*
  running it once, or leave `:ptv` out of the comparison when it only differs
  by those defaults.
- LOI: compare `[:loi :editing]` with `[:loi :selected-loi]` (now that
  follow-up 1 makes the edit start from it).
- New site / LOI: keep "type chosen" as the threshold.
- Then the dialogs may state the fact: reword `:confirm/leave-unsaved-message`
  to "Sinulla on tallentamattomia muutoksia. Jos poistut nyt, ne menetetään."
  (and sv/en), and `:login/relogin-message` likewise.
- Test with generated edits (change then revert a field → not dirty;
  geometry vertex move → dirty), as a JVM test if the comparison lives in a
  cljc ns, plus a browser run.

### 4. Draft recovery from localStorage (larger, optional)

Covers crashes and closed tabs that got past the prompt. Store
`{lipas-id, base revision (:latest event-date), edit}` on change (throttled);
on opening the site, offer "Restore unsaved changes from <time>?". If the
site has a newer revision than the draft's base, say so and let the user
choose; never merge silently. Clear the draft on Save/Discard. Needs care
with GDPR-ish data in shared browsers (drafts are per-user: key by user id,
clear on logout).

### 5. Other editable places

Plug into `unsaved-edits` (it returns a vector of `{:kind ...}`; add kinds and
their discard events):

- PTV audit forms already track dirtiness (`ptv.subs/site-audit-dirty?`,
  `service-audit-dirty?`).
- PTV service text edits (`ptv-data/unsaved-ptv-edits?`).
- Help content editor (`lipas.ui.help.manage`).
- Org admin forms, user profile, bulk operations: check which keep local
  state in r/atoms (those need a different hook, e.g. a registry the
  component sets while mounted).

### Smaller ideas noticed on the way

- Tabs share one login in local storage but nothing else follows it: a login
  or logout in one tab isn't seen by the others (outside the login dialog
  above). A general `storage` sync would be its own change.
- Navigating to the map list keeps a selected LOI selected, so the list (and
  its "+") stays hidden behind the LOI panel (existing behaviour).
