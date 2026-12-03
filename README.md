# Voirilean

Voirilean 是 Lean 项目的协作服务。用户在面板领取个人工作区工具包，agent 通过 HTTP 在中央服务器的会话中读写源码。中央管理文件、任务和队列，从属节点通过 WebSocket 领取诊断或正式验收。

## 源码和任务在哪里

中央首次启动时，从 `dataDir/mainline/` 读取普通文件，建立第一个主线版本。要接入已有项目，在首次启动前把需要参与协作的源码和项目配置放入此目录。此后，当前版本由 `dataDir/source-store/current.json` 指向。中央为每次发布分配一个 UUID，并按 SHA-256 存放文件内容，相邻版本可共用内容相同的文件。重新启动会打开已有版本。

任务卡的正文、依赖、允许修改的路径和交付要求保存在 PostgreSQL。领取任务后，中央从当时的主线版本创建独立工作区，并在会话记录中保存基线版本。面板下载的个人 ZIP 内含访问中央的脚本、agent 说明、服务器地址和已填好的用户 UUID。项目源码留在中央，agent 可按需读取和写入。

普通诊断冻结会话中的源码。正式验收则比较会话的基线与作者的改动，再把允许提交的改动放到最新主线上。例如，从同一版本领取的甲、乙分别改动两个文件，甲先通过验收后，乙的候选会包含甲的更新。若主线和会话对同一路径作了不相容的改动，中央会报告冲突。正式节点构建并返回日志和回执，中央核对候选后发布，通过会话状态接口返回已发布的版本 UUID。

## 提交与查询

agent 在请求头携带 `X-User-UUID`，用领取任务时取得的会话 ID 调用以下接口。当前下载的工作区还会发送 `X-Voirilean-Protocol: 2`。手工调用可以省略版本头，遇到 426 时可从面板重新下载工作区。

| 请求 | 业务记录和结果 |
|---|---|
| `POST /work/session/{id}/check` | 在 `diagnostics` 登记本次普通诊断，返回作业 ID。诊断完成后可查看冻结源码的检查结果和日志。 |
| `POST /work/session/{id}/finish` | 在 `acceptances` 登记本次正式验收，返回作业 ID。验收通过且中央发布成功后，记录含发布版本。 |
| `GET /work/session/{id}/status` | 返回该 `sessions` 记录及其两组作业历史 `diagnostics` 和 `acceptances`。提交时若未收到答复，可先在这里查本会话已登记的作业。 |

## 代码入口

| 要了解的行为 | 源码 |
| --- | --- |
| 中央与节点的启动、配置和后台服务 | [Voirilean.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/Voirilean.kt)、[配置模型](backend/src/main/kotlin/dev/voirilyn/voirilean/config/)、[CentralApplication.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/CentralApplication.kt) |
| API 分组、鉴权和响应 | [路由装配](backend/src/main/kotlin/dev/voirilyn/voirilean/route/Router.kt)、[各业务路由](backend/src/main/kotlin/dev/voirilyn/voirilean/route/)、[Ktor 插件](backend/src/main/kotlin/dev/voirilyn/voirilean/plugin/) |
| 数据库模块注册、按表访问数据、两条队列的共用操作 | [SqlDatabase.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/database/SqlDatabase.kt)、[各表的 DAO](backend/src/main/kotlin/dev/voirilyn/voirilean/database/)、[Jobs.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/database/Jobs.kt) |
| 发布版本、文件复用与初次建库 | [SourceStore.kt](backend/src/main/kotlin/dev/voirilyn/voirilean/source/SourceStore.kt) |
| 发卡、领取、会话内读写及基线刷新 | [work](backend/src/main/kotlin/dev/voirilyn/voirilean/work/) |
| 冻结、正式验收及失败恢复 | [jobs](backend/src/main/kotlin/dev/voirilyn/voirilean/jobs/) |
| 调度、节点执行和终态文件回收 | [dispatch](backend/src/main/kotlin/dev/voirilyn/voirilean/dispatch/)、[worker](backend/src/main/kotlin/dev/voirilyn/voirilean/worker/)、[storage](backend/src/main/kotlin/dev/voirilyn/voirilean/storage/) |
| 登录、个人 ZIP 和节点管理 | [auth](backend/src/main/kotlin/dev/voirilyn/voirilean/auth/)、[工作区模板及命令行](backend/src/main/resources/agent-workspace/) |
| 面板页面与只读投影 | [前端](frontend/client/)、[面板服务](backend/src/main/kotlin/dev/voirilyn/voirilean/dashboard/)、[DAO 返回的面板数据类型](backend/src/main/kotlin/dev/voirilyn/voirilean/dataClass/Panel.kt) |

