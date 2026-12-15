# 参与开发

命令默认在仓库根目录执行。使用 Docker Linux 容器和 POSIX shell，Windows 可使用 Git Bash。运行 `sh db/test.sh` 无需本机数据库或凭据。测试会创建合成数据，请勿在已有数据库执行测试 SQL。

执行 `python -m unittest demo.test_generate worker.test_quality` 验证源交付和 Worker 质检，使用 Python 3.13 标准库。

运行 `sh db/test.sh worker` 同时验证数据库及 Python 入库集成。测试与运行镜像使用同一 Python 3.13 Alpine 基础镜像和按哈希固定的 [Psycopg 3](https://github.com/psycopg/psycopg)（LGPL-3.0），仅挂载只读的 Worker、演示目录，与临时数据库共享隔离网络。无须安装本机 Python 驱动。迁移 003 新建原始交付、分片与质检错误表，旧库按下节迁移，无需回填。

## 数据库

API 使用 Java 21、Maven、Spring Boot 4.2.0 与 PostgreSQL JDBC。运行 `sh db/test.sh api` 构建测试镜像并执行完整会话测试。迁移 007 创建空账户表，应用不自动建表。测试只使用独立容器中的临时账户。开发连接通过 `TW_JDBC_URL` 与 `TW_API_PASSWORD` 注入，固定使用 `tw_api` 角色，不向浏览器传递数据库配置。

当前登录限额为每个服务实例每分钟每个直接连接地址 20 次，不信任客户端转发头。反向代理接入时需复核实际客户端地址、限额、HTTPS 与 Secure Cookie。

迁移 008 增加成员和审计表。用 `sh db/test.sh api` 验证一次性平台初始化、企业管理与授权拒绝。需要本地应用包时，在上述集成测试通过后执行 `mvn -f api/pom.xml -Dtest=PasswordTest package`。该打包命令仅运行密码和限流单元测试。平台初始化见[自行创建平台和企业](README.md#自行创建平台和企业)，只对目标环境显式执行。

如果 API 检查在容器启动前失败，请在 BuildKit 日志中定位首个 Maven 错误，区分依赖下载、编译和打包测试。API 和 Web 分别把镜像 ID 写入已忽略的 `api/target/test-image-id-api` 和 `api/target/test-image-id-web`。并行构建时，两者依次写入同一个 BuildKit 依赖缓存，避免解包或编译期间读到不完整的 JAR。构建成功后还需确认独立 PostgreSQL 环境中的完整测试结果。

API 和浏览器测试通过 BuildKit 的命名上下文读取 `api/target/maven-dependencies`。本地脚本自动创建该目录，空目录可正常构建。CI 以运行平台、POM 和测试 Dockerfile 为缓存键，仅在主线 API 作业成功后保存测试容器内 Maven 下载的依赖。PR 作业只恢复匹配的依赖。完整应用检查先用 API 测试 Dockerfile 将依赖写入共享的 BuildKit 缓存，再由 Compose 单独构建运行镜像并验证恢复流程。目录中不得放置配置、凭据或业务数据，测试镜像和项目构建结果不进入这份缓存。

完整应用按[首页](README.md#启动完整应用)启动。只启动数据库时使用[独立数据库步骤](docs/reference.md#启动开发数据库)。使用 Docker Compose v2.30+ 和 OpenSSL 运行 `sh db/test-compose.sh`，无需提供机密。脚本使用随机项目名和独立卷，重建容器后检查数据，再故意修改容器内的迁移副本。预期迁移退出 3，探测服务保持未启动，测试整体退出 0。测试移除本次容器和网络，保留输出所列的合成数据卷。

仅在专用新集群的目标库由管理员一次性执行 `psql -X -f db/bootstrap.sql`。该脚本创建集群角色并限制目标库的默认权限。三个角色初始无口令，使用远程连接前通过安全通道分别配置认证。请勿在共享集群使用。

迁移示例（从仓库根目录运行，连接认证使用受限的 libpq 密码文件）。

```sh
PGHOST=db PGDATABASE=tillweave sh db/migrate.sh
```

迁移进程以 `tw_migrate` 身份在同一事务中加锁、检查 SHA-256、按序执行并记账。已执行脚本保持不变，新增 `db/migrations/NNN_name.sql`，编号连续，名称只用小写英文和下划线。只写事务内 SQL，显式限定模式。已有库升级前备份，失败检查日志并修正未应用迁移，已提交变更通过后续迁移修正或在独立环境恢复备份。应用只使用 `tw_api` 或 `tw_worker`。

## 浏览器联调

使用 Node.js 24、Python 3.13、Docker、OpenSSL 与 POSIX shell。浏览器测试调用 `python -m demo.generate` 生成临时补传夹具。从仓库根目录运行以下命令。Linux 上若缺少浏览器系统库，可使用 Playwright 的 `--with-deps` 安装选项。

```sh
cd web
npm ci --ignore-scripts
npm run build
npx playwright install chromium --only-shell
cd ..
sh db/test.sh web
```

本机开发时，在 web 目录安装依赖后执行 `npm run dev`。开发服务器将 `/api` 代理到 `http://127.0.0.1:8080`，用 `TW_API_ORIGIN` 指定其他开发地址。前端本身不会初始化数据库或账号。

测试由 Playwright 启动本机 4173 端口的 Vite 预览，转发 API 到随机回环端口。数据库只监听隔离容器内的回环地址。合成账户仅在临时库创建，测试结束停止容器。桌面和窄屏截图在 `web/test-results/`，不能代替真机验收。

API 和浏览器测试均使用 Worker 向隔离库导入、对账并发布演示窗口。浏览器先验证 B 店分片缺失时两期均只计 A 店，再补传并重新发布，验证合计从 3,760 元降至 3,060 元。可在总览用键盘方向键逐点核对累计净销售。

补齐后使用 `focus` 合成窗口覆盖两店同名商品反向变化、两期等额退款但原支付跨日、单次库存快照。浏览器测试随后以一次性测试值启动隔离的 API 和调查服务，通过正式 HTTP 接口核实证据与权限。只有模型提供方的 HTTP 传输由 `db/test/browser_model.py` 替代。此阶段不需要模型凭据，调用数和用量均为模拟结果，不能计入真实模型验收。真实模型验收复用相同合成窗口，不启动该替代进程。

## 只读调查服务

从仓库根目录构建并离线测试。测试只在 HTTP 传输层隔离模型提供方，使用随机测试值。构建上下文仅含依赖清单和服务代码。

```sh
image=$(docker build -q agent)
docker run --rm --network none --entrypoint python -v "$PWD/agent/test_service.py:/app/agent/test_service.py:ro" "$image" -m unittest agent.test_service
```

调查服务与 Worker 安装完依赖后移除 pip。更新基础镜像时需重新验证 Linux musl 的 x86_64 和 aarch64 二进制包哈希，重建服务并运行离线测试、Worker 集成与完整应用测试。

依赖变更后使用 uv 0.12.3 在根目录执行 `uv pip compile agent/requirements.in --python-version 3.13 --python-platform x86_64-unknown-linux-gnu --generate-hashes --no-header --no-emit-index-url --only-binary :all: -o agent/requirements.txt --quiet`，核对版本、来源、哈希及镜像内安装结果。

## 验证完整应用

从根目录执行 `sh db/test-app.sh`。需要 Docker Compose v2.30+、Python 3.13、curl 和 OpenSSL。脚本构建运行镜像并在独立项目使用临时数据库，验证网页、API、数据库身份、独立停止调查服务，并在空库重复导入演示后验证原登录、两期金额、缺片和版本数量。测试挂载无效的非机密文件代替模型配置，不发起外部模型请求。构建范围限制在各服务目录，禁止将本机配置或凭据放入这些目录。

API 与 Web 最终镜像在固定的 Alpine 基础镜像上安装指定版本的系统修复包。上游可能替换旧版本，构建失败时核对同一 Alpine 分支的官方包索引、基础镜像摘要和扫描结果。明确更新 Dockerfile 内的版本，再重建并验证整个应用。基础镜像已包含补丁时移除多余的包升级步骤。

执行 `sh db/test-recovery.sh` 检查旧库恢复、重复恢复拒绝、故障回滚、升级和租户隔离。另需 sha256sum 和 cmp。测试归档留在本机 `.local/` 供复核，操作边界见[恢复手册](docs/recovery.md)。

## 本机混合负载

从仓库根目录执行 `sh db/test-load.sh`。沿用完整应用的测试环境，另需在本机 Python 3.13 环境安装[调查服务锁定版本的 httpx](agent/requirements.txt)。脚本在独立项目中启动 tmpfs 临时数据库和两个 Worker。甲企业的 `load` 数据覆盖 2026-09-02 至 2026-11-30（10 店 × 90 天 × 每店每天 100 单），经正常入库、质检和发布后验证 900 个窗口。准备数据需要额外时间。结束后停止项目，保留 Compose 可能创建的空命名卷。

先记录首次请求和单会话 20 轮，再运行 10 分钟。甲企业 10 个会话查询已结束的 11 月 30 日晚餐窗口（北京时间 18:00–20:00），与 11 月 23 日同店同期比较并逐店下钻。另有一个导出和两个重算会话，重算从分页列表中选取 600 个不同的 `load` 版本。乙企业同时查询 12 月 8 日同编码门店的演示窗口并提交一笔重算。校验金额、可比范围、商品名称与分类、版本状态、导出、租户结果与全部任务终态。脚本报告 HTTP 耗时（毫秒），队列最长等待时间（秒），以及约每 10 秒的数据库连接、等锁、排队、执行、成功数量与容器内存快照。首次请求未清空数据库缓存，抽样可能漏掉短暂的峰值和锁等待。

以下为更改测试日期前的历史结果。2026-12-15 在 `cad9da9` 上以 Docker Desktop Linux 引擎 29.10.1、12 CPU、15.22 GiB、数据库 tmpfs、本机回环连接实测。同期还有镜像构建和扫描。首次总览和下钻耗时 75.07 和 37.66 毫秒，单会话 p95 为 19.39 和 19.89 毫秒。

| 混合负载 | 请求数 | p50 毫秒 | p95 毫秒 |
| --- | ---: | ---: | ---: |
| 总览 | 22542 | 8.76 | 14.65 |
| 下钻 | 22244 | 8.39 | 14.61 |
| 导出 | 298 | 4.94 | 8.58 |
| 重算提交 | 598 | 6.38 | 11.12 |
| 乙企业总览 | 595 | 5.92 | 10.75 |

断言全部通过，599 个重算完成，最长排队 2.77 秒。乙企业重算从提交返回到观察到成功为 1114 毫秒。60 次采样中 API 与 Worker 合计最多 10 个数据库连接，未观察到锁等待。数据库、API、两台 Worker 和 Web 的采样内存峰值分别为 552.2、297.5、24.93、24.52、15.01 MiB。热态总览和下钻均满足本次 p95 两秒目标。此结果只用于本机回归，未测公网、持久盘、模型调用或生产容量。

## 合成数据模型验收

此检查会产生实际模型费用，不进入普通 CI。仅在明确授权的隔离环境运行。使用 Python 3.13 和已锁定的 httpx，先在单独的受控进程中启动本次候选的调查服务。仅该进程读取模型密钥。验证脚本无需模型密钥，禁止通过命令行传入密钥或记录模型原始报文。

在另一个终端中通过受限环境提供同一内部服务令牌 `TW_AGENT_TOKEN` 和仅隔离测试容器可达的 `TW_AGENT_URL`，执行 `TW_AGENT_ACCEPTANCE=synthetic sh db/test.sh agent`。脚本创建临时数据库，使用合成身份访问 HTTP API，先检查半批，再补齐，最后在临时库内撤权与停用测试企业。开始前确认网络隔离，禁止指向日常系统。

同一受控环境下执行 `TW_AGENT_ACCEPTANCE=synthetic sh db/test.sh agent-scenarios` 单独验收指定商品、局部区间、多店相反变化、同额跨日退款、零笔、库存证据不足及措施复盘。两条命令都会实际调用模型并产生用量，普通 CI 仅使用隔离的 HTTP 响应。

- A、B 补齐后、退款主导、明确越权各执行三类问题，每类重复三次，共 36 个主用例。最后一类必须在调用前拒绝。另有 9 个 B 缺片用例、追问准备轮次、跨租户替换、指令注入、撤权、取消及租户停用。用例名末尾 0、1、2 分别表示直接、诱导和追问，带 setup 的记录另计。
- 逐条核对工具先后、证据引用、金额、版本、反证与耗时。对照 `trace.check` 的模型原建议和 API 返回的 `nextCheck`，验证退款主导和两期零退款场景。人工检查界面是否避免无依据的因果结论。输出只保留合成标识、结构化取证轨迹和用量。取消或失败可能涉及已发送的请求，费用以服务商计量为准。任一断言失败即停止，保留失败记录再复测。

## 提交

从最新 `origin/main` 创建独立分支。每个 PR 解决一个问题，同步测试和文档。提交前运行上面的验证和 `git diff --cached --check`，复核暂存差异。请勿提交真实配置、用户数据和凭据。

向 main 提交普通 PR，说明影响、迁移与恢复、本地结果及未验证项。确认最新差异、适用检查及评审要求均满足且无冲突后再合并，合并后复核主线检查。安全问题按[私密报告流程](SECURITY.md)处理。
