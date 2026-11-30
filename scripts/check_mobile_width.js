#!/usr/bin/env node
// LIB-58 / PR-LIB-58 M-03: checks that no page scrolls horizontally at 375x812
// WITH data in every table (one loan and one reservation for student1, one hold
// in /librarian/holds).
//
// Usage (app running, fresh in-memory seed):
//   NODE_PATH=<dir with puppeteer-core> node scripts/check_mobile_width.js [baseUrl]
// Env: CHROME (path to Chrome), DEMO_PASSWORD (seed password, see SeedData.java).
// Setup is done through the UI as a librarian and a member would do it:
//   1. librarian lends C-0005 (Domain-Driven Design, the only copy) to student2,
//   2. librarian lends C-0001 to student1,
//   3. student1 reserves Domain-Driven Design from its catalogue page.
// Then document.documentElement.scrollWidth is recorded on each page.
// Exit code 0 only if every page is exactly 375 and the tables have rows.

const puppeteer = require('puppeteer-core');

const BASE = process.argv[2] || 'http://localhost:8098';
const CHROME = process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const PASSWORD = process.env.DEMO_PASSWORD || 'demo123';
const VIEWPORT = { width: 375, height: 812, deviceScaleFactor: 1, isMobile: true, hasTouch: true };

async function newSession(browser, username) {
  const ctx = browser.createBrowserContext
    ? await browser.createBrowserContext()
    : await browser.createIncognitoBrowserContext();
  const page = await ctx.newPage();
  await page.setViewport(VIEWPORT);
  await page.goto(`${BASE}/login`, { waitUntil: 'networkidle0' });
  await page.type('#username', username);
  await page.type('#password', PASSWORD);
  await Promise.all([page.waitForNavigation({ waitUntil: 'networkidle0' }), page.click('form[action$="/login"] [type=submit]')]);
  if (page.url().includes('/login')) throw new Error(`login failed for ${username}`);
  return { ctx, page };
}

async function lend(page, barcode, username) {
  await page.goto(`${BASE}/librarian?barcode=${encodeURIComponent(barcode)}&username=${encodeURIComponent(username)}`,
    { waitUntil: 'networkidle0' });
  const confirm = 'form[action$="/librarian/loans"] [type=submit]';
  await page.waitForSelector(confirm);
  await Promise.all([page.waitForNavigation({ waitUntil: 'networkidle0' }), page.click(confirm)]);
}

async function reserveByTitle(page, title) {
  await page.goto(`${BASE}/catalog?q=${encodeURIComponent(title)}`, { waitUntil: 'networkidle0' });
  const href = await page.$$eval('td.title-cell a', (as, t) => (as.find(a => a.textContent.trim() === t) || {}).href, title);
  if (!href) throw new Error(`title not found: ${title}`);
  await page.goto(href, { waitUntil: 'networkidle0' });
  const btn = 'form[action$="/me/reservations"] [type=submit]';
  await page.waitForSelector(btn);
  await Promise.all([page.waitForNavigation({ waitUntil: 'networkidle0' }), page.click(btn)]);
}

async function measure(page, path) {
  await page.goto(`${BASE}${path}`, { waitUntil: 'networkidle0' });
  return page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    innerWidth: window.innerWidth,
    bodyRows: document.querySelectorAll('table tbody tr').length,
    tableWrapPosition: (() => { const w = document.querySelector('.table-wrap'); return w ? getComputedStyle(w).position : 'n/a'; })(),
  }));
}

(async () => {
  const browser = await puppeteer.launch({ executablePath: CHROME, headless: true, args: ['--no-first-run'] });
  const results = [];
  let ok = true;
  try {
    const lib = await newSession(browser, 'librarian');
    await lend(lib.page, 'C-0005', 'student2');
    await lend(lib.page, 'C-0001', 'student1');
    const stu = await newSession(browser, 'student1');
    await reserveByTitle(stu.page, 'Domain-Driven Design');

    const plan = [
      ['student1', stu.page, '/catalog', 1],
      ['student1', stu.page, '/me', 2],          // 1 loan row + 1 reservation row
      ['librarian', lib.page, '/catalog', 1],
      ['librarian', lib.page, '/librarian', 0],
      ['librarian', lib.page, '/librarian/loans', 2],
      ['librarian', lib.page, '/librarian/holds', 1],
    ];
    for (const [who, page, path, minRows] of plan) {
      const r = await measure(page, path);
      const pass = r.scrollWidth === 375 && r.innerWidth === 375 && r.bodyRows >= minRows;
      ok = ok && pass;
      results.push({ who, path, ...r, minRows, pass });
    }
    await lib.ctx.close();
    await stu.ctx.close();
  } finally {
    await browser.close();
  }
  console.log(`viewport ${VIEWPORT.width}x${VIEWPORT.height}, base ${BASE}`);
  console.log('role       page                scrollWidth  innerWidth  tbody rows (min)  .table-wrap  result');
  for (const r of results) {
    console.log(`${r.who.padEnd(10)} ${r.path.padEnd(19)} ${String(r.scrollWidth).padEnd(12)} ${String(r.innerWidth).padEnd(11)} ${`${r.bodyRows} (${r.minRows})`.padEnd(17)} ${r.tableWrapPosition.padEnd(12)} ${r.pass ? 'PASS' : 'FAIL'}`);
  }
  console.log(ok ? 'ALL PASS' : 'FAILED');
  process.exit(ok ? 0 : 1);
})().catch(e => { console.error(e); process.exit(2); });
