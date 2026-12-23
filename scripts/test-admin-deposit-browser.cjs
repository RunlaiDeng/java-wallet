'use strict';
const assert = require('node:assert/strict');
const {chromium} = require('playwright');

// Invoked by the opt-in JVM fixture, not against a production address.
const origin = process.env.WALLET_BROWSER_FIXTURE_URL;
const token = process.env.WALLET_BROWSER_FIXTURE_TOKEN;
assert.match(origin || '', /^http:\/\/127\.0\.0\.1:\d+$/);
assert.equal(token, 'synthetic-admin-deposit-browser');
let endpoint = '/admin/get_transaction_page';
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
        const errors = [], calls = [], forbidden = [];
        page.on('pageerror', error => errors.push(error.message));
        page.on('dialog', async dialog => { errors.push(dialog.message()); await dialog.dismiss(); });
        page.on('request', request => {
            const url = new URL(request.url());
            if (/^\/admin\/get_(transaction|addr|withdraw)_(list|page)$/.test(url.pathname)) calls.push(url);
            if (url.pathname.startsWith('/wallet/') || /^\/admin\/(edit|del|delete|withdraw)/.test(url.pathname)) forbidden.push(url.pathname);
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
        // The original pages use their real packaged JS and the same local HTTP server.
        for (const option of [
            {page:'addr.html',endpoint:'/admin/get_addr_page',status:'#address-list-status',label:'自动归集',field:'address',prefix:'address-',html:'<b>reference</b>'},
            {page:'withdraw.html',endpoint:'/admin/get_withdraw_page',status:'#withdraw-list-status',label:'归集',field:'hash',prefix:'history-',html:'<b>literal</b>'}
        ]) {
            endpoint=option.endpoint; calls.length=0;
            pending=nextResponse(p=>p.get('page')==='0' && p.get('size')==='25');
            await page.goto(origin+'/'+option.page,{waitUntil:'domcontentloaded'});
            data=await (await pending).json();
            assert.equal(data.code,200); assert.equal(data.data.total,110); assert.equal(data.data.rows.length,25);
            await showRows(25); cells=await rowCells(0);
            assert.equal(cells[0],String(baseId+110n)); assert.equal(cells[1],'needle%_Literal');
            assert.equal(await tableRows.first().locator('td b').count(),0);
            if (option.page==='addr.html') {
                assert.equal(cells[3],'不自动归集'); assert.equal(cells[4],option.html);
                await tableRows.first().locator('.show-address-details').click();
                await page.locator('#info').waitFor({state:'visible'});
                const detail=await page.locator('#infoAddr').innerText();
                assert.match(detail,/needle%_Literal/);
                assert.match(detail,/<b>reference<\/b>/);
                assert.equal(await page.locator('#infoAddr b').count(),0);
                await page.locator('#info button[data-dismiss="modal"]').last().click();
                await page.locator('#info').waitFor({state:'hidden'});
                assert.equal(await page.locator('#dataTable .editable,#dataTable .fa-trash').count(),0);
            } else {
                assert.equal(cells[3],option.html); assert.equal(cells[4],'42.250000000000000001'); assert.equal(cells[7],'发送gas手续费');
                assert.equal(await page.locator('#dataTable .editable,#dataTable .fa-trash').count(),0);
                pending=nextResponse(p=>p.get('sort')==='amount' && p.get('order')==='asc');
                await page.locator('#dataTable thead th[data-field="amount"] .th-inner').click();
                data=await (await pending).json(); assert.equal(data.data.rows[0].id,String(baseId+109n));
                await page.waitForFunction(id=>document.querySelector('#dataTable tbody tr[data-index] td:first-child')?.textContent===id,String(baseId+109n));
                // A normal reload restores the default descending ID.
                pending=nextResponse(p=>p.get('sort')==='id' && p.get('order')==='desc');
                await page.reload({waitUntil:'domcontentloaded'});
                await pending; await showRows(25);
            }
            pending=nextResponse(p=>p.get('page')==='1' && p.get('size')==='25');
            await page.locator('.fixed-table-pagination .page-next a').first().click();
            data=await (await pending).json(); assert.equal(data.data.total,110);
            await page.waitForFunction(id=>document.querySelector('#dataTable tbody tr[data-index] td:first-child')?.textContent===id,String(baseId+85n));
            pending=nextResponse(p=>p.get('sort')==='createdAt' && p.get('order')==='asc' && p.get('page')==='0');
            await page.locator('#dataTable thead th[data-field="createdAt"] .th-inner').click();
            data=await (await pending).json(); assert.equal(data.data.rows[0][option.field],option.prefix+'1');
            await page.waitForFunction(id=>document.querySelector('#dataTable tbody tr[data-index] td:first-child')?.textContent===id,String(baseId+1n));
            const search2=page.locator('.fixed-table-toolbar .search input');
            pending=nextResponse(p=>p.get('search')===option.prefix+'47' && p.get('page')==='0');
            await search2.fill(option.prefix+'47'); await search2.press('Enter');
            data=await (await pending).json(); assert.equal(data.data.total,1);
            await showRows(1); assert.equal((await rowCells(0))[1],option.prefix+'47');
            pending=nextResponse(p=>p.get('search')==='NEEDLE%_');
            await search2.fill('NEEDLE%_'); await search2.press('Enter');
            data=await (await pending).json(); assert.equal(data.data.total,1);
            await showRows(1); assert.equal((await rowCells(0))[0],String(baseId+110n));
            pending=nextResponse(p=>p.get('search')===option.label);
            await search2.fill(option.label); await search2.press('Enter');
            data=await (await pending).json(); assert.equal(data.data.total,option.page==='addr.html'?55:37);
            pending=nextResponse(p=>p.get('search')===tooLong);
            await search2.fill(tooLong); await search2.press('Enter');
            data=await (await pending).json(); assert.equal(data.code,501);
            await page.locator(option.status).waitFor({state:'visible'});
            pending=nextResponse(p=>p.get('search')==='');
            await search2.fill(''); await search2.press('Enter');
            data=await (await pending).json(); assert.equal(data.data.total,110);
            await showRows(25); await page.locator(option.status).waitFor({state:'hidden'});
            assert.ok(calls.length>=7);
            assert.ok(calls.every(url=>url.pathname===option.endpoint && Number(url.searchParams.get('size'))<=100));
            console.log(option.page+': actual server paging, global literal/status search, sort, exact metadata, error recovery; no legacy full-array call.');
        }
        assert.deepEqual(forbidden,[]);
        assert.deepEqual(errors, []);
        console.log('Real Chromium + actual authenticated wallet/H2: 25/110 pages, next page, date sort, literal global search, exact ID/amount, escaped cells, explicit validation error and recovery; no legacy full-array request.');
    } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
