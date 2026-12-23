$(document).ready(function () {
    function typeLabel(value) {
        const labels = {'100': '提现', '200': '归集', '300': '发送gas手续费'};
        return Object.prototype.hasOwnProperty.call(labels, String(value)) ? labels[String(value)] :
            value == null ? '未设置' : '未知类型（' + value + '）';
    }
    createAdminHistoryTable({
        endpoint: '/admin/get_withdraw_page',
        status: '#withdraw-list-status', toolbar: '#withdraw-toolbar',
        searchLabel: '搜索全部提现记录', loadError: '提现记录加载失败，请重试。', denied: '无权查看后台提现记录。',
        columns: [
            {field: 'id', title: '#', sortable: true},
            {field: 'hash', title: '交易hash'},
            {field: 'fromAddress', title: '转出地址'},
            {field: 'toAddress', title: '转入地址'},
            {field: 'amount', title: '数量', sortable: true},
            {field: 'chainType', title: '链类型', sortable: true},
            {field: 'tokenSymbol', title: '代币类型', sortable: true},
            {field: 'withdrawType', title: '交易类型', sortable: true, formatter: typeLabel},
            {field: 'createdAt', title: '创建时间', sortable: true}
        ]
    });
});
