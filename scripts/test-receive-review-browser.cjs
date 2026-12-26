'use strict';
const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const origin = process.env.WALLET_BROWSER_FIXTURE_URL;
const token = process.env.WALLET_BROWSER_FIXTURE_TOKEN;
assert.match(origin || '', /^http:\/\/127\.0\.0\.1:\d+$/);
assert.equal(token, 'synthetic-admin-deposit-browser');

(async () => {
    const browser = await chromium.launch({headless: true,
        ...(process.env.CHROMIUM_EXECUTABLE ? {executablePath: process.env.CHROMIUM_EXECUTABLE} : {})});
    try {
        const context = await browser.newContext({viewport: {width: 1280, height: 930}});
        const page = await context.newPage();
        const issues = [], requests = [];
        page.setDefaultTimeout(8000);
        page.on('pageerror', error => issues.push(error.message));
        await context.route('**/*', route => {
            const req = route.request();
            const url = new URL(req.url());
            if (url.origin !== origin || url.search) {
                issues.push('unapproved destination');
                return route.abort();
            }
            if (req.method() === 'GET') return route.continue();
            if (url.pathname !== '/block_chain/v1/review_receive_address' ||
                req.method() !== 'POST' || req.headers().access_token !== token) {
                issues.push('unexpected request');
                return route.abort();
            }
            requests.push(req.postDataJSON());
            return route.continue();
        });
        const visible = id => page.locator('#' + id).waitFor({state:'visible'});
        const fits = () => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth);
        await page.goto(origin + '/receive-review.html');
        assert.ok(await page.isDisabled('#check'));
        await context.addCookies([{name:'access_token',value:token,url:origin}]);
        await page.reload();
        for (const family of ['BITCOIN','BCH','TON','SOLANA','STELLAR','XDC','SS58','XRP','EVM']) {
            await page.selectOption('#family',family);
            await page.click('#example');
            assert.ok(await page.isHidden('#result'));
            await page.click('#check');
            await visible('result');
            assert.match(await page.innerText('#kind'), /符合/);
            assert.ok(await page.isHidden('#qr-actions'));
            if (family === 'XRP') assert.match(await page.innerText('#facts'), /Destination Tag\s+0\b/);
            assert.ok(await fits());
        }
        assert.equal(requests.length,9);
        await page.setViewportSize({width:375,height:812});
        const address = '0x' + '1234'.repeat(10);
        await page.fill('#address', address);
        await page.fill('#reference', address.slice(0,21) + '0' + address.slice(22));
        await page.click('#check');
        await visible('result');
        assert.match(await page.innerText('#warnings'), /第 22 个字符/);
        assert.ok(await page.isHidden('#qr-actions'));
        assert.deepEqual(requests.at(-1), {family:'EVM',network:'1',address});
        await page.fill('#reference',address);
        await page.click('#check');
        await visible('result');
        await page.click('#qr-toggle');
        await visible('qr');
        assert.ok(await page.evaluate(() => document.getElementById('qr').width >= 160));
        assert.ok(await fits());
        await page.fill('#address','0x' + '0'.repeat(40));
        assert.ok(await page.isHidden('#result'));
        await page.click('#check');
        await visible('result');
        assert.match(await page.innerText('#warnings'), /零地址/);
        assert.ok(await page.isHidden('#qr-actions'));
        await page.fill('#address',address + ' ');
        await page.click('#check');
        await visible('error');
        assert.equal(requests.length,12);
        await page.click('#clear');
        assert.equal(await page.inputValue('#address'),'');
        assert.equal(await page.inputValue('#reference'),'');
        assert.deepEqual(issues,[]);
        console.log('Nine address families, exact XRP tag, reference privacy, QR gating and mobile layout passed.');
    } finally {
        await browser.close();
    }
})().catch(error => { console.error(error); process.exitCode = 1; });
