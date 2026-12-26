# Java Wallet

单服务钱包后端，保留现有钱包、链查询、充值、提现和调度接口。默认是本地开发模式，不代表可托管真金或已验证所有链。详见 [English README](README.md)。

构建使用固定、校验过的 Tokencore 候选制品，不是正式发行版。见[充值显式确认及候选构建说明](docs/DEPOSIT_DELIVERY.md)。

## 交易和收款地址核对

用已有操作员账户登录，在管理菜单打开以下页面。

- **交易核对**（`/wallet-review.html`）展示收款人、授权对象、代币原始数量、NFT 编号和 EVM 执行费上限。支持普通授权、整组授权、Permit 和 Permit2 额度。可选的节点模拟默认关闭。
- **收款地址核对**（`/receive-review.html`）支持 9 类地址，展示 XRP 标签、Stellar 路由 ID 和 TON 标志。第二份地址仅在当前浏览器逐字符比对。二维码保留完整规范地址，不附加额外备注。

[接口与验收说明](docs/WALLET_REVIEW.md)列出了输入格式、模拟节点配置与测试命令。公开参数会发送到当前服务，切勿提交密钥、助记词或仍可使用的私密签名。核对结果不能证明收款方身份或到账，也不会改变原有提现流程。

## 本地启动

安装 JDK 21 和 Docker Compose v2，在新检出的目录里生成两套随机数据库密码：

```sh
./scripts/prepare-tokencore-candidate.sh  # JDK 21; builds the pinned, SHA-verified core
umask 077
printf 'MYSQL_ROOT_PASSWORD=%s\nDB_PASSWORD=%s\n' "$(openssl rand -hex 24)" "$(openssl rand -hex 24)" > .env
docker compose up -d --build
curl --fail http://127.0.0.1:8080/actuator/health
```

Swagger 在 [127.0.0.1:8080/swagger-ui/index.html](http://127.0.0.1:8080/swagger-ui/index.html)。全新 MySQL 数据卷会自动建表；不会创建默认账户、读取真实密钥、启用链扫描或转出资金。停止用 `docker compose down`，不要退出时删除已有数据。

## 验收与迁移

- 本地需完整 JDK 21：`./gradlew --no-daemon clean check bootJar`。
- 现网升级先分别备份数据库和 keystore，在副本演练。老库如缺 `wallet_chain_config.signing_backend`，核对后执行一次 `db/002_wallet_chain_signing_backend.sql`；不要重放旧导出文件。
- 保留 `access_token` 与现有响应结构，IP 判断不再直接读取请求头。旧示例密码、访问令牌和 RPC 密钥都应轮换。新运营密钥的创建方式见英文文档。
- keystore、后台任务、提现与私钥导出各自显式启用；不要为签名打开导出。Compose 是本地模式，不用于接入真实资金。
- 当前开发版已绑定经 SHA-256 校验的 TokenCore 候选制品；不代表正式版或新增链已在钱包后端启用。链适配与实网/安全审计状态见[迁移记录](docs/MODERNIZATION.md)。
- 使用新版 Bitcoin Core 的独立无私钥观察钱包，可按[迁移记录](docs/MODERNIZATION.md#watch-only-address-import-acknowledgment)显式设置 `WALLET_BITCOIN_DESCRIPTOR_RPC_URL`。不设置时保留原有节点兼容方式；此项不启用支付、不改变充值确认。

## 多链能力发现

认证后可调用 `GET /block_chain/v1/get_chain_capabilities`，查看各链已有后台路由、原生/代币扫描接入状态及逐链登记的币种列表。路由存在不代表已能生产支付、RPC 可用或完成链上验收；响应会明确标注尚未执行网络验收。详见[迁移记录](docs/MODERNIZATION.md#wallet-route-inventory-and-token-catalog)。旧的币种查询接口仍保持兼容。

## 同步监控

同步任务运行时，受 IP 白名单和访问令牌保护的 `GET /admin/monitoring/chain-sync` 可按阶段查看同步次数、耗时和异常。正常返回不代表区块进度推进或资金到账。详见[监控说明](docs/MODERNIZATION.md#chain-synchronization-failure-isolation)。

3.0 的待验收范围与独立交付门槛见[交付清单（英文）](docs/3_0_DELIVERY_GATES.md)。
