# Scenario: LOI search (Muut kohteet tab in the map's search)

Verifies the map search drawer's LOI search (branch `feat/loi-search`): for
users with `:loi/view` (admins, activities managers) tabs "Liikuntapaikat N |
Muut kohteet N" above the search field, with a dot while a tab's own filters
are on, one "Rajaa hakua" box with the open tab's filters (map area, region
and status apply to both tabs) and a dot while any is on, the LOI list with
paging (250/page), the other-tab hint ("Muista kohteista löytyi N osumaa." /
"… 1 osuma." + NÄYTÄ), the map fit that waits for the other tab to open
(`[:search :pending-fit]`), the faded layer of the kind not listed, the
layers menu entries, the LOI tab staying beside the map in table view, the
phone layout of the tabs, and that everyone else gets exactly the old
one-panel UI (status field "Liikuntapaikan tila", not "Tila") with no LOI
request.

Code: `lipas.ui.search.{views,events,subs}`, `lipas.ui.map.subs/dimmed-layer`,
`lipas.ui.map.utils/set-dimmed!`, backend `lipas.backend.core/search-lois-with-params`
(`POST /api/actions/search-lois`, needs `:loi/view`).

DOM-level, so it runs in a fresh Playwright session (rAF runs at 60 fps
there; never drive the user's own Chrome tab).

## Run

```bash
cd webapp
playwright-cli -s=loi open --config=.playwright/cli.config.json https://localhost/kirjaudu
playwright-cli -s=loi resize 1440 900
playwright-cli -s=loi snapshot      # refs of the username/password fields and "Kirjaudu"
# admin, without echoing the password
(source ../.env.sh; playwright-cli -s=loi fill <user-ref> admin; \
 playwright-cli -s=loi fill <password-ref> "$ADMIN_PASSWORD"; \
 playwright-cli -s=loi click <kirjaudu-ref>)
# set the test data / EXPECT_* at the top of the harness first
playwright-cli -s=loi run-code "$(sed '1,2d' .claude/skills/lipas-e2e/scenarios/loi-search.js)"
```

One `PASS`/`FAIL` line per check (~76); `ERROR` means a step threw. Takes
~3 minutes. Nothing is saved. To keep the screenshots elsewhere, `sed` the
`SHOTS` line too. `LOGOUT = true` adds S16 (logout on the LOI tab: tabs gone,
LOI layer empty, status field "Liikuntapaikan tila") and ends the session.
The last check collects console errors over the whole run.

What the checks cover, beyond the scenario numbers of the original list:

- **S4 plain tab switch**: switching tabs with no search since the last fit
  leaves the map's centre and zoom alone.
- **S9**: NÄYTÄ both ways fits the map to the listed hits (to the sites:
  exactly one fit, counted); the hint is singular for one hit
  ("Liikuntapaikoista löytyi 1 osuma.", `SITE_SINGLE`) and plural otherwise.
- **B1** (N1): Enter on Liikuntapaikat, wait 3 s, open Muut kohteet: the map
  fits to the LOIs (laavu, kota, nuotio, helsingfors, tulenteko, one after
  another), and switching back and forth without a new search doesn't refit
  (fit count unchanged). "A cleared search leaves nothing to fit" (N2):
  search on the LOI tab, Poista rajaukset (pending fit goes from
  `["sports-site"]` to `[]`), move the map, open Liikuntapaikat: the map
  stays.
- **B4**: the tab is opened while its own reply is still in flight (the
  harness holds the request back 2.5 s in the page), both ways: LOIs
  (`search-lois`) and sports sites (`/actions/search`, `SITE_SINGLE`).
  Opening the tab doesn't fit or move the map and the tab stays in
  `pending-fit`; the reply that lands fits exactly once and spends it.
- **S6**: a region picked on the LOI tab fits the LOIs; opening
  Liikuntapaikat then fits the sites exactly once; switching back and forth
  after that doesn't refit.
- **S8 / S2 / S16**: the shared status field is "Tila" with the tabs, and
  "Liikuntapaikan tila" without them (dev override, logged out).
- **S15**: table view on Liikuntapaikat, then the LOI tab: drawer 530 px,
  a LOI opens beside the map, Liikuntapaikat is still a table afterwards.
- **S17**: at 390×844, fi/se/en, with and without dots and 5-digit counts,
  no tab label overflows its tab, and with dots the count and the dot sit
  on one line (they wrap under the label together); clipped screenshots
  `loi-search-S17-<lang>-<plain|dots>.png`.
- **S19**: with "Hae kartan alueelta" on, zooming in from page 2 lands on
  page 1, not an empty page.

Status on 2026-12-07, after the pending fit moved to the request (N1, N2),
the count and dot were put in one row, and `::select-tab` stopped fitting
while the tab's search is out (B4): all 76 checks pass, no console errors.

- N1: a manual loop of laavu, kota, nuotio, helsingfors and tulenteko (Enter
  on Liikuntapaikat, ~3 s, Muut kohteet) had every LOI on screen in 39 of 40
  tries before the B4 fix; the miss and two loose fits were all replies
  still in flight, i.e. B4.
- B4, by hand with the delay: 4 LOI cases and 3 sports-site cases, each no
  fit at the switch and one fit when the reply lands.
- On dev a `search-lois` call sometimes took ~5 s in the browser while the
  server answers it in 6–57 ms (likely the HTTP/1.1 per-host queue behind
  hung map tile requests). That is how B4 showed up without the delay.

## Test data (local dev ES, prod copy)

Backend truth for the expectations, in the REPL:

```clojure
(let [s (user/search)
      f #(:total (lipas.backend.core/search-lois-with-params
                  s (merge {:loi-statuses ["active" "out-of-service-temporarily" "planned"]
                            :page-size 1} %)))]
  {:default (f {})                                  ; EXPECT_DEFAULT_TOTAL (1143)
   :with-planning (f {:loi-statuses ["active" "out-of-service-temporarily" "planned" "planning"]}) ; 2187
   :helsinki (f {:city-codes [91]})                 ; 59
   :fire-pits (f {:loi-types ["fire-pit"]})})       ; 63
```

- Region: Tampere (837) has **no** LOIs locally and Jyväskylä one; use
  Helsinki (91, 59 LOIs) or Porvoo (638, 64). Aggregate
  `search-meta.location.city-codes` in the lois index to find others.
- `LOI_ONLY`: a LOI-name word no sports site has (`Ramsinniemensalmen`,
  1 LOI). `SITES_ONLY`: a word only sites match (`tammerfors`: 0 LOIs, ~1100
  sites). `SITE_SINGLE`: exactly one site and no LOI (`Saloisten jääkenttä`;
  `Hepolan luistelukenttä` gives 2, for the plural). Swedish municipality
  names work for LOIs (`helsingfors` 59,
  `borgå` 64); type names too (`tulenteko` 68).
- Status "Vedos" in the picker = `"planning"` (1,044 LOIs locally).

## Users without :loi/view (S1, S2)

Check by hand (the harness needs the tabs):

- **Anonymous**: fresh session, no login, `/liikuntapaikat`. One "Rajaa hakua"
  panel holding types, regions, admins, owners, construction year, status,
  "Lisää suodatin"; `[role=tab]` count 0; layers menu starts "Liikuntapaikat",
  then "Kevyen liikenteen väylät" (no "Muut kohteet"); `playwright-cli network`
  writes a log, `grep -c search-lois` on it must be 0.
  `curl -X POST http://localhost:8091/api/actions/search-lois` answers 401.
- **Logged-in user without :loi/view**: `limindemo` does **not** exist in the
  local (prod-copy) DB and no ordinary user's password is known. Never mint
  a token for a real account, nor write one to a file (the permission system
  blocks it, rightly). What's left (the harness's S2 step does the second):
  - the role check: `(lipas.roles/check-privilege {:permissions {:roles [{:role :city-manager :city-code #{425}}]}} {:city-code :lipas.roles/any :type-code :lipas.roles/any :activity :lipas.roles/any} :loi/view)` → false;
  - the UI as admin with the dev override
    `[:lipas.ui.project-devtools/set-privilege-override :loi/view false]`
    (reset: `[:lipas.ui.project-devtools/reset-overrides]`): old panel, no
    tabs, no "Muut kohteet" in the layers menu. **But** the LOI request still
    goes out and the LOI layer stays full: `lipas.search-views/can-view-lois?`
    reads the raw login, not the overrides. Dev-only; real users don't fetch.

