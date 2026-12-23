$(document).ready(function () {
    function collectLabel(value) {
        return value === 1 || value === '1' ? '自动归集' :
            value === 0 || value === '0' ? '不自动归集' :
                value == null ? '未设置' : '未知状态（' + value + '）';
    }
    function showDetails(row) {
        const details = $('#infoAddr').empty();
        [
            ['地址', row.address], ['链类型', row.chainType],
            ['钱包编号', row.walletCode], ['归集配置', collectLabel(row.autoCollect)]
        ].forEach(function (item) {
            $('<div>').text(item[0] + '：' + (item[1] == null ? '—' : item[1])).appendTo(details);
        });
        $('#info').modal('show');
    }
    createAdminHistoryTable({
        endpoint: '/admin/get_addr_page',
        status: '#address-list-status', toolbar: '#address-toolbar',
        searchLabel: '搜索全部地址记录', loadError: '地址记录加载失败，请重试。', denied: '无权查看后台地址记录。',
        columns: [
            {field: 'id', title: '#', sortable: true},
            {field: 'address', title: '地址'},
            {field: 'chainType', title: '链类型', sortable: true},
            {field: 'autoCollect', title: '是否自动归集', sortable: true, formatter: collectLabel},
            {field: 'walletCode', title: '钱包编号'},
            {field: 'createdAt', title: '创建时间', sortable: true},
            {field: 'details', title: '查看',
                formatter: function () { return '<button type="button" class="btn btn-info btn-sm show-address-details">详情</button>'; },
                events: {'click .show-address-details': function (event, value, row) { showDetails(row); }}
            }
        ]
    });
});
