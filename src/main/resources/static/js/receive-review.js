(() => {
    'use strict';
    const el = id => document.getElementById(id);
    const standard = {MAINNET: '主网', TESTNET: '测试网'};
    // Samples are public vectors mirrored in ReceiveAddressReviewTest. They are never sent on load.
    const profiles = {
        EVM: ['Ethereum / EVM', '链 ID', '输入独立确认的十进制链 ID，例如以太坊主网为 1。仅核对 0x 地址。', '1', '0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed'],
        XDC: ['XDC', {'50':'主网 · 50','51':'Apothem · 51'}, '可使用 xdc 或 0x 前缀，规范地址保留 xdc。', '50', 'xdc5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed'],
        BITCOIN: ['Bitcoin', {MAINNET:'主网', TESTNET_OR_SIGNET:'Testnet / Signet', REGTEST:'Regtest'}, '支持原生隔离见证和 Taproot 地址，不含旧版 Base58。', 'MAINNET', 'bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0'],
        BCH: ['Bitcoin Cash', {...standard, REGTEST:'Regtest'}, '使用含网络前缀的完整 CashAddr 地址。', 'MAINNET', 'bitcoincash:qr6m7j9njldwwzlg9v7v53unlr4jkmx6eylep8ekg2'],
        SOLANA: ['Solana', {...standard, DEVNET:'Devnet'}, '仅检查 Base58 公钥格式。请确认是正确的收款账户。', 'MAINNET', '5vftMkHL72JaJG6ExQfGAsT2uGVHpRR7oTNUPMs68Y2N'],
        TON: ['TON', standard, '使用带网络和退回标记的友好地址。', 'MAINNET', 'EQDKbjIcfM6ezt8KjKJJLshZJJSqX7XOA4ff-W72r5gqPrHF'],
        XRP: ['XRP Ledger', {MAINNET:'主网', TEST_NETWORK:'测试网络'}, '支持经典地址和含目标标签的 X-address。', 'MAINNET', 'X7CVZEg12VpRRQC7Q4haXEkEtncrsp3zAArbDLm7cg8Ntfr'],
        STELLAR: ['Stellar', standard, '支持 G 地址和含路由 ID 的 M 地址。', 'MAINNET', 'GBSMGCAV74TNLRFP7DQRE5FDR3LN2BKTASO2JQIDOKUVOW32O5UQSZWQ'],
        SS58: ['SS58', 'SS58 前缀', '仅支持 AccountId32。填写十进制前缀，例如 Polkadot 为 0，Kusama 为 2。', '2', 'HNZata7iMYWmk5RvZRTiAsSDhV8366zq2YGb3tLH5Upf74F']
    };
    const warning = {
        NETWORK_NOT_ENCODED: '地址未编码所选网络，请另外确认网络。',
        SHARED_NETWORK_PREFIX: '多个网络可共用此前缀，请单独确认具体网络。',
        UNIFORM_CASE: '原地址大小写一致，未要求校验和。请核实原文。',
        CHECK_DESTINATION_TAG: '请向收款方确认是否还需要目标标签（Destination Tag）。',
        CHECK_MEMO: '请确认收款方是否要求额外的 Memo。',
        NO_CHECKSUM: '此格式缺少校验和，请通过另一渠道比对全文。',
        ZERO_ADDRESS: '零地址，切勿用作普通收款地址。',
        SYSTEM_PROGRAM: '这是 Solana 系统程序地址，请勿作为个人收款地址。'
    };
    const facts = {
        address:'规范地址', destinationTag:'目标标签 · Destination Tag', muxedId:'路由 ID',
        bounceable:'允许退回', testOnly:'仅测试网', rawAddress:'原始地址', classicAddress:'基础地址（不含标签）',
        baseAccount:'基础账户（不含路由 ID）', evmAddress:'对应 0x 地址'
    };
    const form = el('address-form');
    const family = el('family');
    const sampleAddresses = new Set(Object.values(profiles).map(p => p[4]));
    const clean = value => typeof value === 'string' && /^[!-~]{1,128}$/.test(value);
    const auth = () => {
        const item = document.cookie.split(/;\s*/).find(c => c.startsWith('access_token='));
        try { return item && decodeURIComponent(item.slice('access_token='.length)); }
        catch { return null; }
    };
    let pending;
    function reset() {
        pending?.abort();
        pending = null;
        el('report').classList.remove('alert');
        el('result').hidden = el('error').hidden = el('code').hidden = el('qr-actions').hidden = true;
        el('qr-toggle').setAttribute('aria-expanded', 'false');
        el('qr-toggle').textContent = '显示地址二维码';
        el('qr').width = 0;
        el('facts').replaceChildren();
        el('warnings').replaceChildren();
        el('scope').textContent = '核对结果';
        el('kind').textContent = '等待输入地址';
        el('network').textContent = '';
        el('subtitle').textContent = '支持 9 类地址格式，核对过程不连接区块链节点。';
        el('guide').hidden = false;
        el('sample').hidden = !sampleAddresses.has(el('address').value);
        el('check').disabled = !auth();
        el('check').textContent = '核对地址';
        el('auth').hidden = !!auth();
    }
    function choose() {
        const [, options, hint] = profiles[family.value];
        const custom = typeof options === 'string';
        el('network-label').textContent = custom ? options : '网络';
        el('custom').disabled = el('custom').hidden = !custom;
        el('profile').disabled = el('profile').hidden = custom;
        el('custom').value = '';
        el('profile').replaceChildren();
        if (!custom) {
            el('profile').required = true;
            el('profile').add(new Option('请选择网络', ''));
            for (const [id, name] of Object.entries(options)) el('profile').add(new Option(name, id));
        }
        el('format-tip').textContent = hint;
        el('reference').value = el('address').value = '';
        reset();
    }
    function warn(message, high = false) {
        const li = document.createElement('li');
        li.textContent = message;
        if (high) li.className = 'high';
        el('warnings').append(li);
    }
    function qr(bits) {
        const side = Math.sqrt(bits.length);
        if (!Number.isInteger(side) || side < 29 || side > 89 || /[^01]/.test(bits)) return;
        const canvas = el('qr');
        const scale = Math.floor(256 / side);
        canvas.width = canvas.height = scale * side;
        const ctx = canvas.getContext('2d');
        ctx.fillStyle = 'white';
        ctx.fillRect(0, 0, canvas.width, canvas.height);
        ctx.fillStyle = '#000';
        for (let i = 0; i < bits.length; i++) {
            if (bits[i] === '1') ctx.fillRect((i % side) * scale, Math.floor(i / side) * scale, scale, scale);
        }
        el('qr-actions').hidden = false;
    }
    function display(data, input, reference) {
        if (!data || data.family !== input.family || data.network !== input.network ||
            !clean(data.address) || !clean(data.format) || typeof data.warnings !== 'string' ||
            !Object.values(data).every(v => typeof v === 'string')) throw new Error();
        const codes = data.warnings.split(',').filter(Boolean);
        const mismatch = reference && reference !== input.address;
        const stop = mismatch || codes.some(code => ['ZERO_ADDRESS','SYSTEM_PROGRAM'].includes(code));
        const isSample = sampleAddresses.has(data.address) || sampleAddresses.has(input.address);
        el('report').classList.toggle('alert', !!stop);
        el('scope').textContent = profiles[input.family][0] + ' · ' + data.format;
        el('network').textContent = input.network;
        el('kind').textContent = mismatch ? '两份地址不一致' : stop ? '请停止并确认收款方' : '格式符合所选规则';
        el('subtitle').textContent = !reference ? '尚未比对独立来源的地址。' :
            mismatch ? '含有差异，请重新向收款方核实。' : '两份输入原文逐字符一致。';
        if (mismatch) {
            let i = 0;
            while (reference[i] === input.address[i]) i++;
            warn('第 ' + (i + 1) + ' 个字符起有差异（含大小写）。', true);
        }
        if (isSample) warn('公开测试示例，请勿转账。', true);
        for (const code of codes) warn(warning[code] || code, ['ZERO_ADDRESS','SYSTEM_PROGRAM'].includes(code));
        for (const [key, label] of Object.entries(facts)) {
            if (!Object.hasOwn(data, key)) continue;
            const row = document.createElement('div');
            const term = document.createElement('dt');
            const value = document.createElement('dd');
            term.textContent = label;
            value.textContent = data[key] === 'true' ? '是' : data[key] === 'false' ? '否' : data[key];
            row.append(term, value);
            el('facts').append(row);
        }
        if (!isSample && !stop && data.qrModules) qr(data.qrModules);
        el('guide').hidden = true;
        el('result').hidden = false;
        el('report').focus({preventScroll:true});
        if (matchMedia('(max-width: 920px)').matches) el('report').scrollIntoView({block:'start'});
    }
    function error(message) {
        el('error').textContent = message;
        el('error').hidden = false;
    }
    form.addEventListener('submit', async event => {
        event.preventDefault();
        reset();
        const token = auth();
        if (!token) return;
        const input = {family:family.value, network:el('custom').disabled ? el('profile').value : el('custom').value, address:el('address').value};
        const reference = el('reference').value;
        if (!clean(input.address) || !clean(input.network) || (reference && !clean(reference))) {
            error('请检查长度、空格、换行或不可见字符。');
            return;
        }
        const call = pending = new AbortController();
        const timer = setTimeout(() => call.abort(), 10000);
        el('check').disabled = true;
        el('check').textContent = '核对中…';
        try {
            const response = await fetch('block_chain/v1/review_receive_address', {
                method:'POST', mode:'same-origin', credentials:'omit', redirect:'error', cache:'no-store',
                headers:{'Content-Type':'application/json', access_token:token},
                body:JSON.stringify(input), signal:call.signal
            });
            const payload = await response.json();
            if (pending !== call || auth() !== token) return;
            if (payload.code === -100) el('auth').hidden = false;
            else if (payload.code === 501) error('地址、校验和或网络标记不符合所选规则，请核实完整输入。');
            else if (response.ok && payload.code === 200) display(payload.data, input, reference);
            else error('未获得核对结果，请检查登录状态和访问权限。');
        } catch {
            if (pending === call) error('未能完成核对，请检查连接或登录状态。');
        } finally {
            clearTimeout(timer);
            if (pending === call) {
                pending = null;
                el('check').disabled = !auth();
                el('check').textContent = '核对地址';
            }
        }
    });
    for (const [value, [label]] of Object.entries(profiles)) family.add(new Option(label, value));
    family.addEventListener('change', choose);
    form.addEventListener('input', reset);
    form.addEventListener('change', reset);
    el('example').addEventListener('click', () => {
        const [, , , network, address] = profiles[family.value];
        el(el('custom').disabled ? 'profile' : 'custom').value = network;
        el('reference').value = '';
        el('address').value = address;
        reset();
    });
    el('clear').addEventListener('click', choose);
    el('qr-toggle').addEventListener('click', event => {
        el('code').hidden = !el('code').hidden;
        event.currentTarget.setAttribute('aria-expanded', String(!el('code').hidden));
        event.currentTarget.textContent = el('code').hidden ? '显示地址二维码' : '隐藏二维码';
    });
    window.addEventListener('pagehide', () => {
        el('reference').value = el('address').value = '';
        reset();
    });
    window.addEventListener('pageshow', reset);
    choose();
})();
