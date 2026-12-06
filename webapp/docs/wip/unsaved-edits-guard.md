# Unsaved edits guard: v1 as built, and the follow-ups

Branch `feat/unsaved-edits-guard`. Lipas now asks before the user leaves an
open edit in the map's forms (an existing sports site, a new site, an existing
or new LOI) and loses it.

## v1: what it does

| User action while editing | What happens |
|---|---|
| Menu link, a link in the page, any `::navigate` from code | Our dialog, before the URL changes |
| Browser Back / Forward | The URL is put back, then our dialog |
| Log out, exit impersonation (both reset app-db) | Our dialog |
| Reload, close the tab, type an address, external link | The browser's own "Leave site?" prompt (its text can't be set) |
| Save | Nothing asked (the save flow's own navigation is allowed) |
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
  cache.
- `lipas.ui.routes`: `navigate!` (asks before the push), `on-navigate`
  (Back/Forward: pushes the shown URL back, asks, then pushes the target),
  reitit's `:ignore-anchor-click?` (internal `<a href>`s). Only a change of
  *path* asks; another query string or fragment on the same page doesn't.
- `navbar/logout!` and the impersonation banner: `leave-edits!` with
  `:discard? false`, because the session change resets app-db anyway.
- `dialogs/confirmation-dialog`: new `:dismissible?` (Esc/outside click =
  cancel, cancel button focused); `::confirm-with` takes `:cancel-label`.

### Verified end to end (Playwright, local, 2026-12-06)

All passed: menu link (keep / Esc / leave), focus on Keep editing, browser Back
twice then leave (and Back afterwards doesn't ask), internal `<a>` click, reload
and external link → native prompt (dismiss keeps the edit), the forms' Discard
unchanged, reload after Discard doesn't prompt, Save doesn't ask (revision
written), new site without type doesn't ask / with type asks, new LOI the same,
existing LOI edit, logout (keep keeps the session, leave logs out),
impersonation exit (keep / leave → /admin), sv and en texts. The harness is in
`.claude/skills/lipas-e2e/scenarios/unsaved-edits-guard.md`.

Known v1 limits: the shown URL is restored by pushing it again, not by
travelling back. A blocked Back therefore leaves history as it was, but a
blocked Forward adds one entry. Leaving after a blocked Back pushes the target
as a new entry rather than going back, so a further Back returns to the (now
unedited) site.

## Follow-ups (proposed order)

### 1. LOI Discard keeps the discarded values (existing bug, quick)

Verified: edit a LOI, change a field, Discard (confirm), press Edit again: the
form shows the discarded value (`[:loi :editing]` is never reset;
`loi.events/start-editing` doesn't copy `:selected-loi`). Re-showing the LOI
(`select-loi`) resets it, which is why the guard's leave paths are fine.

Fix: in `loi.events/::discard-edits-confirmed` also
`(assoc-in [:loi :editing] (get-in db [:loi :selected-loi]))` (or have
`::start-editing` copy it). One event and a browser check.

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
- LOI: compare `[:loi :editing]` with `[:loi :selected-loi]` (after follow-up 1).
- New site / LOI: keep "type chosen" as the threshold.
- Then the dialog may state the fact: reword `:confirm/leave-unsaved-message`
  to "Sinulla on tallentamattomia muutoksia. Jos poistut nyt, ne menetetään."
  (and sv/en).
- Test with generated edits (change then revert a field → not dirty;
  geometry vertex move → dirty), as a JVM test if the comparison lives in a
  cljc ns, plus a browser run.

### 3. Don't lose the edit when the session dies

Two forced logouts wipe app-db with no question:

- `interceptors/check-token`: an expired token on Save dispatches `::logout`
  (and clears the event queue). Rare thanks to the 15-minute
  `refresh-login`, but it happens after sleep/hibernate longer than the token
  lifetime.
- Session expiry (`login/events.cljs`, `tokens_valid_from` → logout).

Proposal: on these paths keep app-db, open a "Your session has expired: log in
again to save" dialog with the login form, and after a successful login retry
the save. Fallback if that's too big: stash the unsaved edits to localStorage
before the reset and offer to restore them after login (see 4). Decide which
with the PM.

### 4. Draft recovery from localStorage (larger, optional)

Covers crashes, closed tabs that got past the prompt, and follow-up 3's
fallback. Store `{lipas-id, base revision (:latest event-date), edit}` on
change (throttled); on opening the site, offer "Restore unsaved changes from
<time>?". If the site has a newer revision than the draft's base, say so and
let the user choose; never merge silently. Clear the draft on Save/Discard.
Needs care with GDPR-ish data in shared browsers (drafts are per-user: key by
user id, clear on logout).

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

### 6. Smaller polish

- The assistant's own guard (`assistant/events.cljs` `::run-action`) shows a
  hard-coded Finnish notification "Sulje ensin muokkaustila…". Route its
  navigations through `leave-edits!` instead (ask, then act), and the text
  disappears.
- Optional: use our dialog for external links too (today: the browser's
  prompt). Must discard before `set! location` or the browser asks a second
  time.
- Optional: travel back on a confirmed Back instead of pushing the target
  (keep an index in `history.state` to know the direction).
