# TillWeave

TillWeave 面向多门店企业的运营人员和店长，用于核查销售变化、数据缺口和经营异常。当前可验证企业、区域和门店的数据隔离，尚无业务页面、导入或模型调用。

## 快速验证

安装 Docker（Linux 容器）和 POSIX shell，在仓库根目录运行以下命令。Windows 可使用 Git Bash。

```sh
sh db/test.sh
```

脚本在无网络、无端口映射的 PostgreSQL 18.7 临时容器中初始化空库、连续迁移两次并使用两个受限身份运行断言。退出码为 0 表示验证通过。只挂载只读的 `db/`，数据在内存中，容器停止后丢弃。测试使用的本地信任认证仅适用于这个隔离容器。

两家企业可复用门店编码，企业内部编码唯一。门店只能关联本企业区域。API 可维护组织，Worker 只读组织。服务端须验证成员身份并在事务内通过参数化的 `SELECT set_config('tw.tenant_id', ?, true)` 设置企业 UUID。无上下文时业务行不可见。能任意执行 SQL 的调用者也能改变此设置，行级策略不能替代身份验证或门店授权。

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
