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
  try {
  await fresh();

  // S1: menu link while editing → our dialog; keep editing; Escape; leave
  await openSite();
  ok('S1 edit mode starts', await startEdit());
  ok('S1 unsaved-edits sees the edit', (await st()).unsaved.includes(':sports-site'), (await st()).unsaved);
  await menuTo('Etusivu');
  ok('S1 dialog shown on menu link', await dialogShown());
  const texts = await dialog().innerText();
  ok('S1 fi title', texts.toLowerCase().includes('haluatko poistua tallentamatta?'), texts);
  ok('S1 fi message', texts.includes('Sinulla on tallentamattomia muutoksia. Jos poistut nyt, muutokset menetetään.'));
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

  // S2: browser Back while editing
  await page.evaluate(() => window.lipas.ui.routes.navigate_BANG_('/liikuntapaikat'));
  await until(s => s.path === '/liikuntapaikat');
  await openSite();
  ok('S2 edit mode starts', await startEdit());
  await page.goBack();
  ok('S2 dialog on Back', await dialogShown());
  s = await st();
  ok('S2 URL restored, still editing', s.path === '/liikuntapaikat/' + SITE && s.editing, { ...s, href: page.url() });
  await dialog().getByRole('button', { name: /Jatka muokkaamista/i }).click();
  await dialogGone();
  await page.goBack();
  ok('S2 dialog on Back again', await dialogShown());
  await dialog().getByRole('button', { name: /Poistu tallentamatta/i }).click();
  ok('S2 leave → map list', await until(s => s.path === '/liikuntapaikat' && s.unsaved === 'nil' && !s.confirmation));
  s = await st();
  ok('S2 edit discarded', !s.editing && s.unsaved === 'nil' && s.mapMode === ':default', s);
  await page.goBack();
  await sleep(800);
  ok('S2 Back after leaving: no dialog, site shown', !(await dialogShown(800)) && (await st()).path === '/liikuntapaikat/' + SITE, await st());

  // S11: an internal <a href> clicked while editing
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

  // S10: Swedish and English wording
  for (const [loc, title, msg, keep, leave] of [
    ['se', 'Vill du lämna utan att spara?', 'Du har osparade ändringar. Om du lämnar nu går de förlorade.', 'Fortsätt redigera', 'Lämna utan att spara'],
    ['en', 'Leave without saving?', 'You have unsaved changes. If you leave now, they will be lost.', 'Keep editing', 'Leave without saving']]) {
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
