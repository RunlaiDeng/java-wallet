'use strict';
const assert = require('node:assert/strict');
const {chromium} = require('playwright');

// Invoked by the opt-in JVM fixture, not against a production address.
const origin = process.env.WALLET_BROWSER_FIXTURE_URL;
const token = process.env.WALLET_BROWSER_FIXTURE_TOKEN;
assert.match(origin || '', /^http:\/\/127\.0\.0\.1:\d+$/);
assert.equal(token, 'synthetic-admin-deposit-browser');
const endpoint = '/admin/get_transaction_page';
const baseId = 9007199254740990n;

(async () => {
    const browser = await chromium.launch({headless: true,
        ...(process.env.CHROMIUM_EXECUTABLE ? {executablePath: process.env.CHROMIUM_EXECUTABLE} : {}),
        args: ['--disable-dev-shm-usage']});
    try {
        const context = await browser.newContext({viewport: {width: 1280, height: 900}});
        // The page's optional external fonts are not necessary for verification.
        await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
        await context.addCookies([{name: 'access_token', value: token, url: origin}]);
        const page = await context.newPage();
        page.setDefaultTimeout(15000);
        const errors = [], calls = [];
        page.on('pageerror', error => errors.push(error.message));
        page.on('dialog', async dialog => { errors.push(dialog.message()); await dialog.dismiss(); });
        page.on('request', request => {
            const url = new URL(request.url());
            if (url.pathname.startsWith('/admin/get_transaction')) calls.push(url);
        });
        function nextResponse(match) {
            return page.waitForResponse(response => {
                const url = new URL(response.url());
                return url.pathname === endpoint && match(url.searchParams);
            });
        }
        const tableRows = page.locator('#dataTable tbody tr[data-index]');
        const rowCells = row => tableRows.nth(row).locator('td').allTextContents();
        const showRows = count => page.waitForFunction(n => document.querySelectorAll('#dataTable tbody tr[data-index]').length === n, count);
        let pending = nextResponse(p => p.get('page') === '0' && p.get('size') === '25');
        await page.goto(origin + '/deposit.html', {waitUntil: 'domcontentloaded'});
        let data = await (await pending).json();
        assert.equal(data.code, 200); assert.equal(data.data.total, 110); assert.equal(data.data.rows.length, 25);
        await showRows(25);
        let cells = await rowCells(0);
        assert.equal(cells[0], String(baseId+110n)); assert.equal(cells[1], 'needle%_Literal');
        assert.equal(cells[2], '<b>literal</b>'); assert.equal(cells[5], '42.250000000000000001');
        assert.equal(await tableRows.first().locator('td b').count(), 0);

        pending = nextResponse(p => p.get('page') === '1' && p.get('size') === '25');
        await page.locator('.fixed-table-pagination .page-next a').first().click();
        data = await (await pending).json(); assert.equal(data.data.rows.length, 25);
        await page.waitForFunction(id => document.querySelector('#dataTable tbody tr[data-index] td:first-child')?.textContent === id, String(baseId+85n));

        pending = nextResponse(p => p.get('sort') === 'createdAt' && p.get('order') === 'asc' && p.get('page') === '0');
        await page.locator('#dataTable thead th[data-field="createdAt"] .th-inner').click();
        data = await (await pending).json(); assert.equal(data.data.rows[0].hash, 'history-1');
        await page.waitForFunction(id => document.querySelector('#dataTable tbody tr[data-index] td:first-child')?.textContent === id, String(baseId+1n));

        const search = page.locator('.fixed-table-toolbar .search input');
        // Search a row outside the displayed 25 after date sorting.
        pending = nextResponse(p => p.get('search') === 'history-47' && p.get('page') === '0');
        await search.fill('history-47'); await search.press('Enter');
        data = await (await pending).json(); assert.equal(data.data.total, 1);
        await showRows(1); assert.equal((await rowCells(0))[1], 'history-47');
        pending = nextResponse(p => p.get('search') === 'NEEDLE%_' && p.get('page') === '0');
        await search.fill('NEEDLE%_'); await search.press('Enter');
        data = await (await pending).json(); assert.equal(data.data.total, 1);
        await showRows(1); cells = await rowCells(0);
        assert.equal(cells[0], String(baseId+110n)); assert.equal(cells[2], '<b>literal</b>');
        assert.equal(await tableRows.first().locator('td b').count(), 0);

        const tooLong = 'x'.repeat(129);
        pending = nextResponse(p => p.get('search') === tooLong);
        await search.fill(tooLong); await search.press('Enter');
        data = await (await pending).json(); assert.equal(data.code, 501);
        await page.locator('#deposit-list-status').waitFor({state:'visible'});
        assert.match(await page.locator('#deposit-list-status').innerText(), /Invalid admin history/);
        pending = nextResponse(p => p.get('search') === '');
        await search.fill(''); await search.press('Enter');
        data = await (await pending).json(); assert.equal(data.data.total, 110);
        await showRows(25); await page.locator('#deposit-list-status').waitFor({state:'hidden'});
        assert.ok(calls.length >= 7);
        assert.ok(calls.every(url => url.pathname === endpoint && Number(url.searchParams.get('size')) <= 100));
        assert.deepEqual(errors, []);
        console.log('Real Chromium + actual authenticated wallet/H2: 25/110 pages, next page, date sort, literal global search, exact ID/amount, escaped cells, explicit validation error and recovery; no legacy full-array request.');
    } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
