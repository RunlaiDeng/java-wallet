// Shared server-paginated administration views; no mutation or key operations.
(function (global) {
    'use strict';
    global.createAdminHistoryTable = function (options) {
        if ($.cookie('access_token') == null) return;
        const status = $(options.status);
        function showError(message) {
            status.text(message || options.loadError).removeClass('d-none');
        }
        function clearError() { status.empty().addClass('d-none'); }
        $('#dataTable').bootstrapTable({
            url: baseUrl + options.endpoint,
            method: 'get',
            dataType: 'json',
            ajaxOptions: {headers: {access_token: $.cookie('access_token')}},
            toolbar: options.toolbar,
            showToggle: true, showFullscreen: true, showColumns: true, showRefresh: true,
            pagination: true, sidePagination: 'server', paginationLoop: false,
            pageSize: 25, pageList: [10, 25, 50, 100],
            search: true, searchTimeOut: 350,
            sortName: 'id', sortOrder: 'desc', cache: false, escape: true,
            formatSearch: function () { return options.searchLabel; },
            queryParams: function (params) {
                const size = params.limit || 25;
                return {
                    page: Math.floor((params.offset || 0) / size), size: size,
                    search: params.search || '', sort: params.sort || 'id', order: params.order || 'desc'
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
                showError(httpStatus === 403 ? options.denied : options.loadError);
            },
            columns: options.columns
        });
    };
})(window);
