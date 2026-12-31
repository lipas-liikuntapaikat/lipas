# Scenario: leaving unsaved edits (navigation guard)

Verifies `lipas.ui.unsaved` + the router guard (`lipas.ui.routes`): Lipas asks
before an open edit (site, new site, LOI, new LOI) is left by navigation,
Back/Forward (travelling, history unchanged), an assistant action, an
external page, logout or exiting impersonation; the browser asks on reload
and tab close; a dying session opens a login dialog instead of wiping the
edit. Design and follow-ups: `docs/wip/unsaved-edits-guard.md`.

This is a DOM-level scenario (dialogs, Back button, reload), so it runs in a
fresh Playwright session, not through `cljs-eval`.

## Run

```bash
cd webapp
playwright-cli -s=unsaved open --config=.playwright/cli.config.json https://localhost/kirjaudu
# log in as admin without echoing the password: fill the refs from the snapshot
(source ../.env.sh; playwright-cli -s=unsaved fill <user-ref> admin; \
 playwright-cli -s=unsaved fill <password-ref> "$ADMIN_PASSWORD"; \
 playwright-cli -s=unsaved click <login-button-ref>)
# set SITE / LOI / IMPERSONATE at the top of the harness first
playwright-cli -s=unsaved run-code "$(sed '1,2d' .claude/skills/lipas-e2e/scenarios/unsaved-edits-guard.js)"
```

It prints one `PASS`/`FAIL` line per check (143 when all pass); `ERROR`
means a step threw. S5 and S16a save the site (a new revision each). The
order matters: S14 needs no LOI selected, the session scenarios (S16*) and
S12 (impersonation) need the admin session, and S9 logs out last. S16* fake
expired or forged tokens from a copy of the real login kept in
`sessionStorage` (`__valid`), and log back in from it.

The login dialog's password path needs the real password, which must not go
into the script. Run it between commands, refs from a snapshot:

```bash
# with an edit open, expire the stored token (setToken('expired') in the
# harness), press Save: the dialog "Istuntosi on päättynyt" opens
playwright-cli -s=unsaved snapshot       # refs of "Salasana" and "Kirjaudu"
(source ../.env.sh; playwright-cli -s=unsaved fill <password-ref> "$ADMIN_PASSWORD"; \
 playwright-cli -s=unsaved click <kirjaudu-ref>)
# the dialog closes and the stopped save writes its revision
```

The browser's own prompt (S4) can't run inside `run-code`, see below:

```bash
# with an edit open (Edit clicked):
playwright-cli -s=unsaved reload          # times out: the prompt is up
playwright-cli -s=unsaved snapshot        # "### Modal state" … "beforeunload"
playwright-cli -s=unsaved dialog-dismiss  # stay: the edit must still be there
# external link: eval a setTimeout'd lipas.ui.routes.navigate_BANG_("https://example.com/"), then dismiss
# after Discard (the X, labelled "Peruuta"), reload must not prompt
```

## Test data

- `SITE`: an active point site without PTV sync that admin can edit, e.g.
  `select lipas_id from sports_site_current where document->>'status'='active'
  and type_code=1340 and city_code='837' and document->'ptv' is null`.
  (`sports_site_current.status` is the *revision* status, always
  `"published"`; the site's status is `document->>'status'`.)
- `LOI`: an id from `loi_current where status='active'`.
- `IMPERSONATE`: any active non-admin account id.

## Gotchas found writing it

- **playwright-cli owns native dialogs.** A `beforeunload` prompt during
  `run-code` ends the run with "### Modal state", and `page.on('dialog')`
  in the script doesn't get it. Handle it with `dialog-accept`/`dialog-dismiss`
  between commands. If the CLI then insists on a stale modal ("already
  handled"), `close` the session and log in again.
- So `fresh()` (reload between runs) first discards any open edit via the
  `-confirmed` discard events, or the reload itself would prompt.
- **`getByRole('dialog')` also matches the menu drawer** while it animates
  shut, and one kept-mounted hidden Dialog exists. Use
  `.MuiDialog-root [role=dialog]:visible`.
- **State settles ~100 ms after a click.** The URL changes synchronously, the
  re-frame events run on the next tick. Wait for the state
  (`unsaved === 'nil'`), not just the path, or the next step's navigation
  will (correctly) ask again.
- `setInterval` isn't defined in the `run-code` sandbox; run timers inside
  `page.evaluate`.
- Labels: the site form's X is "Peruuta" (discard), "Kumoa" is undo. The
  edit button's tooltip is language-specific; match the icon
  (`button` with text `edit_icon`) instead. The LOI form's discard button has
  no label: dispatch `[:lipas.ui.loi.events/discard-edits]`.
- Dialog titles are uppercased by CSS: compare `innerText` case-insensitively.
- An add without a type stays open when you come back to the map, so the
  "+" button isn't there.
- A selected LOI stays selected when you go to the map list: the LOI panel
  covers the list and its "+". Dispatch `[:lipas.ui.map.events/unselected]`.
- **History at its limit.** Chrome keeps 50 entries; long runs reach it. Right
  after a push there, `navigation.currentEntry.index` still counts the
  dropped entry, so compare entries by key (the app does). The checks of
  `idx`/`hlen` in S2 read them after things settle.
- `navigation` is an own property of `window` (a global's attributes are):
  to fake a browser without the Navigation API, keep its descriptor and put
  it back (`delete` removes the API for the rest of the page).
- `storage` events fire only in *other* documents of the origin: S16c/S16a
  log in "in another tab" by setting local storage from a second page at
  `https://localhost/favicon.ico` (same origin, no app to boot).
- A password login takes over a second (bcrypt): wait for
  `#relogin-password-helper-text`, not a fixed sleep.
- The magic-link order is stubbed with `page.route`, or dev would send mail.
- PTV events live in the lazy `:ptv` module: dispatch them through
  `[:lipas.ui.lazy/load-then :ptv <event>]`, or re-frame logs "no :event
  handler" and the check passes for nothing.
