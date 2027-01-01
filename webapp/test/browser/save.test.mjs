// Saves sites in a real browser and compares what was stored before and
// after. Runs against lipas.e2e.server (made-up data, see
// dev/lipas/e2e/server.clj), which must be up:
//
//   clojure -M:frontend:dev -m shadow.cljs.devtools.cli release app
//   clojure -M:dev -m lipas.e2e.server
//   npm run test:browser
import test, { before, beforeEach, after, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { chromium } from 'playwright';

const BASE = process.env.BASE_URL ?? 'http://127.0.0.1:3450';
const USER = 'browser-test';
const PASSWORD = 'browser-test-password';
const UNDECLARED = 'height-m';

const DESKTOP = { viewport: { width: 1400, height: 900 } };
const WIDE = { viewport: { width: 1600, height: 900 } };
const PHONE = { viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true };


let browser, state, sites;
let page, errors, touch;

const getJson = async (path) => {
  const resp = await fetch(BASE + path);
  assert.equal(resp.status, 200, path);
  return resp.json();
};
const stored = (id) => getJson(`/e2e/document/${id}`);

async function newPage(device = DESKTOP) {
  const context = await browser.newContext({ ...device, locale: 'fi-FI', storageState: state });
  page = await context.newPage();
  page.setDefaultTimeout(5000);
  errors = [];
  touch = device.hasTouch;
  page.on('pageerror', (e) => errors.push(e.message));
  // Nothing leaves this machine: no tiles, fonts or statistics.
  await context.route((url) => url.origin !== new URL(BASE).origin, (r) => r.abort());
  return page;
}

before(async () => {
  sites = await getJson('/e2e/sites');
  browser = await chromium.launch();
  await newPage();
  await page.goto(BASE + '/kirjaudu');
  await page.locator('input[type=text]:visible').first().fill(USER);
  await page.locator('input[type=password]').fill(PASSWORD);
  await page.locator('button:visible', { hasText: /^Kirjaudu/i }).last().click();
  await page.waitForURL('**/profiili');
  state = await page.context().storageState();
});
// Every test starts from the same sites, so one can't hide another's fault.
beforeEach(async () => {
  assert.equal((await fetch(BASE + '/e2e/reset', { method: 'POST' })).status, 200);
});
afterEach(async () => {
  await page?.context().close();
});
after(async () => {
  await browser?.close();
});

const button = (icon) => page.locator('button:visible', { hasText: new RegExp(`${icon}$`) }).first();
const field = (label) => page.getByLabel(label, { exact: true }).locator('visible=true').first();
// A phone has no mouse: a click there would hover too, and open tooltips.
const press = (locator) => (touch ? locator.tap() : locator.click());
const tab = (name) => page.getByRole('tab', { name, exact: true }).click();

// Types into a field and lets it draw before the next step. Leaving a number
// field writes back the value it last drew, so going on within the same frame,
// which no person does, would undo the change.
async function fill(label, value) {
  await field(label).fill(value);
  await page.evaluate(() => new Promise((done) => {
    requestAnimationFrame(() => requestAnimationFrame(done));
  }));
}

async function chooseType(label, name) {
  await field(label).fill(name);
  await page.getByRole('option', { name, exact: true }).click();
}

// Material UI's selects have no accessible name, so go by the visible label.
async function select(label, option) {
  await page.locator('.MuiFormControl-root:visible', { hasText: label })
    .locator('[role=combobox]').first().click();
  await page.getByRole('option', { name: option, exact: true }).click();
}

async function openForEdit(name) {
  await page.goto(`${BASE}/liikuntapaikat/${sites[name]}`);
  await press(button('edit_icon'));
}

// Clicks Save and waits until the backend has stored it.
async function save(click = () => press(button('save_icon'))) {
  const [resp] = await Promise.all([
    page.waitForResponse((r) => new URL(r.url()).pathname === '/api/sports-sites' && r.request().method() === 'POST'),
    click(),
  ]);
  assert.equal(resp.status(), 201);
  return resp.json();
}

const major = (renovation) => renovation.type === 'major-renovation';

// What a save is meant to add or change besides the edit itself.
function comparable(doc) {
  const { 'event-date': _e, 'search-meta': _s, 'renovation-years': years = [], renovations = [], ...rest } =
    structuredClone(doc);
  delete rest.properties?.[UNDECLARED]; // goes on save by design, see below
  for (const f of rest.location.geometries.features) {
    delete f.id; // given to features that had none
    if (f.properties && !Object.keys(f.properties).length) delete f.properties;
  }
  return {
    ...rest,
    // the years move into :renovations, the source of truth
    renovated: [...new Set([...years, ...renovations.filter(major).map((r) => r.year)])].sort(),
    maintained: renovations.filter((r) => !major(r)),
  };
}

async function assertOnlyChanged(name, before, change) {
  assert.ok(Object.keys(before.document.properties).some((k) => k !== UNDECLARED), 'the site has properties to lose');
  const { revisions, document } = await stored(sites[name]);
  assert.equal(revisions, before.revisions + 1, 'one new revision');
  const expected = comparable(before.document);
  change(expected);
  assert.deepEqual(comparable(document), expected);
  assert.ok(!(UNDECLARED in document.properties), 'undeclared property is dropped');
  assert.deepEqual(errors, []);
}

for (const [deviceName, device] of [['desktop', DESKTOP], ['phone', PHONE]]) {
  for (const name of ['Selaintesti kenttä', 'Selaintesti uimahalli', 'Selaintesti reitti',
    'Selaintesti pyöräily', 'Selaintesti melontareitti',
    'Selaintesti melontakeskus', 'Selaintesti alue']) {
    test(`${deviceName}: editing one field of "${name}" changes nothing else`, async () => {
      await newPage(device);
      const before = await stored(sites[name]);
      await openForEdit(name);
      const marketingName = `Muutettu ${deviceName}`;
      await fill('Markkinointinimi', marketingName);
      await save();
      await assertOnlyChanged(name, before, (d) => { d['marketing-name'] = marketingName; });
    });
  }
}

test('a second save in the same session changes nothing else either', async () => {
  const name = 'Selaintesti kenttä';
  await newPage();
  await openForEdit(name);
  await fill('Markkinointinimi', 'Ensimmäinen');
  await save();
  const before = await stored(sites[name]);
  await button('edit_icon').click();
  await fill('Markkinointinimi', 'Toinen');
  await save();
  await assertOnlyChanged(name, before, (d) => { d['marketing-name'] = 'Toinen'; });
});

test('editing one property changes nothing else', async () => {
  const name = 'Selaintesti kenttä';
  await newPage();
  const before = await stored(sites[name]);
  await openForEdit(name);
  await tab('Lisätiedot');
  await fill('Kentän leveys m', '20');
  await save();
  await assertOnlyChanged(name, before, (d) => { d.properties['field-width-m'] = 20; });
});

test('adding a renovation shows it and changes nothing else', async () => {
  const name = 'Selaintesti alue';
  await newPage();
  const before = await stored(sites[name]);
  await openForEdit(name);
  await button('Lisää toimenpide').click();
  await fill('Vuosi', '2020');
  await page.getByRole('option', { name: '2020', exact: true }).click();
  await select('Toimenpiteen tyyppi', 'Perusparannus');
  await page.getByRole('dialog').getByRole('button', { name: 'Ok', exact: true }).click();
  await page.getByText('2020 – Perusparannus').waitFor();
  await save();
  await assertOnlyChanged(name, before, (d) => { d.renovated = [2020]; });
});

test('changing the type keeps the properties the new type declares', async () => {
  const name = 'Selaintesti tyypinvaihto';
  await newPage();
  const before = await stored(sites[name]);
  await openForEdit(name);
  await chooseType('Liikuntapaikkatyyppi *', 'Kuntosali');
  await save();
  await assertOnlyChanged(name, before, (d) => {
    d.type = { 'type-code': 2120 };
    delete d.properties['pool-water-area-m2']; // a gym doesn't have it
  });
});

test('a long list keeps its order', async () => {
  const name = 'Selaintesti monta allasta';
  await newPage();
  const before = await stored(sites[name]);
  await openForEdit(name);
  await fill('Markkinointinimi', 'Muutettu');
  await save();
  await assertOnlyChanged(name, before, (d) => { d['marketing-name'] = 'Muutettu'; });
});

// `meanwhile` happens between the search and opening the row.
async function openForQuickEdit(name, meanwhile = () => {}) {
  await newPage(WIDE);
  await page.goto(BASE + '/liikuntapaikat');
  await page.getByLabel('Näytä hakutulokset taulukossa').click();
  await page.locator('tr', { hasText: name }).waitFor();
  await meanwhile();
  const loaded = page.waitForResponse((r) => r.url().endsWith(`/api/sports-sites/${sites[name]}`));
  await page.locator('tr', { hasText: name }).locator('button', { hasText: /edit$/ }).click();
  await loaded;
  const row = page.locator('tr', { has: page.locator('button', { hasText: /^save$/ }) });
  return { row, saveRow: () => save(() => row.locator('button', { hasText: /^save$/ }).click()) };
}

test('quick edit in the results table changes only the edited cell', async () => {
  const name = 'Selaintesti pikamuokkaus';
  const before = await stored(sites[name]);
  const { row, saveRow } = await openForQuickEdit(name);
  await row.locator('input[type=text]').first().fill('Selaintesti pikamuokattu');
  await saveRow();
  const { document } = await stored(sites[name]);
  assert.deepEqual(document['renovation-years'], before.document['renovation-years']); // not repeated
  await assertOnlyChanged(name, before, (d) => { d.name = 'Selaintesti pikamuokattu'; });
});

test('a renovation year removed in quick edit stays removed', async () => {
  const name = 'Selaintesti vuodet';
  const before = await stored(sites[name]);
  const { row, saveRow } = await openForQuickEdit(name);
  await select('Valitse tietokentät', /^Perus.?korjaus.?vuodet$/); // shows the column
  await page.keyboard.press('Escape');
  await row.locator('[role=combobox]', { hasText: '2015, 2001' }).click();
  await page.getByRole('option', { name: '2001', exact: true }).click();
  await page.keyboard.press('Escape');
  await saveRow();
  const { document } = await stored(sites[name]);
  // other work done in 2001 is still there
  assert.deepEqual(document.renovations, [
    { year: 2001, type: 'other-maintenance' }, { year: 2015, type: 'major-renovation' },
  ]);
  const shown = await getJson(`/api/sports-sites/${sites[name]}`);
  assert.deepEqual(shown['renovation-years'], [2015]);
  await assertOnlyChanged(name, before, (d) => { d.renovated = [2015]; });
});

// Edits the site in another window, as someone else would.
async function inAnotherWindow(name, edit) {
  const mine = page;
  page = await mine.context().newPage();
  await openForEdit(name);
  await edit();
  await save();
  await page.close();
  page = mine;
}

test('quick edit keeps what others have changed since the search', async () => {
  const name = 'Selaintesti vuodet';
  const { row, saveRow } = await openForQuickEdit(name, () => inAnotherWindow(name, async () => {
    await button('Lisää toimenpide').click();
    await fill('Vuosi', '2020');
    await page.getByRole('option', { name: '2020', exact: true }).click();
    await select('Toimenpiteen tyyppi', 'Perusparannus');
    await page.getByRole('dialog').getByRole('button', { name: 'Ok', exact: true }).click();
  }));
  const before = await stored(sites[name]);
  assert.ok(before.document.renovations.some((r) => r.year === 2020));
  await row.locator('input[type=text]').first().fill('Selaintesti vuodet 2');
  await saveRow();
  await assertOnlyChanged(name, before, (d) => { d.name = 'Selaintesti vuodet 2'; });
});

test("quick edit can't be saved on top of an old copy of the site", async () => {
  const name = 'Selaintesti pikamuokkaus';
  // The first edit leaves a copy of the site in the interface's memory.
  const first = await openForQuickEdit(name);
  await first.row.locator('input[type=text]').first().fill(`${name} 1`);
  await first.saveRow();
  await inAnotherWindow(name, () => fill('Markkinointinimi', 'Toisen muutos'));
  const before = await stored(sites[name]);

  const url = `**/api/sports-sites/${sites[name]}`;
  const row = page.locator('tr', { has: page.locator('button', { hasText: /^save$/ }) });
  const saveButton = row.locator('button', { hasText: /^save$/ });
  const disabledSave = row.locator('button:disabled', { hasText: /^save$/ });
  const edit = () => page.locator('tr', { hasText: `${name} 1` })
    .locator('button', { hasText: /edit$/ }).click();

  // Loading fails: the row can't be saved.
  await page.route(url, (r) => r.abort());
  const failed = page.waitForEvent('requestfailed', (r) => r.url().endsWith(`/${sites[name]}`));
  await edit();
  await failed;
  await row.locator('input[type=text]').first().fill(`${name} 2`);
  await disabledSave.waitFor();
  await row.locator('button', { hasText: /^undo$/ }).click();
  await page.unroute(url);

  // Loading is slow: it can be saved once it's done.
  let load;
  const loading = new Promise((resolve) => { load = resolve; });
  await page.route(url, async (r) => { await loading; await r.continue(); });
  await edit();
  await row.locator('input[type=text]').first().fill(`${name} 2`);
  await disabledSave.waitFor();
  load();
  await save(() => saveButton.click()); // waits until the button is enabled
  await assertOnlyChanged(name, before, (d) => { d.name = `${name} 2`; });
});

for (const [deviceName, device] of [['desktop', DESKTOP], ['phone', PHONE]]) {
  test(`${deviceName}: scrolling the table sideways doesn't disturb quick edit`, async () => {
    const name = 'Selaintesti pikamuokkaus';
    await newPage(device);
    await page.goto(BASE + '/liikuntapaikat');
    if (touch) await page.locator('button[aria-label="Hae"]').tap(); // the search starts folded
    await press(page.getByLabel('Näytä hakutulokset taulukossa'));
    await page.locator('tr', { hasText: name }).waitFor();
    for (const column of ['Markkinointinimi', 'Katuosoite', 'Web-sivu', 'Nimi englanniksi', 'Puhelinnumero']) {
      await select('Valitse tietokentät', column);
      await page.keyboard.press('Escape');
    }
    await inAnotherWindow(name, () => fill('Markkinointinimi', 'Toisen muutos'));
    const before = await stored(sites[name]);

    const row = page.locator('tr', { has: page.locator('button', { hasText: /^save$/ }) });
    const nameField = row.locator('input[type=text]:visible').first();
    const bar = page.locator('.floating-scrollbar');
    const tableLeft = () => page.locator('table').evaluate((el) => el.parentElement.scrollLeft);
    const scroll = async (left) => {
      await bar.evaluate((el, to) => { el.scrollLeft = to; }, left);
      await page.waitForTimeout(100);
      assert.equal(await tableLeft(), left);
    };

    let load;
    const loading = new Promise((resolve) => { load = resolve; });
    await page.route(`**/api/sports-sites/${sites[name]}`, async (r) => { await loading; await r.continue(); });
    await press(page.locator('tr', { hasText: name }).locator('button', { hasText: /edit$/ }));
    await nameField.fill(`${name} 2`);
    await scroll(100);
    await row.locator('button:disabled', { hasText: /^save$/ }).waitFor();
    load();
    await row.locator('button:enabled', { hasText: /^save$/ }).waitFor();
    await scroll(50);
    assert.equal(await nameField.inputValue(), `${name} 2`);
    await save(() => press(row.locator('button', { hasText: /^save$/ })));
    await assertOnlyChanged(name, before, (d) => { d.name = `${name} 2`; });
  });
}

test("quick edit can't be saved while an earlier save of the row is running", async () => {
  const name = 'Selaintesti pikamuokkaus';
  const { row, saveRow } = await openForQuickEdit(name);
  const saveButton = row.locator('button', { hasText: /^save$/ });
  await select('Valitse tietokentät', 'Markkinointinimi'); // shows the column
  await page.keyboard.press('Escape');
  await row.locator('input[type=text]').first().fill(`${name} 1`);

  // The first save is held back, so the row's next fetch returns the old copy.
  let store;
  const storing = new Promise((resolve) => { store = resolve; });
  await page.route('**/api/sports-sites', async (r) => { await storing; await r.continue(); });
  const saved = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/api/sports-sites'));
  await saveButton.click();
  const loaded = page.waitForResponse((r) => r.url().endsWith(`/api/sports-sites/${sites[name]}`));
  await page.locator('tr', { hasText: name }).locator('button', { hasText: /edit$/ }).click();
  await loaded;
  await page.waitForTimeout(300); // the fetched copy is taken in and drawn
  assert.ok(await saveButton.isDisabled());

  store();
  assert.equal((await saved).status(), 201);
  const before = await stored(sites[name]);
  assert.equal(before.document.name, `${name} 1`);
  await row.locator('input[type=text]:visible').nth(1).fill('Toinen muutos');
  await saveRow();
  await assertOnlyChanged(name, before, (d) => { d['marketing-name'] = 'Toinen muutos'; });
});

test('changing the type in quick edit keeps the properties the new type declares', async () => {
  const name = 'Selaintesti pikatyyppi';
  const before = await stored(sites[name]);
  const { row, saveRow } = await openForQuickEdit(name);
  await row.locator('[role=combobox]', { hasText: 'Uimahalli' }).click();
  await page.getByRole('option', { name: 'Kuntosali', exact: true }).click();
  await saveRow();
  await assertOnlyChanged(name, before, (d) => {
    d.type = { 'type-code': 2120 };
    delete d.properties['pool-water-area-m2'];
  });
});

test('a new site is stored as filled in', async () => {
  await newPage();
  await page.goto(BASE + '/liikuntapaikat');
  await page.getByLabel('Lisää liikunta- tai ulkoilupaikka').first().click();
  await chooseType('Liikuntapaikkatyyppi', 'Pallokenttä');
  await page.getByRole('button', { name: 'OK', exact: true }).click();
  const add = button('Lisää kartalle');
  for (let i = 0; i < 20 && await add.isDisabled(); i++) {
    await page.locator('button.ol-zoom-in').click();
    await page.waitForTimeout(300); // the zoom is animated
  }
  await add.click();
  await page.waitForTimeout(500); // the map takes a moment to start drawing
  await page.mouse.click(1000, 500);
  await button('Valmis').click();
  await fill('Nimi suomeksi *', 'Selaintesti uusi');
  await select('Omistaja *', 'Kunta');
  await select('Ylläpitäjä *', 'Kunta / tekninen toimi');
  await fill('Katuosoite *', 'Testikatu 2');
  await fill('Postinumero *', '91900');
  await fill('Kunta *', 'Liminka');
  await page.getByRole('option', { name: 'Liminka', exact: true }).click();
  await tab('Lisätiedot');
  await fill('Kentän leveys m', '20');
  await fill('Kentän pituus m', '40');
  await field('Valaistus').click();
  const { 'lipas-id': id } = await save();
  const { revisions, document } = await stored(id);
  const { location, 'event-date': _e, 'search-meta': _s, 'lipas-id': _i, ...rest } = document;
  assert.equal(revisions, 1);
  assert.deepEqual(rest, {
    status: 'active',
    name: 'Selaintesti uusi',
    owner: 'city',
    admin: 'city-technical-services',
    type: { 'type-code': 1340 },
    properties: { 'field-width-m': 20, 'field-length-m': 40, 'ligthing?': true },
  });
  assert.equal(location.address, 'Testikatu 2');
  assert.equal(location['postal-code'], '91900');
  assert.deepEqual(location.city, { 'city-code': 425 });
  assert.equal(location.geometries.features.length, 1);
  assert.equal(location.geometries.features[0].geometry.type, 'Point');
  assert.deepEqual(errors, []);
});

// The results table in its scrolling container, and how far it can go.
const table = () => page.locator('table').evaluate((el) => {
  const box = el.parentElement;
  const { top, bottom, left, right } = box.getBoundingClientRect();
  const header = [...el.querySelectorAll('th')].filter((th) => th.offsetWidth).at(-1);
  return {
    left: box.scrollLeft,
    end: box.scrollWidth - box.clientWidth,
    lastColumnHidden: Math.round(header.getBoundingClientRect().right - right),
    // somewhere on the part of the table that is on screen
    x: (left + right) / 2,
    y: (Math.max(top, 0) + Math.min(bottom, window.innerHeight)) / 2,
  };
});

// Draws a finger from right to left: slowly, or as a flick that lets go at
// full speed, so that the table goes on by itself.
async function swipe(cdp, x, y, step) {
  const touchPoints = (px) => [{ x: px, y }];
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: touchPoints(x) });
  for (let px = x; px >= x - 200; px -= step) {
    await cdp.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: touchPoints(px) });
    await page.waitForTimeout(16);
  }
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
}

