(() => {
    'use strict';

    const el = id => document.getElementById(id);
    const form = el('request');
    const field = name => form.elements.namedItem(name);
    const address = /^0x[0-9a-fA-F]{40}$/;
    const hash = /^0x[0-9a-fA-F]{64}$/;
    const unsigned = /^(0|[1-9][0-9]{0,77})$/;
    const max = (1n << 256n) - 1n;
    const base = ['from', 'to', 'data', 'valueWei', 'chainId', 'gasLimit'];
    const dynamic = ['maxFeePerGasWei', 'maxPriorityFeePerGasWei'];
    const fees = tx => Object.hasOwn(tx, 'gasPriceWei') ? ['gasPriceWei'] : dynamic;
    const sample = {
        chainId: '1', from: '0x' + '1'.repeat(40), to: '0x' + '2'.repeat(40),
        valueWei: '0', gasLimit: '65000', maxFeePerGasWei: '30000000000',
        maxPriorityFeePerGasWei: '1000000000',
        data: '0xa9059cbb' + '0'.repeat(24) + '3'.repeat(40) + '1e8480'.padStart(64, '0')
    };
    const kinds = {
        NATIVE_TRANSFER: ['原生币转账', 'recipient'],
        TRANSFER: ['代币转账 · transfer', 'recipient', 'amount'],
        APPROVE: ['资产授权 · approve', 'spender', 'amountOrTokenId'],
        TRANSFER_FROM: ['代为转账 · transferFrom', 'owner', 'recipient', 'amountOrTokenId'],
        SET_APPROVAL_FOR_ALL: ['整组授权 · setApprovalForAll', 'spender', 'approved'],
        SAFE_TRANSFER_721: ['ERC-721 转账', 'owner', 'recipient', 'tokenId'],
        SAFE_TRANSFER_1155: ['ERC-1155 转账', 'owner', 'recipient', 'tokenId', 'amount', 'extraDataBytes'],
        PERMIT: ['签名授权 · permit', 'owner', 'spender', 'amount', 'deadline'],
        PERMIT2_APPROVE: ['Permit2 授权', 'token', 'spender', 'amount', 'expiration'],
        UNKNOWN: ['未识别的调用']
    };
    const selectors = {
        '0x': 'NATIVE_TRANSFER', '0xa9059cbb': 'TRANSFER', '0x095ea7b3': 'APPROVE',
        '0x23b872dd': 'TRANSFER_FROM', '0xa22cb465': 'SET_APPROVAL_FOR_ALL',
        '0x42842e0e': 'SAFE_TRANSFER_721', '0xb88d4fde': 'SAFE_TRANSFER_721',
        '0xf242432a': 'SAFE_TRANSFER_1155', '0xd505accf': 'PERMIT', '0x87517c45': 'PERMIT2_APPROVE'
    };
    const labels = {
        owner: '资产所有者', recipient: '接收地址', spender: '被授权地址', token: '代币合约',
        amount: '数量（原始单位）', amountOrTokenId: '数量（原始单位）或 NFT 编号',
        tokenId: 'NFT 编号', approved: '整组授权状态', deadline: '签名截止时间（Unix 秒）',
        expiration: '授权到期时间（Unix 秒，0 表示当前区块）', extraDataBytes: '附加数据字节数',
        from: '发起地址', to: '目标地址', valueWei: '原生币金额（Wei）',
        gasLimit: 'Gas 上限', maxFeePerGasWei: '单价上限（Wei/Gas）',
        maxPriorityFeePerGasWei: '小费上限（Wei/Gas）', gasPriceWei: 'Gas 单价（Wei/Gas）',
        selector: '调用前缀（至多 4 字节）', dataBytes: '调用数据字节数', dataHash: '调用数据摘要（Keccak-256）',
        blockNumber: '模拟区块高度', blockHash: '区块哈希', balanceWei: '发起地址原生币余额（Wei）',
        returnData: '节点返回的原始数据'
    };
    const warnings = {
        UNKNOWN_CALL: '无法识别调用内容，请通过可信来源核对完整数据。',
        UNLIMITED_APPROVAL: '可能为无限授权。若该值是代币额度，对方可能转走你现在和将来持有的该代币。',
        OPERATOR_APPROVAL: '可能允许对方操作此合约下你的全部 NFT。',
        ZERO_ADDRESS: '含零地址，请确认是否有意销毁资产或撤销授权。',
        BURN_ADDRESS: '含常见销毁地址，转出的资产可能无法找回。',
        NATIVE_VALUE_WITH_DATA: '除调用合约外，这笔交易还附带原生币。',
        AMBIGUOUS_ASSET: 'ERC-20 和 ERC-721 共用此方法，无法确定数值是代币数量还是 NFT 编号。',
        APPROVAL: '请逐位核对被授权地址与授权额度。',
        PERMIT_SIGNATURE: '含授权签名，本服务未验证其有效性。',
        EXTRA_DATA: '含附加数据，接收方合约可能执行其他操作。',
        ZERO_AMOUNT: '金额为零，请确认操作目的。',
        OWNER_DIFFERS_FROM_SENDER: '资产所有者与发起地址不同。',
        ZERO_FEE_CAP: 'Gas 单价上限为零，交易可能无法上链。',
        BELOW_BASE_GAS: 'Gas 上限低于 21000，可能不足以执行交易。',
        UNVERIFIED_CONTRACT: '仅按调用格式推断用途，尚未验证合约身份与实际行为。'
    };
    const high = ['UNKNOWN_CALL', 'UNLIMITED_APPROVAL', 'OPERATOR_APPROVAL', 'ZERO_ADDRESS', 'BURN_ADDRESS'];
    let active;
    let reviewed;
    let sampleNetwork = false;

    function token() {
        const entry = document.cookie.split(/;\s*/).find(item => item.startsWith('access_token='));
        try { return entry && decodeURIComponent(entry.slice('access_token='.length)); }
        catch { return null; }
    }

    function show(id, text) {
        el(id).textContent = text;
        el(id).hidden = !text;
    }

    function resetSimulation() {
        el('simulate').disabled = false;
        el('observation').replaceChildren();
        el('observation').hidden = true;
        show('simulation-status', '');
    }

    function invalidate() {
        active?.abort();
        active = reviewed = null;
        el('sample').hidden = true;
        el('check').disabled = !token();
        el('auth').hidden = !el('check').disabled;
        el('check').textContent = '核对交易';
        el('result').hidden = true;
        el('guide').hidden = false;
        el('receipt').removeAttribute('hidden');
        el('kind').textContent = '等待核对';
        el('network').textContent = '';
        el('subtitle').textContent = '填写参数或载入示例，点击「核对交易」查看解析结果。';
        for (const id of ['intent', 'technical', 'warnings', 'total', 'fee', 'unit']) el(id).replaceChildren();
        el('technical').parentElement.open = false;
        show('error', '');
        resetSimulation();
    }

    function mode(legacy) {
        invalidate();
        el('legacy').setAttribute('aria-pressed', String(legacy));
        el('dynamic').setAttribute('aria-pressed', String(!legacy));
        for (const key of [...dynamic, 'gasPriceWei']) {
            const input = field(key);
            input.disabled = input.parentElement.hidden = (key === 'gasPriceWei') !== legacy;
        }
    }

    function load(tx, demo) {
        // Never trust an external request to choose its own expected network.
        const expected = demo ? '1' : sampleNetwork ? '' : field('expectedChainId').value;
        sampleNetwork = demo;
        form.reset();
        mode(Object.hasOwn(tx, 'gasPriceWei'));
        for (const key of [...base, ...fees(tx)]) field(key).value = tx[key];
        field('expectedChainId').value = expected;
        el('sample').hidden = !demo;
        field('expectedChainId').focus();
    }

    function validate(tx) {
        const keys = [...base, ...fees(tx)];
        if (Object.hasOwn(tx, 'expectedChainId')) keys.push('expectedChainId');
        if (Object.keys(tx).length !== keys.length || keys.some(key => typeof tx[key] !== 'string')) {
            return '请使用完整的字符串字段，仅填写一组费用参数，删除多余字段。';
        }
        if (!address.test(tx.from) || !address.test(tx.to)) return '地址需以 0x 开头，并包含 40 位十六进制字符。';
        if (tx.data.length > 65538 || !/^0x(?:[a-fA-F0-9]{2})*$/.test(tx.data)) {
            return '调用数据应为 0x 开头的完整十六进制字节，最多 32768 字节。';
        }
        for (const key of keys.slice(3)) {
            if (!unsigned.test(tx[key]) || BigInt(tx[key]) > max) return '数值请填无前导零的十进制非负整数。';
        }
        if (tx.chainId === '0' || tx.gasLimit === '0') return '链 ID 和 Gas 上限必须大于零。';
        if (tx.expectedChainId && tx.expectedChainId !== tx.chainId) return '两处链 ID 不一致，请独立确认目标网络。';
        if (tx.maxFeePerGasWei && BigInt(tx.maxFeePerGasWei) < BigInt(tx.maxPriorityFeePerGasWei)) {
            return '小费上限不能超过单价上限。';
        }
    }

    function importJson() {
        const raw = el('json').value;
        try {
            // Only flat ASCII parameters. Each field has one colon; none of the allowed
            // names or values contains one. Reject duplicate keys before using JSON.parse output.
            if (raw.length > 73728 || raw.includes('\\')) throw Error();
            const tx = JSON.parse(raw);
            if (!tx || Array.isArray(tx) || typeof tx !== 'object' || raw.split(':').length !== Object.keys(tx).length + 1) throw Error();
            const error = validate(tx);
            if (error) return show('import-error', error);
            el('import').close();
            load(tx, false);
        } catch {
            show('import-error', '请检查 JSON。仅接受无重复字段、无转义符、最多 72 KiB 的单层对象。');
        }
    }

    function validReview(data, tx) {
        if (!data || typeof data !== 'object' || !Object.hasOwn(kinds, data.kind) ||
            !Object.values(data).every(value => typeof value === 'string') ||
            typeof data.warnings !== 'string' || !hash.test(data.dataHash) ||
            data.selector !== tx.data.slice(0, 10).toLowerCase() ||
            data.dataBytes !== String((tx.data.length - 2) / 2) ||
            data.from?.toLowerCase() !== tx.from.toLowerCase() || data.to?.toLowerCase() !== tx.to.toLowerCase() ||
            data.feeModel !== (tx.gasPriceWei ? 'LEGACY' : 'EIP1559') ||
            !['chainId', 'valueWei', 'gasLimit', ...fees(tx)].every(key => data[key] === tx[key])) return false;
        const cost = BigInt(tx.gasLimit) * BigInt(tx.gasPriceWei || tx.maxFeePerGasWei);
        if (data.maxExecutionFeeWei !== String(cost) || data.maxTotalWei !== String(cost + BigInt(tx.valueWei))) return false;
        if (data.kind !== (selectors[data.selector] || 'UNKNOWN')) return false;
        if (data.kind === 'NATIVE_TRANSFER' && data.recipient !== data.to) return false;
        if (data.selector === '0xb88d4fde' && !unsigned.test(data.extraDataBytes)) return false;
        const flags = data.warnings ? data.warnings.split(',') : [];
        if (flags.some(flag => !Object.hasOwn(warnings, flag)) ||
            (tx.data !== '0x' && !flags.includes('UNVERIFIED_CONTRACT')) ||
            (data.kind === 'UNKNOWN' && !flags.includes('UNKNOWN_CALL')) ||
            (data.approved === 'true' && !flags.includes('OPERATOR_APPROVAL')) ||
            (['APPROVE', 'PERMIT', 'PERMIT2_APPROVE'].includes(data.kind) && !flags.includes('APPROVAL'))) return false;
        const cap = data.kind === 'PERMIT2_APPROVE' ? (1n << 160n) - 1n : max;
        if (flags.includes('APPROVAL') && (data.amountOrTokenId ?? data.amount) === String(cap) &&
            !flags.includes('UNLIMITED_APPROVAL')) return false;
        return kinds[data.kind].slice(1).every(key => {
            if (['owner', 'recipient', 'spender', 'token'].includes(key)) return address.test(data[key]);
            if (key === 'approved') return ['true', 'false'].includes(data[key]);
            return unsigned.test(data[key]);
        });
    }

    function details(id, data, keys) {
        const rows = [];
        for (const key of keys) {
            const item = document.createElement('div');
            const dt = document.createElement('dt');
            const dd = document.createElement('dd');
            dt.textContent = labels[key];
            dd.textContent = key === 'approved' ? (data[key] === 'true' ? '开启' : '撤销') : data[key];
            item.append(dt, dd);
            rows.push(item);
        }
        el(id).replaceChildren(...rows);
    }

    function present(data, tx) {
        const [title, ...keys] = kinds[data.kind];
        if (data.kind === 'SAFE_TRANSFER_721' && unsigned.test(data.extraDataBytes)) keys.push('extraDataBytes');
        el('guide').hidden = true;
        el('receipt').setAttribute('hidden', '');
        el('kind').textContent = title;
        el('network').textContent = 'Chain ID ' + data.chainId + ' · ' + (data.feeModel === 'LEGACY' ? 'Legacy' : 'EIP-1559');
        el('subtitle').textContent = data.kind === 'NATIVE_TRANSFER' ?
            '无调用数据。目标地址仍可能执行合约代码。' : '以下内容为静态解析，未向链上节点发出请求。';
        const flags = data.warnings.split(',');
        for (const [code, message] of Object.entries(warnings)) {
            if (!flags.includes(code)) continue;
            const li = document.createElement('li');
            if (high.includes(code)) li.className = 'high';
            li.textContent = message;
            el('warnings').append(li);
        }
        details('intent', data, [...keys, 'from', ...(data.kind === 'NATIVE_TRANSFER' ? [] : ['to']), 'valueWei']);
        el('total').textContent = data.maxTotalWei + ' Wei';
        const digits = data.maxTotalWei.padStart(19, '0');
        const fraction = digits.slice(-18).replace(/0+$/, '');
        el('unit').textContent = '按 18 位精度换算为 ' + digits.slice(0, -18) + (fraction ? '.' + fraction : '') + ' 枚原生币';
        el('fee').textContent = '其中最高执行费为 ' + data.maxExecutionFeeWei + ' Wei';
        details('technical', data, ['gasLimit', ...fees(tx), 'selector', 'dataBytes', 'dataHash']);
        el('result').hidden = false;
        reviewed = {tx, data};
        el('report').focus({preventScroll: true});
        if (matchMedia('(max-width: 920px)').matches) el('report').scrollIntoView({block: 'start'});
    }

    function simulation(data) {
        if (!data || !Object.values(data).every(value => typeof value === 'string') ||
            !Object.keys(reviewed.data).every(key => reviewed.data[key] === data[key]) ||
            !['RETURNED', 'REVERTED'].includes(data.execution) || typeof data.balanceWei !== 'string' ||
            !unsigned.test(data.balanceWei) || typeof data.blockNumber !== 'string' || !unsigned.test(data.blockNumber) ||
            !hash.test(data.blockHash) || /^0x0+$/.test(data.blockHash) || !/^0x(?:[a-fA-F0-9]{2}){0,4096}$/.test(data.returnData) ||
            data.budget !== (BigInt(data.balanceWei) >= BigInt(data.maxTotalWei) ? 'SUFFICIENT' : 'INSUFFICIENT')) throw Error();
        const outcome = data.execution === 'RETURNED' ? '调用已返回，仍需核实返回值。' : '调用被回退。';
        const budget = data.budget === 'SUFFICIENT' ? '余额可覆盖上述原生币预算。' : '余额不足以覆盖上述原生币预算。';
        show('simulation-status', outcome + budget);
        details('observation', data, ['blockNumber', 'blockHash', 'balanceWei', 'returnData']);
        el('observation').hidden = false;
    }

    async function run(simulate) {
        if (simulate && !reviewed) return;
        const tx = simulate ? reviewed.tx : Object.fromEntries(new FormData(form));
        if (simulate) resetSimulation();
        else {
            const demo = !el('sample').hidden;
            invalidate();
            el('sample').hidden = !demo;
            const error = validate(tx);
            if (error) return show('error', error);
        }
        const auth = token();
        if (!auth) return invalidate();
        const button = simulate ? el('simulate') : el('check');
        const status = simulate ? 'simulation-status' : 'error';
        button.disabled = true;
        if (simulate) show(status, '正在请求节点…');
        else button.textContent = '核对中…';
        const operation = new AbortController();
        active = operation;
        const timer = setTimeout(() => operation.abort(), 20000);
        try {
            const path = simulate ? 'simulate_evm_transaction' : 'review_evm_transaction';
            const response = await fetch('/block_chain/v1/' + path, {
                method: 'POST', mode: 'same-origin', credentials: 'omit', redirect: 'error', cache: 'no-store',
                headers: {'Content-Type': 'application/json', access_token: auth},
                body: JSON.stringify(tx), signal: operation.signal
            });
            const result = response.ok ? await response.json() : {code: response.status === 401 || response.status === 403 ? response.status : 0};
            if (active !== operation) return;
            if (result.code === -100 || result.code === 401 || token() !== auth) {
                invalidate();
                el('auth').hidden = false;
                return;
            }
            if (!Number.isInteger(result?.code)) throw Error();
            if (result.code !== 200) {
                const messages = {
                    501: simulate ? '模拟参数无效，请核实节点网络和 Gas 上限。' : '参数无效，请检查地址校验和、调用数据和数值范围。',
                    503: '当前来源未获访问许可。', 403: '账户或来源没有访问权限。',
                    509: '此服务未启用节点模拟。', 515: '无法取得可靠的节点结果，请稍后再试。'
                };
                return show(status, messages[result.code] || '服务暂时不可用，请稍后再试。');
            }
            if (simulate) simulation(result.data);
            else if (validReview(result.data, tx)) present(result.data, tx);
            else throw Error();
        } catch {
            if (active === operation) show(status, '请求失败或返回数据不完整，请重试。');
        } finally {
            clearTimeout(timer);
            if (active === operation) {
                active = null;
                button.disabled = false;
                el('check').textContent = '核对交易';
            }
        }
    }

    form.addEventListener('input', event => {
        if (event.target === field('expectedChainId')) sampleNetwork = false;
        invalidate();
    });
    form.addEventListener('submit', event => { event.preventDefault(); run(false); });
    el('simulate').onclick = () => run(true);
    el('clear').onclick = () => { form.reset(); mode(false); };
    el('legacy').onclick = () => mode(true);
    el('dynamic').onclick = () => mode(false);
    el('transfer').onclick = () => load(sample, true);
    el('approval').onclick = () => load({...sample, data: '0x095ea7b3' + '0'.repeat(24) + '4'.repeat(40) + 'f'.repeat(64)}, true);
    el('json').placeholder = JSON.stringify(sample, null, 2);
    el('paste').onclick = () => el('import').showModal();
    el('cancel').onclick = () => el('import').close();
    el('apply').onclick = importJson;
    el('import').onclose = () => { el('json').value = ''; show('import-error', ''); };
    window.addEventListener('pagehide', () => { invalidate(); form.reset(); el('json').value = ''; });
    window.addEventListener('pageshow', invalidate);
    invalidate();
})();
