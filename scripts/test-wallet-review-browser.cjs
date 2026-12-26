'use strict';

const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require('playwright');

// Run against the disposable JVM/H2 fixture or, standalone, fully intercepted local assets.
const fixture = process.env.WALLET_BROWSER_FIXTURE_URL;
const origin = fixture || 'http://127.0.0.1:8181';
const token = 'synthetic-admin-deposit-browser';
assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
if (fixture) assert.equal(process.env.WALLET_BROWSER_FIXTURE_TOKEN, token);
const staticFiles = ['/wallet-review.html', '/css/wallet-review.css', '/js/wallet-review.js', '/img/review-wallet.svg'];
const review = '/block_chain/v1/review_evm_transaction';
const simulate = '/block_chain/v1/simulate_evm_transaction';
const max = String((1n << 256n) - 1n);

function sampleResponse({expectedChainId, data, ...tx}) {
    const fee = BigInt(tx.gasLimit) * BigInt(tx.maxFeePerGasWei || tx.gasPriceWei);
    const result = {
        ...tx, feeModel: tx.gasPriceWei ? 'LEGACY' : 'EIP1559',
        maxExecutionFeeWei: String(fee), maxTotalWei: String(fee + BigInt(tx.valueWei)),
        selector: data.slice(0, 10), dataHash: '0x' + '1'.repeat(64), dataBytes: String((data.length - 2) / 2)
    };
    if (data === '0x') return {...result, kind: 'NATIVE_TRANSFER', recipient: tx.to, warnings: ''};
    if (result.selector === '0x095ea7b3') return {
        ...result, kind: 'APPROVE', spender: '0x' + '4'.repeat(40), amountOrTokenId: max,
        warnings: 'UNVERIFIED_CONTRACT,AMBIGUOUS_ASSET,APPROVAL,UNLIMITED_APPROVAL'
    };
    return {...result, kind: 'TRANSFER', recipient: '0x' + '3'.repeat(40), amount: '2000000', warnings: 'UNVERIFIED_CONTRACT'};
}

