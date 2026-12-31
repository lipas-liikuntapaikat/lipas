// playwright-cli run-code harness for the unsaved-edits guard. See
// unsaved-edits-guard.md next to this file. Logged in as admin first.
async page => {
  // Test data: an active point site the admin can edit (no PTV sync), an
  // active LOI, and a non-admin user to impersonate. Pick yours from the dev DB.
  const SITE = 87487;
  const LOI = '00239929-7938-4613-b887-e56534733fb2';
  const IMPERSONATE = 'd2e6a843-eb38-47e0-9c57-acd5cb822424';
  const SHOTS = '.playwright-cli/';
  const log = [];
  const ok = (name, cond, extra) => log.push(`${cond ? 'PASS' : 'FAIL'} ${name}${extra !== undefined ? ' — ' + JSON.stringify(extra) : ''}`);
  const sleep = (ms) => page.waitForTimeout(ms);
  const st = () => page.evaluate((site) => {
    const c = window.cljs.core, k = c.keyword;
    const db = c.deref(window.re_frame.db.app_db);
    const gi = (...p) => c.get_in(db, c.PersistentVector.fromArray(p.map(x => typeof x === 'string' ? k(x) : x), true));
    return {
      path: location.pathname,
      unsaved: c.pr_str(window.lipas.ui.unsaved.unsaved_edits(db)),
      editing: gi('sports-sites', site, 'editing') != null,
      mapMode: c.pr_str(gi('map', 'mode', 'name')),
      confirmation: gi('active-confirmation') != null,
      loggedIn: !!gi('logged-in?'),
      adding: !!gi('new-sports-site', 'adding?'),
      newType: c.pr_str(gi('new-sports-site', 'type')),
      loiMode: c.pr_str(gi('loi', 'view-mode')),
      idx: window.navigation ? window.navigation.currentEntry.index : null,
      hlen: history.length,
      relogin: gi('session-relogin') != null,
      saving: !!gi('sports-sites', 'save-in-progress?'),
    };
  }, SITE);
  const dispatchEdn = (edn) => page.evaluate((edn) => {
    window.re_frame.core.dispatch(window.cljs.reader.read_string(edn));
  }, edn);
  const dialog = () => page.locator('.MuiDialog-root [role=dialog]:visible');
  const dialogShown = async (ms = 2000) => {
    try { await dialog().waitFor({ state: 'visible', timeout: ms }); return true; } catch (e) { return false; }
  };
  const dialogGone = async (ms = 2000) => {
    try { await dialog().waitFor({ state: 'hidden', timeout: ms }); return true; } catch (e) { return false; }
  };
  const until = async (fn, ms = 8000) => {
    const t0 = Date.now();
    while (Date.now() - t0 < ms) { if (await fn(await st())) return true; await sleep(150); }
    return false;
  };
  const openSite = async () => {
    await page.evaluate((site) => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat/' + site), SITE);
    await page.locator('button', { hasText: 'edit_icon' }).first().waitFor({ state: 'visible', timeout: 15000 });
  };
  const startEdit = async () => {
    await page.locator('button', { hasText: 'edit_icon' }).first().click();
    return until(s => s.editing);
  };
  const menuTo = async (label) => {
    await page.getByRole('button', { name: 'Avaa päävalikko' }).click();
    await page.getByRole('button', { name: label, exact: true }).click();
  };
  const fresh = async (url = 'https://localhost/liikuntapaikat') => {
    // discard whatever an earlier run left, so the reload doesn't ask
    await page.evaluate((SITE_) => {
      const d = (s) => window.re_frame.core.dispatch(window.cljs.reader.read_string(s));
      d('[:lipas.ui.events/confirmed]');
      const c = window.cljs.core;
      const edits = window.lipas.ui.unsaved.unsaved_edits(c.deref(window.re_frame.db.app_db));
      if (edits) {
        d('[:lipas.ui.map.events/discard-edits-confirmed ' + SITE_ + ']');
        d('[:lipas.ui.map.events/discard-new-site-confirmed]');
        d('[:lipas.ui.loi.events/discard-edits-confirmed]');
      }
    }, SITE).catch(() => {});
    await sleep(800);
    await page.goto(url);
    await page.waitForFunction(() => window.lipas && window.lipas.ui && window.lipas.ui.unsaved, null, { timeout: 20000 });
    await sleep(1500);
  };
  // Session-death scenarios (S16) fake expired or forged tokens from a copy
  // of the real login, kept in sessionStorage.
  // login-data in local storage is EDN; the real one is kept in sessionStorage
  const keepValidLogin = () => page.evaluate(() => {
    if (!sessionStorage.getItem('__valid')) sessionStorage.setItem('__valid', localStorage.getItem(':login-data'));
  });
  const setToken = (mode) => page.evaluate((mode) => {
    const c = window.cljs.core, k = c.keyword;
    const valid = sessionStorage.getItem('__valid');
    const m = window.cljs.reader.read_string(valid);
    const [h, p, sig] = c.get(m, k('token')).split('.');
    const b64d = (x) => atob(x.replace(/-/g, '+').replace(/_/g, '/'));
    const b64e = (x) => btoa(x).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    const payload = JSON.parse(b64d(p));
    const now = Math.floor(Date.now() / 1000);
    let token;
    if (mode === 'expired') { payload.exp = now - 60; token = [h, b64e(JSON.stringify(payload)), sig].join('.'); }
    if (mode === 'forged') { payload.exp = now + 3600; token = [h, b64e(JSON.stringify(payload)), sig].join('.'); }
    localStorage.setItem(':login-data', c.pr_str(c.assoc(m, k('token'), token)));
    if (mode === 'forged') {
      const db = window.re_frame.db.app_db;
      c.reset_BANG_(db, c.assoc_in(c.deref(db), c.PersistentVector.fromArray([k('user'), k('login'), k('token')], true), token));
    }
  }, mode);
  const restoreLogin = async () => {
    await page.evaluate(() => localStorage.setItem(':login-data', sessionStorage.getItem('__valid')));
    await page.goto('https://localhost/liikuntapaikat');
    await page.waitForFunction(() => window.lipas && window.lipas.ui && window.lipas.ui.unsaved, null, { timeout: 20000 });
    await sleep(1500);
  };
  const latest = () => page.evaluate((site) => {
    const c = window.cljs.core, k = c.keyword;
    return c.pr_str(c.get_in(c.deref(window.re_frame.db.app_db), c.PersistentVector.fromArray([k('sports-sites'), site, k('latest')], true)));
  }, SITE);
  const notification = () => page.evaluate(() => {
    const c = window.cljs.core;
    return c.pr_str(c.get(c.deref(window.re_frame.db.app_db), c.keyword('active-notification')));
  });
  const loiState = () => page.evaluate(() => {
    const c = window.cljs.core, k = c.keyword;
    const db = c.deref(window.re_frame.db.app_db);
    return { saved: c.get_in(db, c.PersistentVector.fromArray([k('loi'), k('selected-loi'), k('status')], true)),
             editing: c.get_in(db, c.PersistentVector.fromArray([k('loi'), k('editing'), k('status')], true)) };
  });
  const runAction = (action) => page.evaluate((a) => {
    const c = window.cljs.core;
    const rf = window.re_frame.core;
    const action = window.cljs.reader.read_string(a);
    rf.dispatch(c.PersistentVector.fromArray([c.keyword('lipas.ui.assistant.events', 'receive-answer'),
      c.hash_map(c.keyword('answer-md'), 'test', c.keyword('actions'), c.PersistentVector.fromArray([action], true))], true));
    return new Promise(res => setTimeout(() => {
      const db = c.deref(window.re_frame.db.app_db);
      const n = c.count(c.get_in(db, c.PersistentVector.fromArray([c.keyword('assistant'), c.keyword('messages')], true)));
      rf.dispatch(c.PersistentVector.fromArray([c.keyword('lipas.ui.assistant.events', 'run-action'), n - 1, 0, action], true));
      res(n - 1);
    }, 200));
  }, action);
  const executed = (i) => page.evaluate((i) => {
    const c = window.cljs.core, k = c.keyword;
    return !!c.get_in(c.deref(window.re_frame.db.app_db), c.PersistentVector.fromArray([k('assistant'), k('messages'), i, k('actions'), 0, k('executed?')], true));
  }, i);
  // another tab (same origin, no app) logs in: this one sees local storage change
  const loginInOtherTab = async () => {
    const valid = await page.evaluate(() => sessionStorage.getItem('__valid'));
    const page2 = await page.context().newPage();
    await page2.goto('https://localhost/favicon.ico');
    await page2.evaluate((v) => localStorage.setItem(':login-data', v), valid);
    await page2.close();
  };
  try {
  await fresh();
  await keepValidLogin();

  // S1: menu link while editing → our dialog; keep editing; Escape; leave
  await openSite();
  ok('S1 edit mode starts', await startEdit());
  ok('S1 unsaved-edits sees the edit', (await st()).unsaved.includes(':sports-site'), (await st()).unsaved);
  await menuTo('Etusivu');
  ok('S1 dialog shown on menu link', await dialogShown());
  const texts = await dialog().innerText();
  ok('S1 fi title', texts.toLowerCase().includes('haluatko poistua tallentamatta?'), texts);
  ok('S1 fi message', texts.includes('Jos poistut nyt, mahdolliset tallentamattomat muutokset menetetään.'));
  ok('S1 fi buttons', texts.includes('JATKA MUOKKAAMISTA') || texts.includes('Jatka muokkaamista'));
  const focused = await page.evaluate(() => document.activeElement && document.activeElement.innerText);
  ok('S1 focus on Keep editing', /jatka muokkaamista/i.test(focused || ''), focused);
  await page.screenshot({ path: SHOTS + 'dialog-fi.png' });
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  ok('S1 dialog closes on Keep editing', await dialogGone());
  let s = await st();
  ok('S1 still on site, still editing', s.path === '/liikuntapaikat/' + SITE && s.editing, s);

  await menuTo('Etusivu');
  ok('S1 dialog again', await dialogShown());
  await page.keyboard.press('Escape');
  ok('S1 Escape closes dialog', await dialogGone());
  s = await st();
  ok('S1 Escape keeps editing', s.path === '/liikuntapaikat/' + SITE && s.editing, s);

  await menuTo('Etusivu');
  ok('S1 dialog a third time', await dialogShown());
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S1 leave → front page', await until(s => s.path === '/etusivu' && s.unsaved === 'nil' && !s.confirmation));
  s = await st();
  ok('S1 edit discarded, map mode reset', !s.editing && s.unsaved === 'nil' && s.mapMode === ':default' && !s.confirmation, s);

  // S2: browser Back while editing: a blocked Back leaves the history as it
  // was, a confirmed one travels back
  await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat'));
  await until(s => s.path === '/liikuntapaikat');
  await openSite();
  ok('S2 edit mode starts', await startEdit());
  const s0 = await st();
  ok('S2 Navigation API index known', typeof s0.idx === 'number', s0);
  await page.evaluate(() => history.back());
  ok('S2 dialog on Back', await dialogShown());
  await sleep(300);
  s = await st();
  ok('S2 back at the site, history unchanged', s.path === '/liikuntapaikat/' + SITE && s.editing && s.idx === s0.idx && s.hlen === s0.hlen, { s0, s });
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  await dialogGone();
  await page.evaluate(() => history.back());
  ok('S2 dialog on Back again', await dialogShown());
  await sleep(300);
  s = await st();
  ok('S2 still no new entries', s.idx === s0.idx && s.hlen === s0.hlen, { s0, s });
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S2 leave → map list', await until(s => s.path === '/liikuntapaikat' && s.unsaved === 'nil' && !s.confirmation));
  s = await st();
  ok('S2 travelled back one entry', s.idx === s0.idx - 1 && s.hlen === s0.hlen && !s.editing && s.mapMode === ':default', { s0, s });
  await page.evaluate(() => history.forward());
  await sleep(1000);
  s = await st();
  ok('S2 Forward after leaving: the site, no dialog', !(await dialogShown(500)) && s.path === '/liikuntapaikat/' + SITE && s.idx === s0.idx, s);

  // S2b: browser Forward while editing
  await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/tilastot'));
  await until(s => s.path === '/tilastot');
  await page.evaluate(() => history.back());
  await until(s => s.path === '/liikuntapaikat/' + SITE);
  await page.locator('button', { hasText: 'edit_icon' }).first().waitFor({ state: 'visible', timeout: 15000 });
  ok('S2b edit mode starts', await startEdit());
  const f0 = await st();
  await page.evaluate(() => history.forward());
  ok('S2b dialog on Forward', await dialogShown());
  await sleep(300);
  s = await st();
  ok('S2b back at the site, history unchanged', s.path === '/liikuntapaikat/' + SITE && s.editing && s.idx === f0.idx && s.hlen === f0.hlen, { f0, s });
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S2b leave → /tilastot', await until(s => s.path === '/tilastot' && s.unsaved === 'nil' && !s.confirmation));
  s = await st();
  ok('S2b travelled forward one entry', s.idx === f0.idx + 1 && s.hlen === f0.hlen, { f0, s });
  await page.evaluate(() => history.back());
  await sleep(1000);
  ok('S2b Back again: the site, no dialog', !(await dialogShown(500)) && (await st()).path === '/liikuntapaikat/' + SITE, await st());

  // S2c: no Navigation API → the v1 fallback (pushes)
  await page.evaluate(() => { window.__nav = Object.getOwnPropertyDescriptor(window, 'navigation'); Object.defineProperty(window, 'navigation', { value: undefined, configurable: true }); });
  await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat'));
  await until(s => s.path === '/liikuntapaikat');
  await openSite();
  ok('S2c edit mode starts', await startEdit());
  const c0 = await st();
  await page.evaluate(() => history.back());
  ok('S2c dialog on Back', await dialogShown());
  await sleep(300);
  s = await st();
  ok('S2c site URL put back (pushed)', s.path === '/liikuntapaikat/' + SITE && s.editing && s.idx === null, { c0, s });
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S2c leave → target', await until(s => s.path !== '/liikuntapaikat/' + SITE && s.unsaved === 'nil' && !s.confirmation), await st());
  await page.evaluate(() => Object.defineProperty(window, 'navigation', window.__nav));
  ok('S2c Navigation API back', (await st()).idx !== null, await st());


  // S11: an internal <a href> clicked while editing
  await openSite();
  ok('S11 edit mode starts', await startEdit());
  await page.evaluate(() => {
    const a = document.createElement('a'); a.href = '/tilastot'; a.id = 'test-link'; a.textContent = 'stats';
    a.style = 'position:fixed;top:5px;left:45%;z-index:99999;background:#fff;padding:4px';
    document.body.appendChild(a);
  });
  await page.click('#test-link');
  ok('S11 dialog on link click', await dialogShown());
  ok('S11 URL unchanged meanwhile', (await st()).path === '/liikuntapaikat/' + SITE, await st());
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  await dialogGone();
  await page.click('#test-link');
  ok('S11 dialog again', await dialogShown());
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S11 leave → /tilastot', await until(s => s.path === '/tilastot' && s.unsaved === 'nil' && !s.confirmation));
  ok('S11 edit discarded', (await st()).unsaved === 'nil', await st());
  await page.evaluate(() => document.getElementById('test-link')?.remove());


  // S5: saving never asks
  await openSite();
  ok('S5 edit mode starts', await startEdit());
  await page.evaluate(() => {
    window.__confs = 0;
    window.__watch = window.setInterval(() => {
      const c = window.cljs.core;
      if (c.get(c.deref(window.re_frame.db.app_db), c.keyword('active-confirmation'))) window.__confs++;
    }, 20);
  });
  await page.getByRole('button', { name: 'Tallenna', exact: true }).click();
  ok('S5 save completes, site shown again', await until(s => !s.editing && s.path === '/liikuntapaikat/' + SITE && s.unsaved === 'nil', 15000), await st());
  await sleep(500);
  const confs = await page.evaluate(() => { window.clearInterval(window.__watch); return window.__confs; });
  ok('S5 no question during the save', confs === 0 && !(await dialogShown(300)), confs);

  const addBtn = page.locator('[aria-label="Lisää liikunta- tai ulkoilupaikka"]').first();
  // S6: a new site — no question before a type is chosen, one after
  await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat'));
  await until(s => s.path === '/liikuntapaikat');
  await addBtn.click();
  ok('S6 add starts', await until(s => s.adding));
  ok('S6 nothing unsaved before a type', (await st()).unsaved === 'nil', await st());
  await menuTo('Etusivu');
  ok('S6 no question without a type', !(await dialogShown(1000)) && (await until(s => s.path === '/etusivu')), await st());
  await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat'));
  await until(s => s.path === '/liikuntapaikat');
  // an add without a type stays open (as before this change)
  ok('S6 untyped add still open on return', (await st()).adding, await st());
  await dispatchEdn('[:lipas.ui.sports-sites.events/select-new-site-type 1340]');
  ok('S6 type chosen counts as unsaved', await until(s => s.unsaved.includes(':new-sports-site')), await st());
  await menuTo('Etusivu');
  ok('S6 question with a type', await dialogShown());
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S6 leave → front page, add discarded', await until(s => s.path === '/etusivu' && s.unsaved === 'nil' && !s.adding && s.newType === 'nil' && !s.confirmation), await st());

  // S7: a new LOI (the add view's other tab)
  await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat'));
  await until(s => s.path === '/liikuntapaikat');
  await addBtn.click();
  await until(s => s.adding);
  await page.getByRole('tab', { name: 'Muu kohde' }).click();
  await sleep(300);
  ok('S7 LOI tab, nothing unsaved before a type', (await st()).unsaved === 'nil' && (await st()).loiMode === ':adding', await st());
  await dispatchEdn('[:lipas.ui.loi.events/edit-loi-field :loi-type "rest-area"]');
  ok('S7 LOI type counts as unsaved', await until(s => s.unsaved.includes(':new-loi')), await st());
  await menuTo('Tilastot');
  ok('S7 question', await dialogShown());
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S7 leave → stats, LOI add discarded', await until(s => s.path === '/tilastot' && s.unsaved === 'nil' && s.loiMode === ':display' && !s.confirmation), await st());

  // S8: editing an existing LOI
  await page.evaluate((loi) => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat/loi/' + loi), LOI);
  await page.locator('[aria-label="Muokkaa"] button').first().waitFor({ state: 'visible', timeout: 15000 });
  await page.locator('[aria-label="Muokkaa"] button').first().click();
  ok('S8 LOI edit counts as unsaved', await until(s => s.unsaved.includes(':loi') && s.loiMode === ':editing'), await st());
  await menuTo('Etusivu');
  ok('S8 question', await dialogShown());
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  await dialogGone();
  ok('S8 keep editing', (await st()).loiMode === ':editing' && (await st()).path.startsWith('/liikuntapaikat/loi/'), await st());
  await menuTo('Etusivu');
  await dialogShown();
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S8 leave → front page, LOI edit ended', await until(s => s.path === '/etusivu' && s.unsaved === 'nil' && s.loiMode === ':display' && !s.confirmation), await st());

  // S14: the assistant's actions go through the same question
  await openSite();
  ok('S14 edit mode starts', await startEdit());
  let mi = await runAction('{:type "navigate-to-view" :view "stats"}');
  ok('S14 navigate action asks', await dialogShown());
  ok('S14 no hard-coded notification', !(await notification()).includes('Sulje ensin'), await notification());
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  await dialogGone();
  await sleep(300);
  s = await st();
  ok('S14 keep: stays, action not run', s.path === '/liikuntapaikat/' + SITE && s.editing && !(await executed(mi)), s);
  mi = await runAction('{:type "navigate-to-view" :view "stats"}');
  await dialogShown();
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S14 leave: action runs once, edit discarded', await until(s => s.path === '/tilastot' && s.unsaved === 'nil' && !s.confirmation), await st());
  ok('S14 action marked executed', await executed(mi));
  ok('S14 no second question', !(await dialogShown(500)));
  await openSite();
  ok('S14 edit mode starts (pan)', await startEdit());
  mi = await runAction('{:type "pan-to-coordinates" :lon 25.47 :lat 65.01 :zoom 14}');
  await sleep(800);
  s = await st();
  ok('S14 pan while editing: no question, still editing', !(await dialogShown(300)) && s.editing && (await executed(mi)), s);
  await dispatchEdn(`[:lipas.ui.map.events/discard-edits-confirmed ${SITE}]`);
  await until(s => s.unsaved === 'nil');
  // the list (and its "+") shows once no LOI is selected (S8 selects one)
  await dispatchEdn('[:lipas.ui.map.events/unselected]');
  await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat'));
  await until(s => s.path === '/liikuntapaikat');
  await addBtn.waitFor({ state: 'visible', timeout: 15000 });
  await addBtn.click();
  ok('S14 empty add form open', await until(s => s.adding && s.unsaved === 'nil'), await st());
  mi = await runAction(`{:type "show-site" :lipas-id ${SITE}}`);
  ok('S14 show-site closes the empty add and shows the site', await until(s => s.path === '/liikuntapaikat/' + SITE && !s.adding), await st());
  ok('S14 site panel visible', await page.locator('button', { hasText: 'edit_icon' }).first().waitFor({ state: 'visible', timeout: 10000 }).then(() => true, () => false));
  ok('S14 no question for an empty add', !(await dialogShown(300)));


  // S15: an external page from code: our question, not the browser's
  await page.route('https://example.com/**', r => r.fulfill({ status: 200, contentType: 'text/html', body: '<h1>external</h1>' }));
  ok('S15 edit mode starts', await startEdit());
  await page.evaluate(() => setTimeout(() => window.lipas.ui.routes.navigate_BANG_('https://example.com/'), 0));
  ok('S15 our dialog', await dialogShown());
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  await dialogGone();
  await sleep(500);
  ok('S15 keep: page stays', page.url().startsWith('https://localhost/liikuntapaikat/') && (await st()).editing);
  await page.evaluate(() => setTimeout(() => window.lipas.ui.routes.navigate_BANG_('https://example.com/'), 0));
  await dialogShown();
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  await page.waitForURL('https://example.com/**', { timeout: 8000 });
  ok('S15 leave: external page, no browser prompt', page.url().startsWith('https://example.com/'));
  await page.unroute('https://example.com/**');
  await page.goto('https://localhost/liikuntapaikat');
  await page.waitForFunction(() => window.lipas && window.lipas.ui && window.lipas.ui.unsaved, null, { timeout: 20000 });
  await sleep(1500);
  ok('S15 back in Lipas, still logged in', (await st()).loggedIn);

  // S13: a LOI's Discard really discards (follow-up 1)
  await page.evaluate((loi) => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat/loi/' + loi), LOI);
  const editBtn = page.locator('[aria-label="Muokkaa"] button').first();
  await editBtn.waitFor({ state: 'visible', timeout: 15000 });
  await editBtn.click();
  await until(s => s.loiMode === ':editing');
  const l0 = await loiState();
  const other = l0.saved === 'planned' ? 'active' : 'planned';
  await dispatchEdn(`[:lipas.ui.loi.events/edit-loi-field :status "${other}"]`);
  await sleep(300);
  ok('S13 field changed in the edit', (await loiState()).editing === other, await loiState());
  await dispatchEdn('[:lipas.ui.loi.events/discard-edits-confirmed]');
  await until(s => s.loiMode === ':display');
  await editBtn.waitFor({ state: 'visible', timeout: 15000 });
  await editBtn.click();
  await until(s => s.loiMode === ':editing');
  const l1 = await loiState();
  ok('S13 Edit after Discard starts from the saved LOI', l1.editing === l0.saved, { l0, l1 });
  await dispatchEdn('[:lipas.ui.loi.events/discard-edits-confirmed]');
  await until(s => s.loiMode === ':display');


  // S17: a failed save returns to the edit without asking (v1 asked there)
  await page.route('**/sports-sites', r => r.request().method() === 'POST'
    ? r.fulfill({ status: 500, contentType: 'application/json', body: '{"error":"boom"}' })
    : r.continue());
  await openSite();
  ok('S17 edit mode starts', await startEdit());
  await page.getByRole('button', { name: 'Tallenna', exact: true }).click();
  ok('S17 back at the site with the edit', await until(s => s.path === '/liikuntapaikat/' + SITE && s.editing && !s.saving, 10000), await st());
  await sleep(800);
  s = await st();
  ok('S17 no leave question', !s.confirmation && !(await dialogShown(300)), s);
  ok('S17 save-failed notification', (await notification()).includes('epäonnistui'), await notification());
  await page.unroute('**/sports-sites');
  await dispatchEdn(`[:lipas.ui.map.events/discard-edits-confirmed ${SITE}]`);
  await until(s => s.unsaved === 'nil');

  // S16a: the token expires before Save (check-token) with an edit open
  await openSite();
  ok('S16a edit mode starts', await startEdit());
  const before = await latest();
  await setToken('expired');
  await page.getByRole('button', { name: 'Tallenna', exact: true }).click();
  ok('S16a login dialog instead of logout', await until(s => s.relogin), await st());
  ok('S16a dialog shown', await dialogShown());
  const title = await dialog().locator('h2').innerText();
  ok('S16a title', /istuntosi on päättynyt/i.test(title), title);
  s = await st();
  ok('S16a still logged in, edit kept, save not in progress', s.loggedIn && s.editing && !s.saving && s.unsaved.includes(':sports-site'), s);
  await page.keyboard.press('Escape');
  await sleep(300);
  ok('S16a Escape does not close it', await dialog().isVisible());
  ok('S16a password focused', await page.evaluate(() => document.activeElement && document.activeElement.id === 'relogin-password'));
  await page.screenshot({ path: SHOTS + 'relogin-fi.png' });
  await page.fill('#relogin-password', 'certainly-not-the-password');
  await dialog().getByRole('button', { name: 'Kirjaudu', exact: true }).click();
  const err = await page.locator('#relogin-password-helper-text').innerText({ timeout: 10000 }).catch(() => '');
  s = await st();
  ok('S16a wrong password: error, dialog stays, still logged in', /ei kelpaa/.test(err) && s.relogin && s.loggedIn && s.editing, { err, s });
  // The password path itself needs the real password: see the .md. Here
  // another tab logs in instead, which resumes the same way.
  await loginInOtherTab();
  ok('S16a dialog closes', await until(s => !s.relogin, 10000), await st());
  ok('S16a the stopped save carries on, site shown again', await until(s => !s.editing && !s.saving && s.path === '/liikuntapaikat/' + SITE && s.unsaved === 'nil', 15000), await st());
  const after = await latest();
  ok('S16a a new revision', after !== before && after !== 'nil', { before, after });

  // S16b: the server refuses the token (401) during Save
  await openSite();
  ok('S16b edit mode starts', await startEdit());
  await setToken('forged');
  await page.getByRole('button', { name: 'Tallenna', exact: true }).click();
  ok('S16b login dialog after the 401', await until(s => s.relogin, 10000), await st());
  s = await st();
  ok('S16b still logged in, edit kept', s.loggedIn && s.editing && !s.saving && s.unsaved.includes(':sports-site'), s);
  await dialogShown();
  await dialog().getByRole('button', { name: /Kirjaudu ulos tallentamatta/i }).click();
  ok('S16b log out without saving → login page', await until(s => !s.loggedIn && s.path === '/kirjaudu' && !s.relogin && s.unsaved === 'nil'), await st());
  ok('S16b login data removed', await page.evaluate(() => localStorage.getItem(':login-data') === null));
  await restoreLogin();
  ok('S16b logged in again', (await st()).loggedIn);

  // S16c: the 15-minute refresh finds the token expired; another tab logs in
  await page.route('**/actions/order-magic-link', r => r.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));
  await openSite();
  ok('S16c edit mode starts', await startEdit());
  await setToken('expired');
  await dispatchEdn('[:lipas.ui.login.events/refresh-login]');
  ok('S16c login dialog', await until(s => s.relogin), await st());
  await dialogShown();
  await dialog().getByRole('button', { name: /Lähetä linkki sähköpostiini/i }).click();
  const ordered = await dialog().locator('p', { hasText: 'tässä välilehdessä' }).waitFor({ state: 'visible', timeout: 5000 }).then(() => true, () => false);
  ok('S16c login link ordered, the dialog says this tab carries on', ordered);
  const page2 = await page.context().newPage();
  await page2.goto('https://localhost/favicon.ico');
  await page2.evaluate(() => localStorage.removeItem(':login-data'));
  await sleep(500);
  ok('S16c another tab logging out: dialog stays', (await st()).relogin);
  const valid = await page.evaluate(() => sessionStorage.getItem('__valid'));
  await page2.evaluate((v) => localStorage.setItem(':login-data', v), valid);
  ok('S16c another tab logging in: dialog closes', await until(s => !s.relogin, 5000), await st());
  await page2.close();
  s = await st();
  ok('S16c logged in, edit still open', s.loggedIn && s.editing && s.unsaved.includes(':sports-site') && s.path === '/liikuntapaikat/' + SITE, s);
  ok('S16c dialog gone', await dialogGone());
  await page.unroute('**/actions/order-magic-link');
  await dispatchEdn(`[:lipas.ui.map.events/discard-edits-confirmed ${SITE}]`);
  await until(s => s.unsaved === 'nil');

  // S16d: no edits → logged out as before, now with the notification
  await setToken('expired');
  await dispatchEdn('[:lipas.ui.login.events/refresh-login]');
  ok('S16d logged out to the login page', await until(s => !s.loggedIn && s.path === '/kirjaudu' && !s.relogin), await st());
  const n = await notification();
  ok('S16d says the session ended', n.includes('Istuntosi on päättynyt'), n);
  await restoreLogin();
  ok('S16d logged in again', (await st()).loggedIn);

  // S18–S21: the review's fixes (2026-12-06)
  const editing = () => page.evaluate((site) => {
    const c = window.cljs.core, k = c.keyword;
    return c.pr_str(c.get_in(c.deref(window.re_frame.db.app_db), c.PersistentVector.fromArray([k('sports-sites'), site, k('editing')], true)));
  }, SITE);
  const editingAt = (path) => page.evaluate(([site, path]) => {
    const c = window.cljs.core, k = c.keyword;
    return c.pr_str(c.get_in(c.deref(window.re_frame.db.app_db), c.PersistentVector.fromArray([k('sports-sites'), site, k('editing'), ...path.map(x => k(x))], true)));
  }, [SITE, path]);

  // S18a: a PTV service created after the edit closed doesn't reopen it
  await openSite();
  await dispatchEdn(`[:lipas.ui.lazy/load-then :ptv [:lipas.ui.ptv.events/create-ptv-service-success "test-org" "test-id" [] ${SITE} {:id "new-service-id"}]]`);
  await sleep(800);
  s = await st();
  ok('S18a no edit open: none made, nothing unsaved', (await editing()) === 'nil' && s.unsaved === 'nil', { e: await editing(), s });
  ok('S18a edit mode starts', await startEdit());
  await dispatchEdn(`[:lipas.ui.lazy/load-then :ptv [:lipas.ui.ptv.events/create-ptv-service-success "test-org" "test-id" [] ${SITE} {:id "new-service-id"}]]`);
  await sleep(800);
  const ids = await editingAt(['ptv', 'service-ids']);
  ok('S18a edit open: the service joins it', ids.includes('new-service-id'), ids);
  await dispatchEdn(`[:lipas.ui.map.events/discard-edits-confirmed ${SITE}]`);
  await until(s => s.unsaved === 'nil');

  // S18b: an address found after the edit closed doesn't reopen it
  const geo = '{:features [{:properties {:name "Testikatu 1" :postalcode "00100" :locality "Helsinki" :localadmin "Helsinki"}}]}';
  await dispatchEdn(`[:lipas.ui.map.events/populate-address-with-reverse-geocoding-results ${SITE} [] ${geo}]`);
  await sleep(800);
  s = await st();
  ok('S18b no edit open: none made, nothing unsaved', (await editing()) === 'nil' && s.unsaved === 'nil', { e: await editing(), s });
  ok('S18b edit mode starts', await startEdit());
  await dispatchEdn(`[:lipas.ui.map.events/populate-address-with-reverse-geocoding-results ${SITE} [] ${geo}]`);
  await sleep(800);
  const addr = await editingAt(['location', 'address']);
  ok('S18b edit open: the address fills in', addr === '"Testikatu 1"', addr);
  await dispatchEdn(`[:lipas.ui.map.events/discard-edits-confirmed ${SITE}]`);
  await until(s => s.unsaved === 'nil');

  // S19: a stopped name check leaves a save in flight alone
  await dispatchEdn('[:lipas.ui.map.events/unselected]');
  await page.evaluate((loi) => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat/loi/' + loi), LOI);
  const loiEdit = page.locator('[aria-label="Muokkaa"] button').first();
  await loiEdit.waitFor({ state: 'visible', timeout: 15000 });
  await until(s => s.loiMode === ':display' && s.path.startsWith('/liikuntapaikat/loi/'));
  await sleep(500);
  await loiEdit.click();
  ok('S19 LOI edit open', await until(s => s.loiMode === ':editing' && s.unsaved.includes(':loi')), await st());
  await page.evaluate(() => {
    const c = window.cljs.core, k = c.keyword, db = window.re_frame.db.app_db;
    c.reset_BANG_(db, c.assoc_in(c.deref(db), c.PersistentVector.fromArray([k('sports-sites'), k('save-in-progress?')], true), true));
  });
  await setToken('expired');
  await dispatchEdn('[:lipas.ui.sports-sites.events/check-sports-site-name]');
  ok('S19 login dialog (the LOI edit)', await until(s => s.relogin), await st());
  ok('S19 the save in flight stays in flight', (await st()).saving, await st());

  // S20: a failed login-link order shows in the dialog
  await page.route('**/actions/order-magic-link', r => r.fulfill({ status: 500, contentType: 'application/json', body: '{}' }));
  await dialogShown();
  await dialog().getByRole('button', { name: /Lähetä linkki sähköpostiini/i }).click();
  const linkErr = await dialog().locator('p', { hasText: /virhe|error/i }).first().waitFor({ state: 'visible', timeout: 5000 }).then(() => true, () => false);
  ok('S20 failed link order says so', linkErr, await dialog().innerText());
  await page.unroute('**/actions/order-magic-link');
  await dialog().getByRole('button', { name: /Kirjaudu ulos tallentamatta/i }).click();
  ok('S19/S20 logged out', await until(s => !s.loggedIn && s.path === '/kirjaudu'), await st());

  // S21: an expired login left in storage while logged out is cleared on a stopped event
  await setToken('expired');
  await dispatchEdn('[:lipas.ui.sports-sites.events/check-sports-site-name]');
  await sleep(1000);
  ok('S21 stale login data cleared', await page.evaluate(() => localStorage.getItem(':login-data') === null));
  await restoreLogin();
  ok('S21 logged in again', (await st()).loggedIn);

  // S10: Swedish and English wording
  for (const [loc, title, msg, keep, leave, rTitle, rMsg, rLogout] of [
    ['se', 'Vill du lämna utan att spara?', 'Om du lämnar nu går eventuella osparade ändringar förlorade.', 'Fortsätt redigera', 'Lämna utan att spara',
     'Din session har avslutats', 'Logga in igen för att fortsätta. Eventuella osparade ändringar finns kvar.', 'Logga ut utan att spara'],
    ['en', 'Leave without saving?', 'If you leave now, any unsaved changes will be lost.', 'Keep editing', 'Leave without saving',
     'Your session has ended', 'Log in again to continue. Any unsaved changes will be kept.', 'Log out without saving']]) {
    await dispatchEdn(`[:lipas.ui.events/set-translator :${loc}]`);
    await sleep(1500);
    await openSite();
    await startEdit();
    await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/etusivu'));
    ok(`S10 ${loc} question`, await dialogShown());
    const t = (await dialog().innerText()).toLowerCase();
    ok(`S10 ${loc} texts`, [title, msg, keep, leave].every(x => t.includes(x.toLowerCase())), t);
    await page.screenshot({ path: SHOTS + `dialog-${loc}.png` });
    await dialog().getByRole('button', { name: new RegExp(leave, 'i') }).click();
    ok(`S10 ${loc} leave`, await until(s => s.path === '/etusivu' && s.unsaved === 'nil' && !s.confirmation), await st());
    // S16e: the session's login dialog
    await openSite();
    await startEdit();
    await setToken('expired');
    await dispatchEdn('[:lipas.ui.login.events/refresh-login]');
    ok(`S16e ${loc} login dialog`, await dialogShown());
    const r = (await dialog().innerText()).toLowerCase();
    ok(`S16e ${loc} texts`, [rTitle, rMsg, rLogout].every(x => r.includes(x.toLowerCase())), r);
    await page.screenshot({ path: SHOTS + `relogin-${loc}.png` });
    await loginInOtherTab();
    ok(`S16e ${loc} resumed`, await until(s => !s.relogin && s.editing), await st());
    await dispatchEdn(`[:lipas.ui.map.events/discard-edits-confirmed ${SITE}]`);
    await until(s => s.unsaved === 'nil');
  }
  await dispatchEdn('[:lipas.ui.events/set-translator :fi]');
  await sleep(800);

  // S12: exiting impersonation while editing
  const exitBtn = page.getByRole('button', { name: /Palaa omille tunnuksille/i });
  if (!(await exitBtn.isVisible())) {
    await dispatchEdn('[:lipas.ui.login.events/impersonate "' + IMPERSONATE + '"]');
    await exitBtn.waitFor({ state: 'visible', timeout: 10000 });
  }
  const banner = await page.evaluate(() => document.body.innerText.slice(0, 300));
  log.push('banner: ' + banner.split('\n').slice(0, 3).join(' | '));
  // the impersonated user may not be allowed to edit this site: open the
  // edit session the way the Edit button does
  await page.evaluate((site) => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat/' + site), SITE);
  await until(s => s.path === '/liikuntapaikat/' + SITE);
  await sleep(2500);
  await dispatchEdn('[:lipas.ui.map.events/edit-site ' + SITE + ' "Point" true false false]');
  ok('S12 edit while impersonating', await until(s => s.editing && s.unsaved.includes(':sports-site')), await st());
  await exitBtn.click();
  ok('S12 question on exit', await dialogShown());
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  await dialogGone();
  ok('S12 keep editing keeps impersonating', (await st()).editing && (await exitBtn.isVisible()), await st());
  await exitBtn.click();
  await dialogShown();
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S12 leave exits impersonation → /admin', await until(s => s.path === '/admin' && s.unsaved === 'nil' && s.loggedIn && !s.confirmation, 10000), await st());
  // S9: logout while editing
  await openSite();
  ok('S9 edit mode starts', await startEdit());
  await page.getByRole('button', { name: 'Avaa käyttäjävalikko' }).click();
  await page.locator('#account-menu-item-logout').click();
  ok('S9 question on logout', await dialogShown());
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  await dialogGone();
  ok('S9 keep editing keeps the session', (await st()).loggedIn && (await st()).editing, await st());
  await page.getByRole('button', { name: 'Avaa käyttäjävalikko' }).click();
  await page.locator('#account-menu-item-logout').click();
  await dialogShown();
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S9 leave logs out', await until(s => !s.loggedIn && s.path === '/kirjaudu' && s.unsaved === 'nil' && !s.confirmation), await st());

  } catch (e) { log.push('ERROR ' + e.message.split('\n')[0]); }
  return log.join('\n');
}