// Swipes or turns the wheel until the table is at its end or has had plenty
// of chances to get there. Returns how far it jumped back on the way.
async function scrollTableToEnd(swipeStep) {
  await page.locator('table').evaluate((el) => {
    const box = el.parentElement;
    box.scrollIntoView({ block: 'center' });
    window.jumpedBack = 0;
    let last = box.scrollLeft;
    const look = () => {
      window.jumpedBack = Math.max(window.jumpedBack, last - box.scrollLeft);
      last = box.scrollLeft;
      window.looking = requestAnimationFrame(look);
    };
    look();
  });
  const cdp = await page.context().newCDPSession(page);
  for (let i = 0; i < 20; i++) {
    const { left, end, x, y } = await table();
    if (end - left <= 1) break;
    if (touch) {
      await swipe(cdp, x + 100, y, swipeStep);
    } else {
      await page.mouse.move(x, y);
      await page.mouse.wheel(200, 0);
    }
    await page.waitForTimeout(100);
  }
  await page.waitForTimeout(300); // time to jump back
  return page.evaluate(() => { cancelAnimationFrame(window.looking); return window.jumpedBack; });
}

// Records what the page's observers are watching.
function recordObservers() {
  const watched = new Map();
  for (const name of ['ResizeObserver', 'MutationObserver']) {
    window[name] = class extends window[name] {
      observe(el, ...args) {
        watched.set(this, (watched.get(this) ?? new Set()).add(el));
        return super.observe(el, ...args);
      }
      unobserve(el) {
        watched.get(this)?.delete(el);
        return super.unobserve(el);
      }
      disconnect() {
        watched.delete(this);
        return super.disconnect();
      }
    };
  }
  window.watchedTables = ({ gone }) => [...watched.values()].flatMap((els) => [...els])
    .filter((el) => el.isConnected !== gone && (gone ? el.matches?.('table, :has(table)') : el.matches?.('table')))
    .length;
}

