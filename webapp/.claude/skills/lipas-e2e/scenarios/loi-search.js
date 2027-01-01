// playwright-cli run-code harness for the LOI search (Muut kohteet tab). See
// loi-search.md next to this file. Logged in as admin (:loi/view) first.
async page => {
  // Test data, picked from the local ES data (see loi-search.md for how to
  // re-derive them). EXPECT_* are backend truths from the REPL; null skips.
  const LOI_ONLY = 'Ramsinniemensalmen';   // matches LOIs, no sports sites
  const SITES_ONLY = 'tammerfors';         // matches sports sites, no LOIs
  const SITE_SINGLE = 'Saloisten jääkenttä'; // exactly 1 sports site, no LOIs
  const REGION = {label: 'Helsinki', code: 91};
  const LOI_TYPE = {label: 'Tulentekopaikka', value: 'fire-pit'};
  const CATEGORY = {label: 'Vesiolosuhteet', types: 6};
  const ZOOM_TO = {center: [395000, 6677000], zoom: 11};  // EPSG:3067, east Helsinki
  const EXPECT_DEFAULT_TOTAL = null;       // e.g. 1143
  const EXPECT_WITH_PLANNING = null;       // e.g. 2187
  const LOGOUT = false;                    // S16 last: logs the session out
  const SHOTS = '.playwright-cli/';        // screenshots (S9, S15, S17)

  const log = [];
  const ok = (name, cond, extra) => log.push(`${cond ? 'PASS' : 'FAIL'} ${name}${extra !== undefined ? ' — ' + JSON.stringify(extra) : ''}`);
  const sleep = (ms) => page.waitForTimeout(ms);
  const dispatch = (edn) => page.evaluate((e) => window.re_frame.core.dispatch(window.cljs.reader.read_string(e)), edn);
  const st = () => page.evaluate(() => {
    const c = window.cljs.core, k = c.keyword;
    const db = c.deref(window.re_frame.db.app_db);
    const gi = (...p) => c.get_in(db, c.PersistentVector.fromArray(p.map(x => typeof x === 'string' ? k(x) : x), true));
    const results = c.clj__GT_js(gi('search', 'lois', 'results') || c.PersistentVector.EMPTY);
    return {
      path: location.pathname,
      tab: c.name(gi('search', 'tab')),
      string: gi('search', 'string'),
      loiTypes: c.clj__GT_js(gi('search', 'filters', 'loi-types')),
      statuses: c.clj__GT_js(gi('search', 'filters', 'statuses')),
      pending: c.clj__GT_js(gi('search', 'pending-fit')) || [],  // tabs to fit when opened
      loiTotal: gi('search', 'lois', 'total'),
      loiPage: gi('search', 'lois', 'pagination', 'page'),
      results: results.map(r => ({id: r.id, name: r.name, type: r['loi-type'],
                                  cities: r['search-meta'] && r['search-meta'].location['city-codes']})),
      busy: !!(gi('search', 'in-progress?') || gi('search', 'lois', 'in-progress?')),
    };
  });
  const settle = async (ms = 15000) => {
    await sleep(400);
    const t0 = Date.now();
    while (Date.now() - t0 < ms) { if (!(await st()).busy) break; await sleep(150); }
    await sleep(500);  // render + map update
  };
  const tabs = () => page.evaluate(() => [...document.querySelectorAll('[role=tab]')].map(t => ({
    label: t.getAttribute('aria-label'), selected: t.getAttribute('aria-selected') === 'true'})));
  const tabCount = (ts, i) => ts[i] ? parseInt(ts[i].label.split(', ')[1], 10) : NaN;
  const dot = (ts, i) => !!ts[i] && /Rajauksia käytössä/.test(ts[i].label);
  const items = () => page.evaluate(() => [...document.querySelectorAll('.MuiListItemButton-root, li [role=button]')]
    .map(x => x.innerText.split('\n').filter(Boolean)).filter(t => t.length && !t.includes('measure')));
  const range = async () => (await page.locator('p', {hasText: /^Tulokset/}).first().innerText());
  // OpenLayers map: renderFrame_ is patched to leak the instance; a resize forces a frame.
  const hookMap = async () => {
    await page.evaluate(() => {
      const Map = shadow.js.require('module$node_modules$ol$Map', {}).default;
      if (!Map.prototype.__leak) {
        const orig = Map.prototype.renderFrame_;
        Map.prototype.renderFrame_ = function (...a) { window.__olmap = this; return orig.apply(this, a); };
        Map.prototype.__leak = true;
      }
    });
    const vp = page.viewportSize();
    for (let i = 0; i < 5 && !(await page.evaluate(() => !!window.__olmap)); i++) {
      await page.setViewportSize({width: vp.width, height: vp.height + 1}); await sleep(400);
      await page.setViewportSize(vp); await sleep(400);
    }
    // count the map's fits: "fits once" and "no refit" without guessing from the view
    await page.evaluate(() => {
      const View = shadow.js.require('module$node_modules$ol$View', {}).default;
      if (!View.prototype.__fitlog) {
        const orig = View.prototype.fit;
        View.prototype.fit = function (...a) { window.__fits = (window.__fits || 0) + 1; return orig.apply(this, a); };
        View.prototype.__fitlog = true;
      }
    });
  };
  const fits = () => page.evaluate(() => window.__fits || 0);
  // Holds back this kind's search requests for `ms` (0 to stop): a slow reply,
  // made in the page so the session survives (page.route in run-code kills it).
  const delaySearches = (kind, ms) => page.evaluate(([kind, ms]) => {
    if (!window.__delay) {
      window.__delay = {};
      const open = XMLHttpRequest.prototype.open, send = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.open = function (m, u, ...a) { this.__u = u; return open.call(this, m, u, ...a); };
      XMLHttpRequest.prototype.send = function (b) {
        const k = /actions\/search-lois/.test(this.__u || '') ? 'lois' : /actions\/search$/.test(this.__u || '') ? 'sites' : null;
        if (k && window.__delay[k]) { setTimeout(() => send.call(this, b), window.__delay[k]); return; }
        return send.call(this, b);
      };
    }
    window.__delay[kind] = ms;
  }, [kind, ms]);
  const layers = () => page.evaluate(() => {
    const m = window.__olmap, out = {};
    const ext = m.getView().calculateExtent(m.getSize());
    for (const l of m.getAllLayers()) {
      const n = l.get('name');
      if (n !== 'vectors' && n !== 'lois') continue;
      const fs = l.getSource().getFeatures();
      const src = fs.length ? l.getSource().getExtent() : null;
      // fitted: everything in view and filling it, or zoomed right in on a point
      const fill = src ? Math.max((src[2] - src[0]) / (ext[2] - ext[0]), (src[3] - src[1]) / (ext[3] - ext[1])) : 0;
      const inView = fs.filter(f => f.getGeometry().intersectsExtent(ext)).length;
      out[n] = {opacity: l.getOpacity(), visible: l.getVisible(), features: fs.length, inView,
                fitted: fs.length > 0 && inView === fs.length && (fill > 0.25 || m.getView().getZoom() >= 12)};
    }
    return out;
  });
  const view = () => page.evaluate(() => { const v = window.__olmap.getView(); return {center: v.getCenter().map(Math.round), zoom: Math.round(v.getZoom() * 100) / 100}; });
  const sameView = (a, b) => a.zoom === b.zoom && Math.abs(a.center[0] - b.center[0]) < 2 && Math.abs(a.center[1] - b.center[1]) < 2;
  const drawerWidth = () => page.evaluate(() => Math.round(document.querySelector('.MuiDrawer-paperAnchorLeft').getBoundingClientRect().width));
  // the text of the first panel's details: the status field's label is one line of it
  const panelLines = async (re) => (await panel(re).innerText()).split('\n').map(x => x.trim()).filter(Boolean);
  const panel = (re) => page.locator('.MuiAccordion-root', {hasText: re}).locator('.MuiAccordionDetails-root');
  const openPanel = async (name) => {
    const b = page.getByRole('button', {name: new RegExp('^' + name)});
    if ((await b.getAttribute('aria-expanded')) !== 'true') { await b.click(); await sleep(500); }
  };
  const closePanel = async (name) => {
    const b = page.getByRole('button', {name: new RegExp('^' + name)});
    if ((await b.getAttribute('aria-expanded')) === 'true') { await b.click(); await sleep(400); }
  };
  // MUI Autocomplete: the option's accessible name is the DOM text, which
  // for categories is not the uppercased text on screen.
  const pick = async (pnl, comboIdx, label, typed) => {
    const input = pnl.getByRole('combobox').nth(comboIdx);
    for (let i = 0; i < 3 && (await input.getAttribute('aria-expanded')) !== 'true'; i++) { await input.click(); await sleep(400); }
    if (typed) { await input.fill(typed); await sleep(500); }
    await page.getByRole('option', {name: new RegExp('^' + label + '$', 'i')}).first().click({timeout: 5000});
    await settle();
    await page.keyboard.press('Escape');
    await sleep(200);
  };
  // a map move searches again after the view settles (moveend), not at once
  const settleMap = async () => { await sleep(1500); await settle(); };
  const search = async (q) => {
    const box = page.getByRole('textbox', {name: /Etsi/});
    await box.fill(q); await box.press('Enter'); await settle();
  };
  const tab = async (re) => { await page.getByRole('tab', {name: re}).click(); await sleep(800); };
  const clearAll = async () => { await dispatch('[:lipas.ui.search.events/clear-filters]'); await settle(); };
  const step = async (name, fn) => { try { await fn(); } catch (e) { log.push(`ERROR ${name} — ${e.message.split('\n')[0]}`); } };

  // console errors for the whole run (the 'console' event, not playwright-cli's log)
  const errors = [];
  const onConsole = (m) => { if (m.type() === 'error') errors.push(m.text().slice(0, 200)); };
  const onPageError = (e) => errors.push('pageerror: ' + e.message.slice(0, 200));
  page.on('console', onConsole); page.on('pageerror', onPageError);

  // --- fresh start ---
  await page.goto('https://localhost/liikuntapaikat');
  await page.waitForFunction(() => window.re_frame && window.lipas && window.lipas.ui, null, {timeout: 20000});
  await sleep(2500);
  const banner = page.getByRole('button', {name: 'Sulje'});
  if (await banner.count()) await banner.first().click();
  await dispatch('[:lipas.ui.search.events/set-results-view :list]');
  await dispatch('[:lipas.ui.search.events/select-tab :sports-site]');
  await clearAll();
  await hookMap();

  let initial = {};
  await step('S3 initial', async () => {
    const ts = await tabs(), s = await st(), l = await layers();
    initial = {sites: tabCount(ts, 0), lois: tabCount(ts, 1)};
    ok('S3 two tabs with counts', ts.length === 2 && initial.sites > 0 && initial.lois > 0, ts.map(t => t.label));
    ok('S3 LOI tab count = app-db total', initial.lois === s.loiTotal, [initial.lois, s.loiTotal]);
    if (EXPECT_DEFAULT_TOTAL !== null) ok('S3 LOI total = backend', s.loiTotal === EXPECT_DEFAULT_TOTAL, [s.loiTotal, EXPECT_DEFAULT_TOTAL]);
    ok('S3 LOIs dimmed, sites full', l.lois.opacity === 0.4 && l.vectors.opacity === 1, l);
    ok('S3 no tab dots', !dot(ts, 0) && !dot(ts, 1));
  });

  await step('S4 LOI tab', async () => {
    const v0 = await view();
    await tab(/Muut kohteet/); await sleep(700);
    ok('S4 plain tab switch keeps the map (no search since the last fit)', sameView(v0, await view()), [v0, await view()]);
    const l = await layers(), it = await items(), s = await st();
    ok('S4 sites dimmed, LOIs full', l.vectors.opacity === 0.4 && l.lois.opacity === 1, l);
    ok('S4 LOI markers = current page', l.lois.features === s.results.length, [l.lois.features, s.results.length]);
    ok('S4 list rows have "type, municipality"', it.length > 0 && it.every(r => r.length === 2), it.slice(0, 3));
    // what the list renders (sub, not DOM: the list is virtualized)
    const listed = await page.evaluate(() => {
      const c = window.cljs.core;
      return c.clj__GT_js(c.deref(window.re_frame.core.subscribe(window.cljs.reader.read_string('[:lipas.ui.search.subs/loi-results-list-data]'))));
    });
    const unnamed = s.results.filter(r => !r.name).map(r => listed.find(e => e.id === r.id));
    ok('S4 unnamed LOIs listed by type name', unnamed.length > 0 && unnamed.every(e => e.name && e.name === e['type-name']), unnamed.slice(0, 2));
    const r1 = await range(), first1 = (await items())[0];
    await page.getByRole('button', {name: 'Go to next page'}).click(); await settle();
    const r2 = await range(), first2 = (await items())[0];
    ok('S4 next page', /^Tulokset 251-/.test(r2) && JSON.stringify(first1) !== JSON.stringify(first2), [r1, r2]);
    await page.getByRole('button', {name: 'Go to previous page'}).click(); await settle();
    ok('S4 previous page', (await range()) === r1 && JSON.stringify((await items())[0]) === JSON.stringify(first1));
  });

  await step('S5 free text', async () => {
    await search('nuotio');
    const ts = await tabs();
    ok('S5 both counts drop', tabCount(ts, 0) < initial.sites && tabCount(ts, 1) < initial.lois && tabCount(ts, 1) > 0, ts.map(t => t.label));
    await search('tulenteko');
    const s = await st();
    ok('S5 type-name search finds fire pits', s.results.length > 0 && s.results.filter(r => r.type === 'fire-pit').length >= s.results.length / 2, s.results.length);
  });

  await step('S9 hint LOI tab -> sports sites', async () => {
    await search(SITES_ONLY);
    const alert = page.locator('.MuiAlert-root', {hasText: /Liikuntapaikoista löytyi/});
    ok('S9 hint on LOI tab', (await alert.count()) === 1 && /^Liikuntapaikoista löytyi \d+ osumaa\./.test(await alert.innerText()), await alert.innerText());
    const f0 = await fits();
    await alert.getByRole('button').click(); await sleep(1500);
    const ts = await tabs(), f1 = await fits();
    ok('S9 NÄYTÄ switches to Liikuntapaikat', ts[0].selected);
    // one fit, to the sites. Not `fitted`: with more than a page of sites the
    // move picks another 250 (nearest the centre), which stray past the fit.
    ok('S9 map fits to the sports sites after NÄYTÄ, once', f1 - f0 === 1, f1 - f0);
  });

  await step('S9 hint sports sites -> LOI tab', async () => {
    await search(LOI_ONLY);
    const alert = page.locator('.MuiAlert-root', {hasText: /Muista kohteista löytyi/});
    ok('S9 hint on Liikuntapaikat tab, singular', (await alert.count()) === 1 && (await alert.innerText()).startsWith('Muista kohteista löytyi 1 osuma.'), await alert.innerText());
    await alert.getByRole('button').click(); await sleep(1500);
    const ts = await tabs(), l = await layers();
    ok('S9 NÄYTÄ switches to Muut kohteet', ts[1].selected);
    ok('S9 map fitted to the LOIs after NÄYTÄ', l.lois.fitted, l.lois);
    await page.screenshot({path: SHOTS + 'loi-search-S9.png'});
  });

  await step('S9 singular hint for one sports site', async () => {
    await search(SITE_SINGLE);
    const alert = page.locator('.MuiAlert-root', {hasText: /Liikuntapaikoista löytyi/});
    ok('S9 hint on LOI tab, singular', (await alert.count()) === 1 && (await alert.innerText()).startsWith('Liikuntapaikoista löytyi 1 osuma.'), await alert.innerText());
    await alert.getByRole('button').click(); await sleep(1500);
    const l = await layers();
    ok('S9 map fitted to the one sports site after NÄYTÄ', l.vectors.fitted, l.vectors);
  });

  await step('B1 a search fits the other tab once, when opened', async () => {
    // Both kinds must have hits: the sites' fit moves the map, and the LOI
    // search that move fires must not swallow the pending LOI fit (N1: the
    // pending fit is kept from the request). Run straight after each other,
    // the way a user types one query after another.
    const misses = [];
    for (const q of ['laavu', 'kota', 'nuotio', 'helsingfors', 'tulenteko']) {
      await tab(/Liikuntapaikat/);
      await search(q); await sleep(3000);
      const s1 = await st();
      await tab(/Muut kohteet/); await settleMap();
      const l = await layers();
      // busy at the switch = the reply was still in flight (B4 below)
      if (!l.lois.fitted) misses.push({q, pendingAtSwitch: s1.pending, busyAtSwitch: s1.busy, lois: l.lois});
    }
    ok('B1 opening Muut kohteet after Enter on Liikuntapaikat fits to the LOIs (5 queries)', misses.length === 0, misses);
    const f0 = await fits();
    await tab(/Liikuntapaikat/); await sleep(1200);
    ok('B1 back to Liikuntapaikat without a search: no refit', (await fits()) === f0, (await fits()) - f0);
    await tab(/Muut kohteet/); await sleep(1200);
    ok('B1 Muut kohteet again: no refit', (await fits()) === f0, (await fits()) - f0);
  });

  await step('B4 opening a tab while its reply is in flight', async () => {
    // The reply comes after the user has opened the tab (a slow reply: the
    // browser's per-host connection queue can hold one back for seconds on
    // dev). Opening the tab must not fit to the previous query's results;
    // the reply that lands fits, once.
    const cases = [
      {kind: 'lois', from: /Liikuntapaikat/, to: /Muut kohteet/, prev: 'helsingfors', q: 'kota', layer: 'lois', pend: 'loi'},
      // few sites, so "everything in view" means something
      {kind: 'sites', from: /Muut kohteet/, to: /Liikuntapaikat/, prev: 'helsingfors', q: SITE_SINGLE, layer: 'vectors', pend: 'sports-site'},
    ];
    for (const c of cases) {
      await clearAll();
      await tab(c.from);
      await search(c.prev); await sleep(1500); await settle();
      await delaySearches(c.kind, 2500);
      try {
        const box = page.getByRole('textbox', {name: /Etsi/});
        await box.fill(c.q); await box.press('Enter'); await sleep(1000);  // not search(): it waits the reply out
        const s1 = await st(), f0 = await fits(), v0 = await view();
        await page.getByRole('tab', {name: c.to}).click(); await sleep(300);
        const atSwitch = {busy: s1.busy, fits: (await fits()) - f0, moved: !sameView(v0, await view()), pending: (await st()).pending};
        await sleep(5000); await settle();
        const l = await layers(), s2 = await st(), fitsAfter = (await fits()) - f0;
        ok(`B4 ${c.to.source} opened before its reply lands: no fit yet, then one fit to what lands`,
           atSwitch.busy && atSwitch.fits === 0 && !atSwitch.moved && atSwitch.pending.includes(c.pend)
           && fitsAfter === 1 && l[c.layer].fitted && !s2.pending.includes(c.pend),
           {atSwitch, fitsAfter, pendingAfter: s2.pending, layer: l[c.layer]});
      } finally { await delaySearches(c.kind, 0); }
    }
  });

  await step('B1 a cleared search leaves nothing to fit', async () => {
    await clearAll();
    await tab(/Muut kohteet/);
    await search('helsingfors');           // fits the LOIs, leaves the sites' fit pending
    const p0 = (await st()).pending;
    await page.getByRole('button', {name: /Poista rajaukset/i}).first().click(); await settle();
    const p1 = (await st()).pending;
    ok('B1 Poista rajaukset drops the pending fit', p0.length === 1 && p0[0] === 'sports-site' && p1.length === 0, [p0, p1]);
    await page.evaluate(() => { const v = window.__olmap.getView(); v.setCenter([430000, 6900000]); v.setZoom(9); });
    await settleMap();
    const v1 = await view();
    await tab(/Liikuntapaikat/); await sleep(1500);
    ok('B1 tab switch after Poista rajaukset and a map move keeps the map', sameView(v1, await view()), [v1, await view()]);
  });

  await step('S6 region', async () => {
    await clearAll();
    await tab(/Muut kohteet/);
    await openPanel('Rajaa hakua');
    ok('S6 one filters box', (await page.getByRole('button', {name: /^Rajaa/}).count()) === 1);
    await pick(panel(/Rajaa hakua/), 1, REGION.label, REGION.label);
    const ts = await tabs(), s = await st(), l = await layers();
    ok('S6 both counts drop', tabCount(ts, 0) < initial.sites && tabCount(ts, 1) < initial.lois, ts.map(t => t.label));
    ok('S6 every LOI in the region', s.results.length > 0 && s.results.every(r => JSON.stringify(r.cities) === JSON.stringify([REGION.code])));
    ok('S6 rows show the municipality', (await items()).every(r => r[1].endsWith(', ' + REGION.label)));
    ok('S6 map fitted to the LOIs', l.lois.fitted, l.lois);
    ok('S6 shared filters set no tab dot', !dot(ts, 0) && !dot(ts, 1));
    await closePanel('Rajaa hakua');
    // the filter's fit waits for Liikuntapaikat, then is spent
    const f0 = await fits();
    await tab(/Liikuntapaikat/); await settleMap();
    const f1 = await fits();
    ok('S6 then Liikuntapaikat fits to the sites, once', f1 - f0 === 1, f1 - f0);
    await tab(/Muut kohteet/); await sleep(1200);
    await tab(/Liikuntapaikat/); await sleep(1200);
    ok('S6 switching back and forth after that: no refit', (await fits()) === f1, (await fits()) - f1);
  });

  await step('S7 LOI types', async () => {
    await clearAll();
    await tab(/Muut kohteet/);
    await openPanel('Rajaa hakua');
    await pick(panel(/Rajaa hakua/), 0, LOI_TYPE.label);
    let s = await st(), ts = await tabs();
    ok('S7 only the picked type', s.results.length > 0 && s.results.every(r => r.type === LOI_TYPE.value), s.loiTotal);
    ok('S7 dot on Muut kohteet', dot(ts, 1) && !dot(ts, 0), ts.map(t => t.label));
    await pick(panel(/Rajaa hakua/), 0, CATEGORY.label);
    s = await st();
    ok('S7 category selects its types', s.loiTypes.length === CATEGORY.types + 1, s.loiTypes);
    await tab(/Liikuntapaikat/);
    ts = await tabs(); const l = await layers();
    ok('S7 dot stays on Muut kohteet', dot(ts, 1));
    ok('S7 LOI markers keep the type filter', l.lois.features === s.results.length && l.lois.opacity === 0.4, [l.lois, s.results.length]);
  });

  await step('S8 status', async () => {
    await clearAll();
    await tab(/Liikuntapaikat/);
    await openPanel('Rajaa hakua');
    ok('S8 the sites\' status field is labelled "Tila" too', (await panelLines(/Rajaa hakua/)).includes('Tila'));
    await tab(/Muut kohteet/);
    const lines = await panelLines(/Rajaa hakua/);
    ok('S8 shared status field is labelled "Tila"', lines.includes('Tila') && !lines.includes('Liikuntapaikan tila'), lines);
    await pick(panel(/Rajaa hakua/), 2, 'Vedos');
    const s = await st();
    ok('S8 Vedos adds LOIs', s.loiTotal > initial.lois, [initial.lois, s.loiTotal]);
    if (EXPECT_WITH_PLANNING !== null) ok('S8 total = backend', s.loiTotal === EXPECT_WITH_PLANNING, s.loiTotal);
    await closePanel('Rajaa hakua');
  });

  await step('S13 clear filters', async () => {
    await search('kota');
    await dispatch('[:lipas.ui.search.events/set-loi-type-filter ["fire-pit"]]'); await settle();
    await page.getByRole('button', {name: /Poista rajaukset/i}).first().click(); await settle();
    const ts = await tabs(), s = await st();
    ok('S13 counts back to initial', tabCount(ts, 0) === initial.sites && tabCount(ts, 1) === initial.lois, ts.map(t => t.label));
    ok('S13 string, types, dots cleared', s.string === null && s.loiTypes.length === 0 && !dot(ts, 0) && !dot(ts, 1)
       && (await page.getByRole('textbox', {name: /Etsi/}).inputValue()) === '');
  });

  await step('S10 map area', async () => {
    await tab(/Muut kohteet/);
    await page.evaluate((z) => { const v = window.__olmap.getView(); v.setCenter(z.center); v.setZoom(z.zoom); }, ZOOM_TO);
    await settleMap();
    await openPanel('Rajaa hakua');
    await page.getByRole('checkbox', {name: 'Hae kartan alueelta'}).click(); await settle();
    const s = await st(), l = await layers();
    ok('S10 LOIs limited to the map area', s.loiTotal > 0 && s.loiTotal < initial.lois && l.lois.inView === l.lois.features, [s.loiTotal, l.lois]);
  });

  await step('S19 page 2 then zoom in (map area on)', async () => {
    for (const z of [6, 5.5, 5]) {
      await page.evaluate((z) => { const v = window.__olmap.getView(); v.setCenter([440000, 6800000]); v.setZoom(z); }, z);
      await settleMap();
      if ((await st()).loiTotal > 250) break;
    }
    if ((await st()).loiTotal <= 250) { ok('S19 setup: >250 LOIs in view', false); return; }
    await page.getByRole('button', {name: 'Go to next page'}).click(); await settle();
    await page.evaluate(() => { const v = window.__olmap.getView(); v.setZoom(v.getZoom() + 3); });
    await settleMap();
    const s = await st();
    ok('S19 zooming in never leaves an empty page', s.results.length > 0 || s.loiTotal === 0, [await range(), s.loiTotal]);
    await page.getByRole('checkbox', {name: 'Hae kartan alueelta'}).click(); await settle();
    await closePanel('Rajaa hakua');
  });

  await step('S11 open a LOI', async () => {
    await clearAll();
    const before = await st();
    await page.locator('.MuiListItemButton-root, li [role=button]').filter({hasNotText: 'measure'}).first().click();
    await sleep(2500);
    const l = await layers();
    ok('S11 LOI view URL', /\/liikuntapaikat\/loi\/[0-9a-f-]+$/.test(page.url()), page.url());
    ok('S11 both layers full', l.lois.opacity === 1 && l.vectors.opacity === 1, l);
    await dispatch('[:lipas.ui.map.events/unselected]'); await sleep(1500);
    const after = await st(), l2 = await layers();
    ok('S11 back on the same tab', after.tab === 'loi' && l2.vectors.opacity === 0.4);
  });

  await step('S12 layers menu', async () => {
    await page.getByRole('button', {name: 'Muut karttatasot'}).click(); await sleep(600);
    const menu = page.locator('.MuiPopover-paper').last();
    const entries = (await menu.innerText()).split('\n').filter(x => x && !x.startsWith('©') && !/^[a-z_]+$/.test(x));
    ok('S12 first entries', entries[0] === 'Liikuntapaikat' && entries[1] === 'Muut kohteet', entries.slice(0, 3));
    const item = (n) => menu.locator('li, .MuiListItem-root', {hasText: n}).first();
    await item('Muut kohteet').click(); await sleep(600);
    const off = await layers();
    await item('Muut kohteet').click(); await sleep(600);
    await item('Liikuntapaikat').click(); await sleep(600);
    const sitesOff = await layers();
    await item('Liikuntapaikat').click(); await sleep(600);
    const on = await layers();
    await page.keyboard.press('Escape');
    ok('S12 Muut kohteet toggles LOIs', !off.lois.visible && off.vectors.visible);
    ok('S12 Liikuntapaikat toggles sites', !sitesOff.vectors.visible && sitesOff.lois.visible);
    ok('S12 both back on', on.lois.visible && on.vectors.visible);
  });

  await step('S14 languages', async () => {
    const want = {se: ['Idrottsplatser', 'Andra objekt'], en: ['Sports facilities', 'Other objects']};
    for (const lang of ['se', 'en']) {
      await dispatch(`[:lipas.ui.events/set-translator :${lang}]`); await sleep(1500);
      const ts = await tabs(), it = await items();
      ok(`S14 ${lang} tabs`, ts[0].label.startsWith(want[lang][0]) && ts[1].label.startsWith(want[lang][1]), ts.map(t => t.label));
      ok(`S14 ${lang} rows`, it.length > 0, it.slice(0, 2));
    }
    await dispatch('[:lipas.ui.events/set-translator :fi]'); await sleep(1500);
  });

  await step('S15 table view', async () => {
    await tab(/Liikuntapaikat/);
    await page.getByRole('button', {name: 'Näytä hakutulokset taulukossa'}).click(); await sleep(2000);
    ok('S15 table renders, drawer full width', (await page.locator('tbody tr').count()) > 0 && (await drawerWidth()) === page.viewportSize().width);
    await tab(/Muut kohteet/);
    const w = await drawerWidth();
    ok('S15 LOI tab lists LOIs beside the map', (await items()).length > 0 && w === 530, w);
    await page.screenshot({path: SHOTS + 'loi-search-S15-loi-tab.png'});
    await page.locator('.MuiListItemButton-root, li [role=button]').filter({hasNotText: 'measure'}).first().click(); await sleep(2500);
    const w2 = await drawerWidth();
    ok('S15 a LOI opens beside the map', /\/loi\//.test(page.url()) && w2 === 530 && (await page.getByText('Kohteen tyyppi').count()) > 0, [page.url(), w2]);
    await page.screenshot({path: SHOTS + 'loi-search-S15-loi-open.png'});
    await dispatch('[:lipas.ui.map.events/unselected]'); await sleep(1500);
    await tab(/Liikuntapaikat/); await sleep(800);
    ok('S15 Liikuntapaikat is still in table view', (await page.locator('tbody tr').count()) > 0 && (await drawerWidth()) === page.viewportSize().width);
    await page.getByRole('button', {name: 'Näytä hakutulokset listana'}).click(); await sleep(1500);
  });

  await step('S17 mobile tabs', async () => {
    const vp = page.viewportSize();
    await page.setViewportSize({width: 390, height: 844}); await sleep(1500);
    // overflow: a span past the tab's edges; together: the count and the dot
    // share a line (they wrap under the label as one)
    const measure = () => page.evaluate(() => [...document.querySelectorAll('[role=tab]')].map(t => {
      const r = t.getBoundingClientRect();
      const spans = [...t.querySelectorAll('span')].filter(e => e.getBoundingClientRect().width > 0);
      const out = spans.some(e => { const b = e.getBoundingClientRect(); return b.left < r.left - 0.5 || b.right > r.right + 0.5; });
      const mid = (e) => { const b = e.getBoundingClientRect(); return b.top + b.height / 2; };
      const count = spans.find(e => /^\d+$/.test(e.textContent.trim())), dot = spans.find(e => e.getAttribute('title'));
      return {label: t.getAttribute('aria-label'), overflow: t.scrollWidth > t.clientWidth || out, h: Math.round(r.height),
              together: !count || !dot || Math.abs(mid(count) - mid(dot)) <= 3};
    }));
    const shot = async (name) => {
      const r = await page.evaluate(() => { const b = document.querySelector('[role=tablist]').getBoundingClientRect(); return {x: 0, y: Math.max(0, b.top - 8), width: 390, height: b.height + 16}; });
      await page.screenshot({path: SHOTS + name, clip: r});
    };
    for (const state of ['plain', 'dots']) {
      if (state === 'dots') {
        await dispatch('[:lipas.ui.search.events/set-loi-type-filter ["fire-pit"]]');
        await dispatch('[:lipas.ui.search.events/set-construction-year-max-filter 2100]');
        await settle();
      }
      for (const lang of ['fi', 'se', 'en']) {
        await dispatch(`[:lipas.ui.events/set-translator :${lang}]`); await sleep(1200);
        const m = await measure();
        ok(`S17 ${lang} ${state}: no tab label overflows at 390 px`, m.length === 2 && m.every(t => !t.overflow), m);
        if (state === 'dots') ok(`S17 ${lang} dots: the count and the dot wrap together`, m.every(t => t.together), m);
        await shot(`loi-search-S17-${lang}-${state}.png`);
      }
    }
    await dispatch('[:lipas.ui.events/set-translator :fi]');
    await page.setViewportSize(vp); await sleep(1000);
    await clearAll();
  });

  await step('S2 no :loi/view (dev override)', async () => {
    await dispatch('[:lipas.ui.project-devtools/set-privilege-override :loi/view false]'); await sleep(1500);
    ok('S2 no tabs', (await tabs()).length === 0);
    await openPanel('Rajaa hakua');
    const lines = (await page.locator('.MuiAccordionDetails-root').first().innerText()).split('\n').map(x => x.trim()).filter(Boolean);
    ok('S2 one panel with every filter, status "Liikuntapaikan tila"',
       ['Valitse tyypit', 'Valitse kunnat', 'Valitse ylläpitäjät', 'Valitse omistajat', 'Rajaa rakennusvuodet', 'Liikuntapaikan tila'].every(x => lines.includes(x)), lines);
    await closePanel('Rajaa hakua');
    await dispatch('[:lipas.ui.project-devtools/reset-overrides]'); await sleep(1500);
    ok('S2 tabs back without the override', (await tabs()).length === 2);
  });

  await step('S18 burst of searches', async () => {
    await tab(/Muut kohteet/);
    await page.evaluate(() => {
      const d = (s) => window.re_frame.core.dispatch(window.cljs.reader.read_string(s));
      for (const q of ['a', 'ab', 'helsingfors', 'nuotio', 'tammerfors', 'borgå']) {
        d(`[:lipas.ui.search.events/update-search-string "${q}"]`);
        d('[:lipas.ui.search.events/search-with-keyword :fit-view]');
      }
    });
    await settle(); await sleep(2000);
    const burst = await st();
    await search('borgå');
    const single = await st();
    ok('S18 burst ends with the last query', burst.loiTotal === single.loiTotal
       && JSON.stringify(burst.results.map(r => r.id)) === JSON.stringify(single.results.map(r => r.id)), [burst.loiTotal, single.loiTotal]);
    await clearAll();
  });

  if (LOGOUT) await step('S16 logout', async () => {
    await page.getByRole('button', {name: 'Avaa päävalikko'}).click(); await sleep(800);
    await page.getByRole('button', {name: /Kirjaudu ulos/}).click(); await sleep(2500);
    await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat')); await settle();
    const l = await layers();
    ok('S16 no tabs after logout', (await tabs()).length === 0);
    ok('S16 no LOI markers after logout', l.lois.features === 0 && l.vectors.opacity === 1, l);
    await openPanel('Rajaa hakua');
    const lines = (await page.locator('.MuiAccordionDetails-root').first().innerText()).split('\n').map(x => x.trim()).filter(Boolean);
    ok('S16 logged out: status field is "Liikuntapaikan tila"', lines.includes('Liikuntapaikan tila') && !lines.includes('Tila'), lines);
  });

  page.off('console', onConsole); page.off('pageerror', onPageError);
  ok('no console errors', errors.length === 0, errors.slice(0, 5));
  return log.join('\n');
}
