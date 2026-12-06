# Scenario: leaving unsaved edits (navigation guard)

Verifies `lipas.ui.unsaved` + the router guard (`lipas.ui.routes`): Lipas asks
before an open edit (site, new site, LOI, new LOI) is left by navigation,
logout or exiting impersonation; the browser asks on reload, tab close and
external links. Design and follow-ups: `docs/wip/unsaved-edits-guard.md`.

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

It prints one `PASS`/`FAIL` line per check; `ERROR` means a step threw.
S5 saves the site once (a new revision). The order matters: S12
(impersonation) needs the admin session, and S9 logs out last.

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
