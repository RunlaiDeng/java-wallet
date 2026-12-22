package com.wallet.biz.dict

/**
 * System configuration keys (stored in `config` table). [defaultValue] seeds new installs when missing.
 */
enum class SysConfigKey(
    var defaultValue: String,
    var description: String,
    var group: String
) {
    HSM_URL("http://127.0.0.1:8080", "Legacy HSM URL (in-process mode may ignore)", "全局"),
    ETH_RPC_URL("http://127.0.0.1:8545", "eth RPC地址", "以太坊"),
    OMNI_RPC_URL("http://127.0.0.1:8332", "omni RPC地址", "比特币"),
    DASH_RPC_URL("http://127.0.0.1:8332", "dash RPC地址", "达世"),
    LTC_RPC_URL("http://127.0.0.1:8332", "ltc RPC地址", "莱特币"),
    BCH_RPC_URL("http://127.0.0.1:8332", "bch RPC地址", "比特现金"),
    BSV_RPC_URL("http://127.0.0.1:8332", "bsv RPC地址", "比特币SV"),
    DOGE_RPC_URL("http://127.0.0.1:8332", "doge RPC地址", "狗狗币"),
    EOS_RPC_URL("http://127.0.0.1:8888", "eos RPC地址", "柚子"),
    TRX_API_URL("http://127.0.0.1:8090", "trx HTTP API地址", "波场"),
    ETH_SCAN_BACK("12", "以太坊回扫高度数", "以太坊"),
    ETH_GAS_LEVEL("fast", "以太坊手续费等级 fast average safeLow", "以太坊"),
    ETH_GAS_FALLBACK_URL("", "Optional HTTP JSON URL for gas price fallback (empty = disabled)", "以太坊"),
    BTC_SCAN_BACK("6", "比特币回扫高度数", "比特币"),
    BTC_GAS_LEVEL("fastestFee", "比特币手续费等级 fastestFee halfHourFee hourFee", "比特币"),
    GAS_PROP("1", "gas使用比例，范围0-1", "全局"),
    LOG_LEVEL("1", "0-9 log等级", "全局"),
    ERROR_LEVEL("0", "0 展示错误信息 |1 展示堆栈", "全局"),
    TRX_SCAN_BACK("12", "波场回扫高度数", "波场"),
    DEPOSIT_POST_NOTIFY_SALT("", "充值同步post数据盐值", "充值通知"),
    DEPOSIT_POST_NOTIFY_URL("", "充值同步post数据地址", "充值通知"),
    DEPOSIT_NOTIFY_MODE("", "充值同步模式 post rabbitmq", "充值通知"),

    SCHEDULER_DEPOSIT_SCAN_ENABLED("false", "充值扫描任务开关", "任务调度"),
    SCHEDULER_DEPOSIT_SCAN_MS("15000", "充值扫描任务间隔毫秒", "任务调度"),
    SCHEDULER_CHAIN_SYNC_ENABLED("false", "区块同步任务开关", "任务调度"),
    SCHEDULER_CHAIN_SYNC_MS("20000", "区块同步任务间隔毫秒", "任务调度"),
    SCHEDULER_SWEEP_ENABLED("false", "归集任务开关", "任务调度"),
    SCHEDULER_SWEEP_MS("30000", "归集任务间隔毫秒", "任务调度"),
    SCHEDULER_FEE_SUPPLY_ENABLED("false", "手续费补充任务开关", "任务调度"),
    SCHEDULER_FEE_SUPPLY_MS("30000", "手续费补充任务间隔毫秒", "任务调度"),

    SWEEP_ENABLED("false", "归集开关", "归集配置"),
    SWEEP_TO_ADDRESS("", "归集地址", "归集配置"),
    SWEEP_MIN_AMOUNT("0", "最小归集金额", "归集配置"),
    WITHDRAW_ENABLED("false", "提现开关", "提现配置"),
    WITHDRAW_MAX_AUTO_AMOUNT("0", "自动提现上限", "提现配置"),
    WITHDRAW_DAILY_LIMIT("0", "每日提现限额", "提现配置"),
    FEE_SUPPLY_ENABLED("false", "手续费补充开关", "手续费配置"),
    FEE_SUPPLY_FROM_ADDRESS("", "手续费补充地址", "手续费配置"),
    FEE_SUPPLY_MIN_GAS_BALANCE("0", "最小gas余额", "手续费配置");
}
