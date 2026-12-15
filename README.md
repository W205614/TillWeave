# TillWeave

TillWeave 面向多门店企业的运营人员和店长，用于核查销售变化、数据缺口和经营异常。当前可验证企业、区域和门店的数据隔离，尚无业务页面、导入或模型调用。

## 快速验证

安装 Docker（Linux 容器）和 POSIX shell，在仓库根目录运行以下命令。Windows 可使用 Git Bash。

```sh
sh db/test.sh
```

脚本在无网络、无端口映射的 PostgreSQL 18.7 临时容器中初始化空库、连续迁移两次并使用两个受限身份运行断言。退出码为 0 表示验证通过。只挂载只读的 `db/`，数据在内存中，容器停止后丢弃。测试使用的本地信任认证仅适用于这个隔离容器。

两家企业可复用门店编码，企业内部编码唯一。门店只能关联本企业区域。API 可维护组织，Worker 只读组织。服务端须验证成员身份并在事务内通过参数化的 `SELECT set_config('tw.tenant_id', ?, true)` 设置企业 UUID。无上下文时业务行不可见。能任意执行 SQL 的调用者也能改变此设置，行级策略不能替代身份验证或门店授权。

## 历史归属与营业时间

迁移 002 为已有区域和门店设置启用状态，不推断历史日历和商品信息。SKU 编码在企业内唯一，取事件时刻之前或正好生效的最后一条 `tw.sku_version`。无匹配版本时缺少商品信息。

`tw.store_calendar` 按企业、门店、上海自然日追加修订，记录该日归属区域和有序、不重叠的左闭右开班次。跨午夜班次在涉及的日期分别写入原始区间。`tw.calendar_day` 按最新修订保留原班次并计算切分后的营业区间。空班次表示确认停业，缺少日历行表示未知。历史结果需保留所用修订号。当前组织启用状态不改变旧日历。

## 生成合成批次

使用 Python 3.13 标准库生成独立目录，命令不会写入数据库。目标目录必须尚不存在。

```sh
python -m demo.generate .local/partial
python -m demo.generate .local/complete --stage complete
python -m unittest demo.test_generate
```

演示日为 2026-12-08，比较 18:00 至 20:00 与上周同段。按 `partial`、`complete`、`next`、`review` 顺序分别生成快照。首份中甲企业 A 店净销售从 1960 元降至 1260 元。B 店已收 900 元，仍缺第二片，补齐后为 1800 元。后两阶段分别增加次日及一周后记录。

`first` 和 `second` 分属甲乙企业，复用 A 店编码、批次号与订单号。企业身份由受理方确定，文件不携带租户标识。`refund` 和 `correction` 是单独测试的退款主导和已发布后更正场景，不能混入主场景。隔离空库可由 tw_api 显式运行 `db/test/demo.sql` 初始化两家企业的组织、商品与日历，切勿在已有业务库执行。

每个批次的 `manifest.json` 列出预期文件、行数、金额控制总数（分）、窗口与截止时间。空退款文件保留表头并声明零行。时间均带东八区偏移，文件为 UTF-8。当前仅生成源数据，尚未入账。

## 启动开发数据库

在 shell 中从本机机密管理器提供不同的单行随机值 `TW_DB_ADMIN` 与 `TW_DB_MIGRATE`，同一卷始终使用首次初始化时的值。Compose 以机密文件提供给服务，迁移服务只读取自己的机密。数据库不映射宿主端口。

```sh
docker compose config -q
docker compose up -d db
docker compose run --rm migrate
docker compose ps
docker compose stop
```

仅在迁移退出码为 0 时继续。若失败，请检查迁移输出和数据库日志，保留原卷。更改环境变量不会更改已有库的密码。此配置仅启动开发数据库，未启用业务角色的网络认证。

参见[贡献说明](CONTRIBUTING.md)、[安全政策](SECURITY.md)与 [MIT 许可](LICENSE)。