## By hand / visual checks the harness doesn't do

- Mobile (S17): the harness measures the tabs; look at its screenshots too.
  The count wraps under a long label (sv/en, and fi with a dot), the dot
  with it. A LOI click closes the drawer and centres the map on it.
- Anonymous (S1): see above; the harness needs the tabs.
- Rapid typing (S18): the harness bursts dispatches (request-id guard).
  `pressSequentially` at 25 ms/key drops characters from the search box
  (`:defer-ms 10`, older than this feature; fine from 50 ms/key): use `fill`.
- Language (S14): the main menu's FI/SE/EN buttons or
  `[:lipas.ui.events/set-translator :se]`. List rows show type and
  municipality in that language (Borgå, Helsingfors).

## Gotchas found writing it

- **The OpenLayers map isn't on `window`** (closure atom in
  `lipas.ui.map.map`). Patch `renderFrame_` on
  `shadow.js.require('module$node_modules$ol$Map', {}).default` to leak
  `this`, then force a frame by resizing the viewport 1 px and back (a mouse
  move doesn't render). Layers by `get('name')`: `vectors` = sports sites,
  `lois`. `getOpacity()` 0.4 = dimmed.
- **Autocomplete option names are DOM text**: categories show uppercased by
  CSS ("VESIOLOSUHTEET") but are named "Vesiolosuhteet"; match
  `new RegExp('^…$', 'i')`. The popup closes between `run-code` calls (blur),
  and clicking a focused input can close it: click until
  `aria-expanded="true"`, then click the option, in the same run.
- The filters box is named "Rajaa hakua", or "Rajaa hakua Rajauksia
  käytössä" while some are on: match `/^Rajaa hakua/`. "Hae kartan alueelta"
  is in the DOM also when the box is closed, but can't be clicked then.
- The tab's `aria-label` is "Muut kohteet, 63, Rajauksia käytössä": count
  and dot in one string.
- The lists are virtualized (~10 rows in the DOM): assert a whole page via
  `[:lipas.ui.search.subs/loi-results-list-data]` or `[:search :lois :results]`.
- A map move searches again only after `moveend`: wait ~1.5 s before polling
  `[:search :in-progress?]` / `[:search :lois :in-progress?]`.
- Ticking "Hae kartan alueelta" fits the map (older behaviour), which moves
  the bbox once more. With it on, every map move puts both lists back on
  page 1 (also when opening a result zooms the map).
- Map fits: `[:search :pending-fit]` (a set of `:sports-site`/`:loi`) holds
  the kinds whose fit waits for their tab. A search the user starts sets it
  when it is sent (both kinds with a fit, none without: Poista rajaukset,
  saved searches, logging in); a map move's search leaves it alone; a reply
  for the open tab, or opening a pending tab, fits and spends it. Read it
  from app-db when a fit check fails.
- Count fits, don't guess them: `hookMap` wraps `ol/View#fit` to count
  calls (`fits()`). "Everything in view" is fine for LOIs (a query's LOIs
  fit on one page) but not for sports sites: with more than 250 hits the
  page is re-picked after the fit moves the map, and some of the new 250
  lie outside the fitted extent (227/250 for Helsinki is normal).
- Slow replies on purpose: `page.route` inside `run-code` kills the
  playwright-cli session. The harness's `delaySearches` holds back
  `XMLHttpRequest#send` in the page instead. And `search()` waits for the
  replies; to act while one is in flight, press Enter yourself.
- Tabs and steps leave state behind: start each harness step on the tab it
  needs (`tab(/Muut kohteet/)`), or an earlier step decides what it sees.
- Collect console errors with `page.on('console')` inside the run;
  playwright-cli's own console logs only cover what its commands printed.
- Browser Back from a LOI (`/liikuntapaikat/loi/<id>`) changes the URL but
  keeps the LOI panel (older behaviour); close it with its X or dispatch
  `[:lipas.ui.map.events/unselected]`.
- Dev sends the API calls to `http://localhost:8091/api`, so filter network
  logs on the path, not the host.
- At country zoom with no search string all LOIs score the same, so the
  page (and the map's markers) is the first 250 by UUID.