const openTable = () => press(page.getByLabel('Näytä hakutulokset taulukossa'));
const resultsTab = (name) => press(page.getByRole('tab', { name }));

// Ways to get the table drawn while a search is running: what to do before
// the search starts, and what draws the table.
const draws = {
  'opened': [async () => {}, openTable],
  'returned to from the other tab': [
    async () => { await openTable(); await page.locator('table').waitFor(); await resultsTab(/^Muut kohteet/); },
    () => resultsTab(/^Liikuntapaikat/),
  ],
  'drawn again in another order': [
    async () => { await openTable(); await page.locator('table').waitFor(); },
    async () => {
      const old = await page.locator('table').elementHandle();
      await press(page.getByLabel('Näytä lähimmät kohteet ensin'));
      await page.waitForFunction((el) => !el.isConnected, old);
    },
  ],
};

for (const [deviceName, device] of [['desktop', DESKTOP], ['phone', PHONE]]) {
  for (const [how, [prepare, draw]] of Object.entries(draws)) {
    test(`${deviceName}: a table ${how} during a search scrolls to its last column`, async () => {
      await newPage(device);
      await page.addInitScript(recordObservers);
      await page.goto(BASE + '/liikuntapaikat');
      if (touch) await page.locator('button[aria-label="Hae"]').tap(); // the search starts folded
      await prepare();

      // The search is held back, so the table is always drawn before its answer.
      let answer;
      const answering = new Promise((resolve) => { answer = resolve; });
      await page.route('**/api/actions/search', async (r) => { await answering; await r.continue(); });
      await Promise.all([page.waitForRequest('**/api/actions/search'), press(button('Hae'))]);
      await draw();
      const spinner = page.locator('div:has(> table) [role=progressbar]');
      await spinner.waitFor();
      answer();
      await spinner.waitFor({ state: 'detached' });
      await page.locator('tr', { hasText: 'Selaintesti pikamuokkaus' }).waitFor();
      await page.waitForTimeout(500); // everything has settled

      // The last one is no taller than the others: only the width changes.
      const wide = touch ? [] : ['Markkinointinimi', 'Katuosoite', 'Web-sivu', 'Nimi englanniksi'];
      for (const column of [...wide, 'Nimi ruotsiksi', 'Postitoimipaikka', 'Puhelinnumero']) {
        if (column === 'Puhelinnumero') assert.ok((await table()).end > 0, 'the table is already wider than the screen');
        await select('Valitse tietokentät', column);
        await page.keyboard.press('Escape');
        await page.getByRole('listbox').waitFor({ state: 'detached' });
        await page.locator('th:visible', { hasText: column }).waitFor();
      }

      // Every way to the end: by hand, in one go, and with the scrollbar at
      // the bottom of the window. A scrollbar narrower than the table pulls
      // the table back.
      const box = page.locator('div:has(> table)');
      const bar = page.locator('.floating-scrollbar');
      const jump = async (locator, to) => {
        await locator.evaluate((el, x) => { el.scrollLeft = x; }, to);
        await page.waitForTimeout(150);
      };
      const outOfSight = {};
      const look = async (way) => { outOfSight[way] = Math.max((await table()).lastColumnHidden, 0); };
      const jumpedBack = [];
      for (const step of touch ? [20, 66] : [null]) {
        await jump(box, 0);
        jumpedBack.push(await scrollTableToEnd(step));
        await look(`by hand ${step ?? ''}`);
      }
      const { end } = await table();
      await jump(box, 0);
      await jump(box, end);
      await look('in one go');
      await jump(bar, 0);
      assert.equal((await table()).left, 0, 'the scrollbar moves the table');
      await jump(bar, end);
      await look('with the scrollbar');
      assert.ok(Object.values(outOfSight).every((px) => px <= 1),
        `px of the last column out of sight: ${JSON.stringify(outOfSight)}, the table scrolls ${end}`);
      assert.ok(jumpedBack.every((px) => px <= 1), `the table jumped back while scrolling: ${jumpedBack} px`);

      assert.equal(await page.evaluate(() => window.watchedTables({ gone: false })), 1, 'the table is watched');
      await press(page.getByLabel('Näytä hakutulokset listana'));
      await page.locator('table').waitFor({ state: 'detached' });
      await page.waitForFunction(() => window.watchedTables({ gone: true }) === 0);
      assert.deepEqual(errors, []);
    });
  }
}

