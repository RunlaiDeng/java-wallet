// The administration page uses real database pages, not a client-side copy
// of the full history. All values are displayed as text, never as HTML.
$(document).ready(function () {
    const status = $('#deposit-list-status');
    function showError(message) {
        status.text(message || '充值记录加载失败，请重试。').removeClass('d-none');
    }
    function clearError() {
        status.empty().addClass('d-none');
    }
    if ($.cookie('access_token') == null) return;
    $('#dataTable').bootstrapTable({
        url: baseUrl + '/admin/get_transaction_page',
        method: 'get',
        dataType: 'json',
        ajaxOptions: {headers: {access_token: $.cookie('access_token')}},
        toolbar: '#deposit-toolbar',
        showToggle: true,
        showFullscreen: true,
        showColumns: true,
        showRefresh: true,
        pagination: true,
        sidePagination: 'server',
        paginationLoop: false,
        pageSize: 25,
        pageList: [10, 25, 50, 100],
        search: true,
        searchTimeOut: 350,
        sortName: 'id',
        sortOrder: 'desc',
        cache: false,
        escape: true,
        formatSearch: function () { return '搜索全部充值记录'; },
        queryParams: function (params) {
            const size = params.limit || 25;
            return {
                page: Math.floor((params.offset || 0) / size),
                size: size,
                search: params.search || '',
                sort: params.sort || 'id',
                order: params.order || 'desc'
            };
        },
        responseHandler: function (response) {
            if (response && response.code === 200 && response.data &&
                Array.isArray(response.data.rows) && Number.isSafeInteger(response.data.total) && response.data.total >= 0) {
                clearError();
                return {total: response.data.total, rows: response.data.rows};
            }
            showError(response && response.msg);
            if (response && response.code === -100) handleErrorData(response);
            return {total: 0, rows: []};
        },
        onLoadError: function (httpStatus, xhr) {
            if (xhr && xhr.statusText === 'abort') return;
            showError(httpStatus === 403 ? '无权查看后台充值记录。' : '充值记录加载失败，请重试。');
        },
        columns: [
            {field: 'id', title: '#', sortable: true},
            {field: 'hash', title: '交易hash'},
            {field: 'address', title: '地址'},
            {field: 'chainType', title: '链类型', sortable: true},
            {field: 'tokenSymbol', title: '代币类型', sortable: true},
            {field: 'amount', title: '数量'},
            {field: 'createdAt', title: '创建时间', sortable: true}
        ]
    });
});