(async () => {
    const browser = await chromium.launch({headless: true,
        ...(process.env.CHROMIUM_EXECUTABLE ? {executablePath: process.env.CHROMIUM_EXECUTABLE} : {}),
        args: ['--disable-dev-shm-usage']});
    try {
        const context = await browser.newContext({viewport: {width: 1280, height: 940}});
        const page = await context.newPage();
        page.setDefaultTimeout(7500);
        const issues = [], calls = [];
        let intercept;
        page.on('pageerror', error => issues.push(error.message));
        await context.route('**/*', async route => {
            const request = route.request();
            const url = new URL(request.url());
            if (url.origin === origin && staticFiles.includes(url.pathname) && !url.search && request.method() === 'GET') {
                if (fixture) return route.continue();
                return route.fulfill({path: path.join(__dirname, '../src/main/resources/static', url.pathname)});
            }
            if (![review, simulate].includes(url.pathname) || url.origin !== origin || url.search ||
                request.method() !== 'POST' || request.headers().access_token !== token) {
                issues.push('Unexpected network request or missing operator header');
                return route.abort();
            }
            const tx = request.postDataJSON();
            calls.push({path: url.pathname, tx});
            if (intercept) return intercept(route, tx);
            if (fixture) return route.continue();
            return route.fulfill({json: url.pathname === review ? {code: 200, data: sampleResponse(tx)} : {code: 509}});
        });
        const visible = id => page.locator('#' + id).waitFor({state: 'visible'});
        const width = () => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth);
        await page.goto(origin + '/wallet-review.html');
        assert.ok(await page.isDisabled('#check'));
        await visible('auth');
        await context.addCookies([{name: 'access_token', value: token, url: origin}]);
        await page.reload();
        await page.click('#approval');
        assert.equal(calls.length, 0);
        await page.click('#check');
        await visible('result');
        assert.deepEqual(calls.map(call => call.path), [review]);
        assert.match(await page.innerText('#warnings .high'), /无限授权/);
        assert.ok((await page.innerText('#intent')).includes(max));
        assert.equal(await page.innerText('#total'), '1950000000000000 Wei');
        assert.ok(await width());
        await page.click('#simulate');
        await page.getByText('此服务未启用节点模拟。').waitFor();
        assert.equal(calls[1].path, simulate);
        assert.deepEqual(calls[0].tx, calls[1].tx);
        assert.ok(await page.isVisible('#result'));

        await page.setViewportSize({width: 375, height: 812});
        assert.ok(await width());
        await page.click('#transfer');
        assert.ok(await page.isHidden('#result'));
        await page.fill('[name=expectedChainId]', '56');
        await page.click('#check');
        assert.match(await page.innerText('#error'), /不一致/);
        assert.equal(calls.length, 2);
        await page.fill('[name=expectedChainId]', '1');
        await page.click('#check');
        await visible('result');
        assert.match(await page.innerText('#intent'), /2000000/);
        assert.ok(await width());

        await page.click('#clear');
        const native = {
            from: '0x' + '1'.repeat(40), to: '0x' + '2'.repeat(40), chainId: '1', expectedChainId: '1',
            gasPriceWei: '2', gasLimit: '21000', valueWei: '9007199254740993', data: '0x'
        };
        await page.click('#paste');
        for (const invalid of [JSON.stringify({...native, valueWei: 10}),
            JSON.stringify({...native, unknown: 'x'}), '{"to":"0x1234",' + JSON.stringify(native).slice(1)]) {
            await page.fill('#json', invalid);
            await page.click('#apply');
            await visible('import-error');
        }
        await page.fill('#json', JSON.stringify(native));
        await page.click('#apply');
        assert.equal(await page.inputValue('[name=expectedChainId]'), '');
        await page.fill('[name=expectedChainId]', '1');
        await page.click('#check');
        await visible('result');
        assert.deepEqual(calls.at(-1).tx, native);
        assert.equal(await page.innerText('#total'), '9007199254782993 Wei');

        // Exercise opt-in node results without ever enabling a real node.
        const observation = {balanceWei: '5', blockHash: '0x' + 'b'.repeat(64), blockNumber: '12',
            budget: 'INSUFFICIENT', execution: 'RETURNED', returnData: '0x' + '0'.repeat(64)};
        const previous = await page.innerText('#total');
        const dataHash = await page.locator('#technical dd').last().textContent();
        intercept = (route, tx) => route.fulfill({json: {code: 200, data: {...sampleResponse(tx), dataHash, ...observation}}});
        await page.click('#simulate');
        await visible('observation');
        assert.match(await page.innerText('#simulation-status'), /调用已返回.*余额不足/);
        assert.ok((await page.innerText('#observation')).includes(observation.returnData));
        observation.blockHash = 'invalid';
        await page.click('#simulate');
        await page.getByText('请求失败或返回数据不完整，请重试。').waitFor();
        assert.ok(await page.isHidden('#observation'));
        assert.equal(await page.innerText('#total'), previous);

        intercept = (route, tx) => route.fulfill({json: {code: 200, data: {...sampleResponse(tx), maxTotalWei: '<i>bad</i>'}}});
        await page.click('#check');
        await visible('error');
        assert.ok(await page.isHidden('#result'));
        assert.equal(await page.locator('#report i').count(), 0);
        let resume;
        intercept = (route, tx) => new Promise(resolve => {
            resume = async () => { await route.fulfill({json: {code: 200, data: sampleResponse(tx)}}); resolve(); };
        });
        const pending = page.waitForRequest(request => request.url() === origin + review);
        await page.click('#check');
        await pending;
        await page.fill('[name=valueWei]', '1');
        await resume();
        assert.ok(await page.isHidden('#result'));
        assert.ok(await page.isEnabled('#check'));
        assert.deepEqual(issues, []);
        console.log('Wallet review: ' + (fixture ? 'H2' : 'local mocks') +
            ', exact fees and approvals, network binding, no automatic RPC, simulated node responses, invalidation and mobile layout passed.');
    } finally {
        await browser.close();
    }
})().catch(error => { console.error(error); process.exitCode = 1; });