test('the scrollbar follows what is drawn or replaced in its box later', async () => {
  await newPage(WIDE);
  await page.goto(BASE + '/liikuntapaikat');
  await openTable();
  await page.locator('tr', { hasText: 'Selaintesti pikamuokkaus' }).waitFor();
  const box = page.locator('div:has(> table)');
  const barIs = (width) => page.waitForFunction((w) => {
    const bar = document.querySelector('.floating-scrollbar');
    return (bar?.scrollWidth ?? null) === w;
  }, width);
  const draw = (width) => box.evaluate((el, w) => {
    el.querySelector('.later')?.remove();
    const later = document.createElement('div');
    later.className = 'later';
    later.style.cssText = `width: ${w}px; height: 0`; // the box stays as tall
    el.append(later);
  }, width);
  const resize = (width) => box.evaluate((el, w) => { el.querySelector('.later').style.width = `${w}px`; }, width);

  await draw(3000);
  await barIs(3000);
  await resize(3500);
  await barIs(3500);
  await draw(4000); // another one in its place
  await barIs(4000);
  await resize(4500);
  await barIs(4500);
  await box.evaluate((el) => el.querySelector('.later').remove());
  await page.waitForFunction(() => (document.querySelector('.floating-scrollbar')?.scrollWidth ?? 0) < 3000);
  assert.deepEqual(errors, []);
});