[PLAN.md](PLAN.md) 记录 HTTP 接口、节点消息和状态转换。[Agent.md](Agent.md) 记录开发约定。

## 配置与启动

后端使用 JDK 17。在 `backend/` 执行 `./gradlew buildFatJar`，产物位于 `build/libs/voirilean.jar`。前端在 `frontend/` 执行 `bun install --frozen-lockfile` 和 `bun run build`，将生成的 `dist/` 设为中央的 `frontendDir`。

在中央机器和每台执行节点分别指定持久工作目录，并**显式指定首位置启动模式 `center` 或 `worker`**（未填写或填写无效模式会打印用法提示并退出 `exit 1`）。下列命令首次运行时，会从包内模板生成工作目录下的 `config.yaml`，在 `configs/` 下写出相应模式的分类文件，然后退出供填写。请按部署位置替换 JAR 和目录。[首启模板](backend/src/main/resources/default_config.yaml)

```sh
java -jar voirilean.jar center --work-dir ./central
java -jar voirilean.jar worker --work-dir ./worker
```

- **中央**的 `config.yaml` 配置 Ktor 监听地址和端口，以及 `database.sql` 下的 `url`、`user`、`password`、`driver`、`lazyInit` 和 `poolSize`。`configs/system.yml` 配置数据目录、静态目录和写入个人 ZIP 的公共 HTTPS 地址。`configs/auth.yml` 配置邀请码、JWT 密钥、工作凭据摘要密钥和 AES-256 密钥组。会话、排队、文件读写限额分别在 `configs/sessions.yml`、`configs/jobs.yml`、`configs/files.yml`。
- **节点**的 `configs/node.yml` 配置中央地址、节点名、所属用户的工作 UUID 和数据目录。`configs/runtime.yml` 指向固定 Lake 与运行时清单。`configs/capacity.yml` 配置槽位、内存与磁盘预留、每次执行的资源限额及缓存大小。节点执行依赖 Linux 用户级 systemd、cgroup v2 和 bubblewrap。
- **配置位置**可用 `--config FILE` 指定。省略 `--work-dir` 时，外部配置文件的父目录充当工作目录。分类文件和其中的相对路径都以该目录为基准。包内 `application.yaml` 声明 Ktor 应用和入口模块。节点只读取自己的分类配置，部署时无需提供 PostgreSQL 凭据。具体变量名、默认值和密钥格式见[配置说明](PLAN.md#3-配置磁盘和版本)。

填好配置并准备好 PostgreSQL 数据库后，再次运行中央命令。中央会在恢复作业与开放 API 前，通过 Exposed 初始化八张表。若要先单独建表，可在中央命令追加 `--migrate`。首次创建管理员时设置环境变量 `VOIRILEAN_ADMIN_PASSWORD`，在停服窗口运行下列命令。中央服务和这两项维护命令使用同一数据目录的实例锁。节点填好自己的配置后再次运行节点命令即可连接中央。

```sh
java -jar voirilean.jar center --work-dir ./central --bootstrap-admin USERNAME
```

部署节点时，用 [create-runtime-lock.sh](backend/tools/create-runtime-lock.sh) 将受信工具链、封存依赖、项目配置及审计策略写入清单。中央读 `dataDir/runtime.lock`，节点读 `runtime.yml` 里的 `toolchainFile`，两份文件的字节必须一致。节点物主可在面板调整本节点的槽数，管理员分配诊断或正式验收角色。正式验收只复用与本次完整输入树相符的已验证构建种子，并对本次构建产生的全部项目模块进行独立审计。
