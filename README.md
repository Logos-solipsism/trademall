<h1 align="center">
  <span style="color:#ffffff;">Trade</span>
  <span style="color:#38bdf8;">Mall</span>
</h1>

<p align="center">
  🛒 让每一次交易，都算得清每一分钱
</p>

<p align="center">
  <strong>全链路电商交易平台</strong> · 限时抢购 · 普通订单 · 优惠券 · 退款 · 履约物流 · AI 导购
</p>

<p align="center">

![Java](https://img.shields.io/badge/Java-17-007396?style=for-the-badge&logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?style=for-the-badge&logo=springboot&logoColor=white)
![MyBatis-Plus](https://img.shields.io/badge/MyBatis--Plus-3.5.19-2D3748?style=for-the-badge)
![MySQL](https://img.shields.io/badge/MySQL-8.0-4479A1?style=for-the-badge&logo=mysql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7.2-DC382D?style=for-the-badge&logo=redis&logoColor=white)
![RocketMQ](https://img.shields.io/badge/RocketMQ-5.1.4-FF6A00?style=for-the-badge&logo=apacherocketmq&logoColor=white)
![Vue](https://img.shields.io/badge/Vue-3-42B883?style=for-the-badge&logo=vuedotjs&logoColor=white)
![Vite](https://img.shields.io/badge/Vite-6-646CFF?style=for-the-badge&logo=vite&logoColor=white)

</p>

<p align="center">
  <a href="#-功能亮点">功能亮点</a> ·
  <a href="#-截图">截图</a> ·
  <a href="#-功能总览">功能总览</a> ·
  <a href="#-技术栈">技术栈</a> ·
  <a href="#-架构概览">架构概览</a> ·
  <a href="#-快速开始">快速开始</a> ·
  <a href="#-环境变量">环境变量</a> ·
  <a href="#-项目结构">项目结构</a> ·
  <a href="#-内置脚本工具">内置脚本工具</a> ·
  <a href="#-数据模型">数据模型</a> ·
  <a href="#-部署docker">部署</a> ·
  <a href="#-实现机制与取舍">实现机制与取舍</a> ·
  <a href="#-接口清单">接口清单</a> ·
  <a href="#-已知边界如实">已知边界</a> ·
  <a href="#-常见问题">常见问题</a> ·
  <a href="#-路线图">路线图</a> ·
  <a href="#-致谢">致谢</a> ·
  <a href="#-license">License</a>
</p>

---

## ✨ 功能亮点

| 亮点 | 说明 |
| --- | --- |
| ⚡ **抢购高并发** | Redis + Lua 原子预扣库存，RocketMQ 异步落单；下单失败走 `rollback_stock.lua` 回滚库存。 |
| ⏰ **超时关单双保险** | RocketMQ 延迟消息是主路径，`OrderTimeoutFallbackScanner` 定时兜底；两者都走 `WHERE status='PENDING_PAY'` 的条件 UPDATE，同一条订单不会重复回补库存。 |
| 🧮 **金额逐分对账** | `CouponAllocator` 按行金额比例分摊总优惠（各行之和恒等于订单总优惠）；`RefundAmountCalculator` 按已占位件数切分行净额（分几次退完累计恰好等于该行净额）。 |
| ↩️ **整单退 + 部分退并存** | 整单退在 `after_sale`（`uk_order_no` 保证一单一条）；部分退在 `refund_order` + `refund_item`，按行按件、一单可多张，申请时用条件 UPDATE 占住可退件数。 |
| 📡 **订单状态实时推送** | `GET /api/order/stream` 用 SSE 推送本人订单状态，事务提交后才发，单用户多标签页各自可收。 |
| 🎯 **离线推荐在线只读** | 推荐结果由离线任务写入 `user_recommendation`，在线接口只查结果表；权重成交 3 > 收藏 2 > 浏览 1，新用户冷启动兜底全站热销榜（`user_id=0`，`fallback=true`）。 |
| 🤖 **AI 与主服务解耦** | `/api/ai/**` 由 Java 签 `X-Internal-Ticket` 转发到独立 Python 服务（默认 8010），Java 不引大模型 SDK；对话失败降级成固定文案，搜索失败返回 503 而不是空列表。 |

## 📸 截图

> 以下全部是本地真实运行的页面截图：Docker Compose 起 MySQL / Redis / RocketMQ，后端 `java -jar`，前端 Vite dev server，浏览器 1440×900 @2x 截图。不是设计稿，也没有任何后期拼贴。
>
> 界面是「极简高级白」：白底 + 1px 发丝边框 + 一层极浅的常驻卡片投影，hover 时浮起；正文与主按钮用墨黑，陶土红只留给倒计时与价格紧迫；13 个页面共用 `web/src/styles.css` 一套设计 token，不依赖任何 UI 组件库。

**登录页** — 手机号 + 密码登录，BCrypt 校验后签发 JWT；未登录访问非 `public` 路由跳回这里

<p align="center"><img src="docs/screenshots/trademall-01-login.png" width="900"></p>

**抢购专区** — 首屏展示一场正在进行且有库存的主推活动，突出抢购价、倒计时和详情入口。

<p align="center"><img src="docs/screenshots/trademall-02-activities.png" width="900"></p>

**活动详情** — 单场活动详情页（已结束的 9004 场次）；「剩余库存 0 / 20 · 库存由 Redis 原子扣减」实时读 Redis 计数，Redis 无 key 时回退数据库 `available_stock`

<p align="center"><img src="docs/screenshots/trademall-03-activity-detail.png" width="900"></p>

**商品列表** — 普通多规格商品列表（共 6 件在售），支持按分类与关键词筛选

<p align="center"><img src="docs/screenshots/trademall-04-products.png" width="900"></p>

**AI 导购** — 流式回答旁边展示「商品依据」，列出工具查到的商品，可点击进入详情；是否推荐以回答为准。

<p align="center"><img src="docs/screenshots/trademall-05-ai-chat.png" width="900"></p>

**AI 搜索** — `/api/ai/search` 语义检索「降噪耳机」返回 6 条（目录全量，按相关度排序）；上游失败时整页报 503 而不是空列表

<p align="center"><img src="docs/screenshots/trademall-06-ai-search.png" width="900"></p>

**商家后台** — 仅 `MERCHANT` 角色可进；活动与商品管理入口

<p align="center"><img src="docs/screenshots/trademall-07-merchant.png" width="900"></p>

## 🧩 功能总览

> Java 后端 + Vue 3 前端的一体化电商，两条业务线：限时抢购与普通多规格商品销售。
>
> - 抢购链路：Redis + Lua 原子扣减，RocketMQ 异步落单，超时关单双保险（延迟消息 + 兜底扫描）。
> - 普通交易闭环：SKU / 购物车 / 收货地址 / 下单 / 支付 / 履约 / 整单退款。
> - AI 能力由独立 Python 服务承载，Java 只做鉴权、限流、内部票据签发与降级。
>
> AI 导购与商品检索在独立仓库：[Logos-solipsism/tradepilot](https://github.com/Logos-solipsism/tradepilot)。

### 🔐 账号与鉴权

- 手机号 + 密码注册，BCrypt 存密码；`POST /api/auth/login` 返回 JWT。
- 前端未登录访问非 `public` 路由跳 `/login`；`/merchant` 仅 `MERCHANT` 角色可进。
- 商家接口在 Controller 层再次校验角色（前端隐藏菜单只是体验）。

### 📦 商品与 SKU

- 商品拆成 SPU（`product`）+ SKU（`product_sku`）；普通销售按规格选 SKU，抢购活动仍按 SPU 维度挂活动。
- 在售商品列表支持 `categoryId` 筛选，传父类目会展开子类目一起查；商品详情自动异步记一条浏览足迹。
- 商品下架后收藏行保留并标 `available=false`。

### 🛒 购物车与收货地址

- 购物车按当前用户隔离，同 SKU 再次加购累加，单 SKU 上限 99；加购不预占库存。
- 结算只取已勾选的行，成功后只删本次结算的行。
- 地址支持增删改、逻辑删除、设默认；同一用户最多一个默认地址。

### 💳 下单与支付

- 普通订单（`/api/order/trade`）从购物车已勾选行结算，一单只含一个店铺；可选 `userCouponId` 带一张券，运费按商品总额计价（满 9900 分免运费，否则 1000 分）。
- 秒杀订单（`/api/seckill/{activityId}`）走 Redis + Lua 预扣库存、RocketMQ 异步落单；秒杀链路不参与优惠券、不收运费。
- 普通订单支持模拟支付、取消（仅待支付）、确认收货（仅已发货）；超时未支付由延迟消息 + 兜底扫描关单。

### 🎟️ 优惠券

- 商家用 `POST /api/merchant/coupon` 发满减券（`CouponService.createTemplate`）；买家在 `GET /api/coupon/list` 看可领券，`POST /api/coupon/{templateId}/claim` 领取，`GET /api/coupon/mine?status=` 查自己的券（`UNUSED` / `LOCKED` / `USED`）。
- 领券受发放总量与每人限领双重约束：总量靠条件 UPDATE，每人限领靠唯一索引兜底，不引入分布式锁。
- 下单锁定（`UNUSED → LOCKED`），支付核销（`LOCKED → USED`），取消 / 超时关单退回（`LOCKED → UNUSED`）；券只抵商品金额，不抵运费。

### ↩️ 售后与退款

- 整单退款：`POST /api/order/trade/{orderNo}/after-sale`，`after_sale` 一单一条，金额取订单实付（商品总额 + 运费）。
- 部分退款：`POST /api/order/trade/{orderNo}/refund`，按订单行、按件退，一单可多次（`refund_order` + `refund_item`）；金额由服务端按分摊后的实付和已占位件数计算，申请即占住可退件数。
- 商家在 `/api/merchant/after-sale` 审批（同意 / 驳回）；退款回补库存只在订单原本 `PAID`（未发货）时做；部分退款要等商品钱全部退光才把订单转 `REFUNDED`。

### 🚚 履约与物流

- 商家发货（`POST /api/merchant/order/{orderNo}/ship`）仅已支付未发货可发；快递公司 / 运单号成对校验，都空表示自送。
- 物流轨迹由商家手工追加（仅 `SHIPPED` / `COMPLETED` 可追加，且不改订单状态），买家在 `GET /api/order/{orderNo}/logistics` 查自己的轨迹。
- 不接真实快递公司 API。

### 🏷️ 分类与评价

- 类目是三级树（`product_category`，`parent_id=0` 为一级）；停用类目不出现，子树一并不可见；类目无逻辑删除，停用代替删除。
- 评价只有 `COMPLETED` 订单能提交、同一订单行只能评一次（`uk_order_item` 唯一索引兜底），匿名评价隐藏身份。
- 评分聚合把 `rating_sum` / `review_count` / `rating_avg` 写进同一条条件 UPDATE，避免读出-算-写回的丢更新。

### ⭐ 收藏与浏览足迹

- 收藏 / 取消收藏幂等，收藏数用条件 UPDATE 增量维护，取消带 `favorite_count > 0` 上界。
- 浏览记录由商品详情接口自动异步写入（有界队列 + 2 固定线程，队列满丢弃这次足迹）；同一用户同一商品只留一条。
- 收藏列表和浏览历史都按当前用户隔离，收藏列表用批量 `IN` 避免 N+1。

### 🎯 推荐

- `GET /api/recommend?limit=&page=` 离线算、在线读：结果表 `user_recommendation` 由离线任务覆盖写，请求路径上不做聚合。
- 权重成交 3 > 收藏 2 > 浏览 1（取 max 不叠加），每条带 `reason` 枚举；新用户兜底全站热销榜并标 `fallback=true`。

### 📊 商家后台与报表

- 商家可管理商品、SKU、活动、类目、优惠券，查看活动订单、发货、追加物流轨迹、审批退款。
- 报表（`/api/merchant/report`）提供营业额 / 退款额 / 净收入 / 订单数 / 客单价、销量 Top N、按天时间序列；`days` 默认 30、上限 90，超过直接拒绝不静默截断。
- 营业额只算 `pay_amount` 且按 `pay_time` 分天，退款额单独一列并另给 `netAmount`。

### 📡 订单状态推送

- `GET /api/order/stream` 是 SSE 长连接：先推 `connected`，每次状态变更推 `order_status`，每 25 秒 `:ping` 防代理断连。
- 只推当前 JWT 用户的订单，支持同用户多标签页；推送在事务提交之后发生，推送失败静默。

### 📈 监控与告警

- Actuator + Micrometer + 阈值告警引擎（`monitor` 包）。
- MQ 消费指标按 topic / group / result 三维记录，四个死信监听器把消息标记 DEAD 并可人工重放。
- AI 转发记录总耗时、转发耗时、token 与工具调用等指标。

## 🛠 技术栈

| 层 | 技术 |
| --- | --- |
| 运行时 | JDK 17 |
| 框架 | Spring Boot 4.2.0（Web / AspectJ / Validation / Actuator） |
| 持久层 | MyBatis-Plus 3.5.19（boot4 starter）+ MySQL 8.0 |
| 缓存与限流 | Redis 7.2（Lua 脚本扣减库存、空值缓存、黑名单） |
| 消息 | RocketMQ 5.1.4（rocketmq-spring-boot-starter 2.3.6） |
| 鉴权 | JWT（jjwt 0.13.0）+ Spring Security Crypto（BCrypt） |
| 接口文档 | springdoc-openapi 3.2.1（OpenAPI 3，`/swagger-ui.html`，JSON 在 `/v3/api-docs`） |
| 前端 | Vue 3 + Vue Router 4 + Vite 6 |

## 🏗 架构概览

```text
Vue 3 前端（Vite 开发服务器 :5274）
        │  浏览器请求 /api/**；开发代理 /api -> http://localhost:18090
        ▼
Java 后端（Spring Boot :18090）
        ├── MySQL                localhost:13307（容器 3306）
        ├── Redis                localhost:6380（容器 6379）
        ├── RocketMQ             name server localhost:9877（容器 9876）
        │                        broker localhost:10912；dashboard :8181
        │
        ├── /api/ai/** ── X-Internal-Ticket ──> Python Agent 服务（:8010）──> 大模型
        │      Java 只做鉴权、限流、签票与降级；/chat、/chat/stream、/search 由 Java 转发
        │
        └── /api/agent/** <── X-Agent-Token ── Python Agent 服务（只读查询的反向调用）
```

- **Vue 前端**：开发服务器端口 5274，`/api` 代理到 `http://localhost:18090`（见 `web/vite.config.js`）；没有 Nginx 环节。
- **Java 后端**：Spring Boot，默认端口 18090（`SERVER_PORT` 可覆盖），统一提供 `/api/**` 与两个 SSE 出口（订单状态、AI 流式对话）。
- **MySQL**：默认 `localhost:13307`（docker-compose 映射到容器 3306），库名 `trademall`，首次启动由 `schema.sql`（22 张表）/ `data.sql` 初始化；已有库的增量迁移见 `server/src/main/resources/db/migrations.sql`（手工按需执行）。
- **Redis**：默认 `localhost:6380`（映射到容器 6379），用于活动缓存、秒杀库存 Lua、限流与黑名单。
- **RocketMQ**：name server 9877（容器 9876），broker 10912，dashboard 8181；承载异步下单、超时关单、缓存删除补偿与消费日志。
- **Python Agent 服务**：默认 `http://127.0.0.1:8010`（`AI_SERVICE_BASE_URL`）。`/api/ai/**` 是 Java 带 `X-Internal-Ticket` 调 Python，再由 Python 调大模型；`/api/agent/**` 方向相反，是 Python 带 `X-Agent-Token` 调 Java 的只读查询接口（`AgentAuthInterceptor` 校验），不经过内部票据。

## 🚀 快速开始

### 环境要求

| 项目 | 要求 | 说明 |
| --- | --- | --- |
| JDK | 17 | 后端运行时 |
| Maven | 可执行 `mvn`，支持离线 `-o` | 后端构建与测试（`mvn -o test`） |
| Node.js / npm | 能运行 Vite 6 | 前端开发与构建 |
| Docker / Docker Compose | 可运行 `docker-compose up -d` | 启动 MySQL / Redis / RocketMQ 中间件 |

### 本地开发

```bash
# 1. 起中间件（MySQL 13307 / Redis 6380 / RocketMQ namesrv 9877 / broker 10912 / dashboard 8181）
docker-compose up -d

# 2. 提供三个没有默认值的环境变量（其余配置项 application.yml 里都有本地默认值）
export JWT_SECRET=replace-with-your-own-random-secret-min-32-bytes
export AGENT_SERVICE_TOKEN=replace-with-your-own-random-agent-token
export AGENT_INTERNAL_SECRET=replace-with-your-own-random-internal-secret

# 3. 启动后端（默认 18090）
cd server && mvn spring-boot:run

# 4. 启动前端（默认 5274，/api 代理到 18090）
cd web && npm install && npm run dev
```

`JWT_SECRET`、`AGENT_SERVICE_TOKEN`、`AGENT_INTERNAL_SECRET` 都没有默认值：`JWT_SECRET` 为空时登录签不出 token；`AGENT_SERVICE_TOKEN` 为空时 `/api/agent/**` 全部返回 401（fail-closed）；`AGENT_INTERNAL_SECRET` 为空时 Java 拒绝签发内部票据，`/api/ai/**` 无法转发到 Python 服务。其余变量见「环境变量」一节。

数据库由 `server/src/main/resources/db/schema.sql`（新库一次建好全部 22 张表）与 `data.sql` 在 MySQL 容器首次启动时自动初始化。已有库需要补列/补表时，手工按需执行 `server/src/main/resources/db/migrations.sql`：该文件不在 `/docker-entrypoint-initdb.d` 中，不会自动执行；其中 `ALTER TABLE` 重复执行会报 `Duplicate column name`，按需挑选尚未执行过的语句。

> 接口文档：升级到 Spring Boot 4 后 Knife4j 没有对应版本，改用官方 springdoc-openapi。
> 文档页由 Knife4j 的 `/doc.html` 变为 `/swagger-ui.html`，原始 OpenAPI JSON 在 `/v3/api-docs`。

### 测试

```bash
# 后端：离线单测（不需要 MySQL / Redis / RocketMQ）
cd server && mvn -o test

# 前端：生产构建
cd web && npm run build
```

后端实测 673 个单元测试通过（`mvn -o test`，72 个测试文件 / 72 个 surefire XML 报告，0 失败、0 错误、0 跳过；绝大多数是纯 JUnit 5 + Mockito，另有 2 个 `@SpringBootTest` 文件：`OpenApiDocumentTest` 与 `AgentHttpContractTest`，均不需要 MySQL / Redis / RocketMQ），前端 `npm run build` 构建通过（45 个模块，实测）。

其中收藏数的并发正确性由三条不变量用例钉住：并发重复收藏 10 次只能有 1 行且计数只加 1；并发收藏+取消交错后计数恒等于真实行数；并发取消只成功一次且计数恰好回到 0（`FavoriteServiceTest`）。只 verify 一次 `increaseFavoriteCount` 证明不了这三条，所以那里用带真实并发语义的内存替身（`putIfAbsent` 模拟唯一索引、原子读改写模拟条件 UPDATE）跑真线程。

CI 只跑这两步：后端 `mvn -B test` 与前端 `npm ci && npm run build`（见 `.github/workflows/ci.yml`）。

## 🔑 环境变量

以 `server/src/main/resources/application.yml` 的占位符为准。以下三项没有默认值：`JWT_SECRET`、`AGENT_SERVICE_TOKEN`、`AGENT_INTERNAL_SECRET`。

| 变量 | 是否必需 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `JWT_SECRET` | 必须 | 无 | 至少 32 字节的随机串；为空或过短时启动直接失败，登录签不出 token |
| `AGENT_SERVICE_TOKEN` | 开放 `/api/agent/**` 时必须 | 无 | 外部服务调用时携带的 `X-Agent-Token`；为空时这组接口全部 401（fail-closed） |
| `AGENT_INTERNAL_SECRET` | 使用 `/api/ai/**` 时必须 | 无 | 与 Python 服务共享的 HMAC 密钥，用于签发 `X-Internal-Ticket`；为空时拒绝签票 |
| `AI_SERVICE_BASE_URL` | 否 | `http://127.0.0.1:8010` | Python Agent 服务地址 |
| `SERVER_PORT` | 否 | `18090` | Java 后端端口 |
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_USER` / `MYSQL_PASSWORD` | 否 | `localhost` / `13307` / `root` / `root123456` | MySQL 连接 |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | 否 | `localhost` / `6380` / `redis123456` | Redis 连接 |
| `ROCKETMQ_NAMESERVER` | 否 | `localhost:9877` | RocketMQ name server |
| `MONITOR_ENABLED` | 否 | `true` | 监控开关 |
| `WECOM_ALERT_ENABLED` / `WECOM_ALERT_WEBHOOK` | 否 | `false` / 空 | 企业微信告警开关与 webhook；开启时需要填 webhook |
| `MYBATIS_LOG_IMPL` | 否 | `NoLoggingImpl` | 需要排查 SQL 时可改为 stdout 日志实现 |

## 📁 项目结构

```
trademall/
├── server/                 # Spring Boot 后端
│   └── src/main/java/com/trademall/
│       ├── TradeMallApplication.java
│       ├── common/         # 统一返回体、异常、缓存、限流、黑名单、MQ、链路追踪
│       ├── config/         # Web / MyBatis-Plus / Redis 等配置
│       ├── modules/        # 业务模块：activity address agent ai auth bench cache cart category coupon favorite logistics merchant mq order product recommend review seckill sku trade
│       └── monitor/        # 监控指标与阈值告警（alert / config / metrics）
├── web/                    # Vue 3 前端（Vite，开发端口 5274）
├── bench/                  # 并发压测入口（Bench.java）
├── deploy/                 # broker.conf、mysql-client.cnf
└── docker-compose.yml      # MySQL / Redis / RocketMQ / Dashboard
```

## 🧰 内置脚本工具

| 工具 / 文件 | 说明 |
| --- | --- |
| `bench/Bench.java` | 纯 JDK 单文件压测工具（无第三方依赖）；配合 `--spring.profiles.active=bench` 启动的后端，验证不超卖、吞吐、缓存击穿 / 穿透、限流、超时关单与库存回滚、支付幂等、IP 黑名单等实验；用法见 `bench/README.md`。 |
| `bench/README.md` | 压测工具的前置条件、每个实验的命令与输出读法；运行 `--exp prepare` 后才会生成 `bench/tokens.txt`。 |
| `deploy/broker.conf` | RocketMQ Broker 配置：`brokerIP1 = 127.0.0.1`、`listenPort = 10912`、`namesrvAddr = rocketmq-namesrv:9876` 等，供 docker-compose 挂载。 |
| `deploy/mysql-client.cnf` | MySQL 客户端 utf8mb4 字符集配置，容器 entrypoint 会以 0644 复制到 `/etc/mysql/conf.d/charset.cnf`，避免初始化数据中文双重编码。 |

除以上文件外，仓库暂无其他脚本工具（数据库初始化 SQL `schema.sql` / `data.sql` 在 `server/src/main/resources/db/`，由 docker-compose 首次启动时执行；`migrations.sql` 是给已有库手工按需执行的增量迁移脚本，不参与首次初始化）。

## 🗄 数据模型

schema.sql 共 22 张表，按模块分组：

| 分组 | 表名 | 用途 |
| --- | --- | --- |
| 账号与地址 | `sys_user` | 用户（买家 BUYER / 商家 MERCHANT） |
| 账号与地址 | `user_address` | 收货地址；同一用户最多一个默认地址（服务层事务内先清后设） |
| 商品与类目 | `product` | 商品 SPU；金额统一用「分」 |
| 商品与类目 | `product_category` | 三级类目树（`parent_id` + `level`） |
| 商品与类目 | `product_sku` | SKU 规格库存单元；普通销售按 SKU，抢购活动仍挂 SPU |
| 抢购与活动 | `flash_activity` | 抢购活动 |
| 抢购与活动 | `seckill_order` | 抢购订单 |
| 购物车 | `cart_item` | 购物车；物理删除，没有 `deleted` 列 |
| 普通订单 | `trade_order` | 普通交易订单；收货信息与金额快照，一单只属于一个店铺 |
| 普通订单 | `trade_order_item` | 普通订单明细；SKU 编码 / 规格 / 单价快照，含分摊后的 `discount_amount` |
| 退款 | `after_sale` | 整单退款单；`uk_order_no` 一单一申请 |
| 退款 | `refund_order` | 部分退款单；一单可多张，`goods_amount` + `freight_amount` 分列 |
| 退款 | `refund_item` | 部分退款明细；订单行、件数、金额 |
| 优惠券 | `coupon_template` | 优惠券模板（满减券的面额 / 门槛 / 有效期 / 总量 / 每人限领） |
| 优惠券 | `user_coupon` | 用户券实例；状态 `UNUSED` → `LOCKED` → `USED`，关单可退回 |
| 分类与评价 | `product_review` | 商品评价；`uk_order_item` 保证同一订单行只能评一次 |
| 履约与物流 | `order_logistics_trace` | 物流轨迹；不可变事件流，没有 `deleted` |
| 收藏与足迹 | `user_favorite` | 收藏；`INSERT IGNORE` 幂等 |
| 收藏与足迹 | `user_browse_history` | 浏览记录；同一用户同一商品只留一条 |
| 推荐 | `user_recommendation` | 推荐结果；离线算好、在线只查，`user_id=0` 为全站热销榜 |
| 基础设施 | `mq_consume_log` | MQ 消费幂等表；`msg_id` 唯一索引 |
| 基础设施 | `cache_sync_task` | 缓存删除补偿表；删缓存失败落待补偿记录 |

## 🐳 部署（Docker）

中间件由根目录 `docker-compose.yml` 启动：

```bash
docker-compose up -d
```

| 服务 | 镜像 | 宿主机端口 → 容器端口 | 说明 |
| --- | --- | --- | --- |
| `mysql` | `mysql:8.0` | `13307 → 3306` | 库名 `trademall`；首次启动执行 `schema.sql`（01，建好 22 张表）与 `data.sql`（02）；`migrations.sql` 不挂载、不自动执行，已有库手工按需执行；字符集 MySQL 服务端 `utf8mb4` + 客户端配置 `deploy/mysql-client.cnf` |
| `redis` | `redis:7.2` | `6380 → 6379` | 活动缓存、秒杀库存 Lua、限流与黑名单；`appendonly yes`，需要密码（见 compose） |
| `rocketmq-namesrv` | `apache/rocketmq:5.1.4` | `9877 → 9876` | RocketMQ NameServer |
| `rocketmq-broker` | `apache/rocketmq:5.1.4` | `10912 → 10912`（listenPort）、`10913 → 10909`（HA 备用） | Broker；挂载 `deploy/broker.conf`，`namesrvAddr = rocketmq-namesrv:9876`；数据卷 `rocketmq-store` |
| `rocketmq-dashboard` | `apacherocketmq/rocketmq-dashboard:latest` | `8181 → 8080` | RocketMQ 控制台，指向 `rocketmq-namesrv:9876` |

数据卷：`mysql-data`、`redis-data`、`rocketmq-store`。

> **注意：`server/src/main/resources/db/schema.sql` 是初始化脚本，不是迁移脚本。** 它（以及 `data.sql`）只在 MySQL 容器**首次启动**、数据卷为空时由 `/docker-entrypoint-initdb.d/` 执行，新库一次建好全部 22 张表，不含任何 `ALTER TABLE`。对**已存在的库**，改 `CREATE TABLE` 不会生效，必须手工按需执行 `server/src/main/resources/db/migrations.sql`（见 AGENTS.md 第 4 条）。该文件不在 `/docker-entrypoint-initdb.d` 中，不会自动执行；其中的 `ALTER TABLE` 重复执行会报 `Duplicate column name`，按需挑选尚未执行过的语句。若本地已有数据，不要用 `docker-compose down -v` 清理数据卷。

`deploy/mysql-client.cnf` 挂载到容器内 `/opt/trademall-client.cnf`，entrypoint 以 0644 复制到 `/etc/mysql/conf.d/charset.cnf` 后再启动 mysqld，避免 Windows bind mount 权限 777 导致 MySQL 忽略配置。

后端与前端按「快速开始 → 本地开发」启动；仓库没有额外的 Nginx / 应用容器配置。

## ⚙️ 实现机制与取舍

### ⚡ 秒杀与消息

- 秒杀库存走 Redis Lua 原子脚本，异步下单由 RocketMQ 消费者落库；下单失败回滚库存（`rollback_stock.lua`）。
- 秒杀订单超时：MQ 延时消息 + `OrderTimeoutFallbackScanner` 定时兜底扫描（依赖 `@EnableScheduling`）。
- MQ 消费指标（topic/group/result 三维）+ 四个死信监听器把消息标记 DEAD 并可人工重放。
- 超时关单两套机制防重：延迟消息（`topic_trade_order_timeout`）是主路径，`TradeOrderTimeoutScanner` 只兜延迟消息丢了的那几条，两者都走同一条条件 UPDATE（`WHERE status='PENDING_PAY'`），只有真改动了一行才回补库存，所以同一条订单被关三次也只回补一次。

### 🚦 缓存与限流

- 缓存：活动详情使用 Redis 位图布隆过滤器先挡高基数随机无效 ID，再用 30 秒空值缓存吸收重复无效 ID；正常命中走逻辑过期，更新走延迟双删（`cache` 模块与 `cache_sync_task` 表）。布隆过滤器只做性能优化：Redis 位图缺失或不可用时自动放行到原缓存/数据库路径，避免误拒新活动。延迟双删失败会落补偿任务，MQ 重试之外由定时任务每轮最多处理 100 条 PENDING/FAILED 任务；删除成功才标 SUCCESS，失败保留 FAILED 并累加重试次数，状态回写带条件避免覆盖其他执行结果。定时扫描没有分布式租约，多实例可能重复执行幂等删除，任务状态仍以条件更新保护。
- 限流与黑名单：滑动窗口 Lua 脚本，超阈值临时封禁 IP。

### 🛒 商品、购物车与地址

- 商品拆成 SPU（`product`）+ SKU（`product_sku`）：抢购仍按 SPU 维度挂活动（`flash_activity.product_id`），普通销售才分规格。SKU 扣减走条件 UPDATE（`WHERE stock >= #{quantity}`），库存不会扣成负数；并发扣减语义靠数据库保证，未在单测中覆盖。
- 购物车同一 SKU 再次加购是累加而非新增行（`uk_user_sku` 唯一索引兜底），单 SKU 上限 99，超出直接报错而不是静默截断；加购不预占库存，只校验并提示。
- 收货地址「同一用户最多一个默认地址」由服务层在事务内先清后设保证（跨行不变量数据库约束表达不了）。

### 📦 普通订单与退款

- 普通订单：`trade_order` + `trade_order_item`。下单事务内校验地址归属与 SKU 在售、累加商品总额、按商品总额算运费（`FreightAllocator`：满 9900 分免运费，否则 1000 分；运费不参与券、不摊到行）、带 `userCouponId` 时校验并锁券（`CouponService`）并按行金额比例分摊优惠（`CouponAllocator`）、逐条条件扣减库存（任一条扣不到就整单回滚并指明规格）、快照地址与规格、删掉已结算的购物车行，事务提交后才投超时关单的延迟消息——消息先发、事务后回滚，就会给一个不存在的订单关单。
- 一单只属于一个店铺：下单时把购物车行的 SKU→SPU 商家汇总，出现第二个店铺就整单拒绝（`购物车里包含多个店铺的商品，请分开结算`），订单上落 `merchant_id`。没有做「按店铺自动拆单」，是因为拆单要连带拆金额、拆退款口径、拆运费与优惠分摊，而这个项目里每一分钱都要能对得上；让买家分开结算，一笔订单就只有一笔钱、一个商家、一条退款链路。
- 普通订单的订单号前缀是 `TR`，秒杀订单是 `FM`，两条业务线各用各的进程内自增序列（见 `TradeOrderNoGenerator`）：共用一个生成器会让两条线互相拖慢，前缀分开后单号本身就能看出这笔钱来自哪条链路。
- 退款：整单退走 `after_sale`，一单一条（`uk_order_no` 唯一索引 + 服务层前置校验），金额取订单实付（`total_amount + freight_amount`）；整单退而不是部分退，是因为做部分退要引入退款明细、可退余量、多次退款的对账口径，这套东西没有支付网关的真实回调就只能靠约定，反而更容易算错账。现在部分退也已经实现，但走的是另一条独立链路：`POST /api/order/trade/{orderNo}/refund` → `AfterSaleService.applyPartial`，`refund_order` + `refund_item` 一单可有多张，按行按件退，`RefundAmountCalculator` 按已占位件数切分每行净额（`item_amount − discount_amount`），申请时就用条件 UPDATE 占住可退件数；`after_sale` 的唯一索引保留给整单退，不拆掉它「同一笔钱不会被打两次」的数据库兜底。驳回是终态（`REJECTED`）：退款单是资金凭证，允许改主意重提等于给重复打款留口子，真要再退走人工客服。
- 订单状态机：`PENDING_PAY → PAID → SHIPPED → COMPLETED`（另有 `PENDING_PAY → CANCELLED/TIMEOUT`，`PAID/SHIPPED/COMPLETED → REFUNDED`）。发货与确认收货都是条件 UPDATE（`WHERE status='PAID'` / `WHERE status='SHIPPED'`），并发下只会有一个请求真正改到行，改不到的那次按状态冲突报错，不靠先查后改。`ship_time` / `finish_time` 由同一句 UPDATE 用 `NOW()` 写入，时间戳和状态迁移永远一致。 部分退款在商品钱没退光时订单保持原状态，已退金额累记在 `refunded_amount`，全部退光才由条件 UPDATE 转 `REFUNDED`。
- 退款审批的归属按订单判定：`after_sale.merchant_id` 只是申请时抄下的快照，商家能不能批，取决于订单自己的 `merchant_id`。如果按退款单上的快照判权，快照一旦写错或被改，A 店就能批掉 B 店的钱。
- 退款回补库存只在订单还是 `PAID`（未发货）时做：货已经发出去了，库存早就变成了在途或已签收的实物，把它加回可售库存会让同一件货卖两次；`SHIPPED`/`COMPLETED` 的退款只退钱不动库存。
- 表结构：schema.sql 共 22 张表：`sys_user`、`product`、`flash_activity`、`seckill_order`、`mq_consume_log`、`cache_sync_task`、`product_sku`、`cart_item`、`user_address`、`trade_order`、`trade_order_item`、`after_sale`、`coupon_template`、`user_coupon`、`refund_order`、`refund_item`、`product_review`、`product_category`、`order_logistics_trace`、`user_favorite`、`user_browse_history`、`user_recommendation`；按模块分组与用途见「数据模型」一节。
- 退款单的 `status` 走白名单而不是原样透传：`after_sale.status` 是枚举字符串，透传等于把「未知值返回空列表」伪装成「没有退款」，下游无法区分参数写错和真的没退款；白名单让非法值当场变成业务错误。

### 🚚 物流轨迹

- 物流轨迹（`order_logistics_trace`）不存 `deleted`：它是不可变的事件流，写错了应该补一条更正而不是把历史抹掉 —— 抹掉之后就再也答不上「用户当时看到的物流是什么样」，而那正是售后纠纷里唯一能对质的东西。同理，追加轨迹不改订单状态：状态只由发货与确认收货推进，让商户补录一条三天前的轨迹去动状态，等于给「绕过条件 UPDATE」开一个后门。发货的快递公司与运单号成对校验，都空表示自送。
- 「没发货就没有物流」写在追加轨迹那条 SQL 的 WHERE 里（`INSERT ... SELECT ... WHERE status IN ('SHIPPED','COMPLETED')`），不是先查状态再插入：查与写之间订单可能正好被退款单改成 REFUNDED（发货后退款是合法路径），只有同一条语句里的状态条件能覆盖那一瞬间。命中 0 行就报「订单状态已变化」，Java 侧的判断只是给用户的友好报错。

### 🏷️ 分类与评价

- **分类**：`product_category` 三级树，`parent_id=0` 表示一级（不用 NULL——NULL 参与不了索引等值匹配）。按类目筛选时先展开子树成 ID 列表再 `IN`，展开上界是层级上限所以必然收敛。
- **评价与评分**：`product_review` 的 `uk_order_item` 保证一行一评。评分聚合把 `rating_sum` / `review_count` / `rating_avg` 写在**同一条条件 UPDATE** 里，结构上不存在「读出-算-写回」的丢更新窗口。**多存一列 `rating_sum`** 是因为只存 (均值, 条数) 时旧总分要用「旧均值 × 旧条数」反推，而旧均值已被取整，误差会随提交顺序漂移——穷举 456 组分数实测 21 组顺序敏感。存总分后均值恒等于 `FLOOR((总分 + 条数/2) / 条数)`，与顺序无关、与全量重算完全相等。

### ⭐ 收藏与浏览足迹

- 收藏计数的加减必须由 `user_favorite` 行的实际增删驱动，不能由「先查有没有收藏过」驱动——并发下 10 个请求会一起读到「没收藏过」，计数变 10 而表里只有 1 行。所以收藏用 `INSERT IGNORE`（唯一索引冲突安静返回 0 行，只有影响行数 1 才 +1），取消带 `AND favorite_count > 0`（即便历史数据偏高，计数在数据库这一层也不可能变负）。`product.favorite_count` 是冗余聚合，只由这些条件 UPDATE 增量维护，不做 `count(*)`。
- 收藏与取消各自一个事务（`@Transactional`）是必须的，不是顺手加的：若两次写不在同一个原子单元里，「A 插入成功 → B 删掉那行 → A 才加一」会让表里 0 行、计数却是 1，而且不报任何异常。同事务后 A 的 `INSERT IGNORE` 会持有 `uk_user_product` 那一行的排他锁直到提交，B 的 `DELETE` 必须等它——是 InnoDB 普通行锁 + 唯一索引，不是分布式锁；代价只是同一用户对同一商品的收藏/取消会排队，那本来就是该有的顺序。
- 浏览记录：同一用户同一商品只留一条，用 `ON DUPLICATE KEY UPDATE browse_time` 单条语句完成；收藏用 `INSERT IGNORE`、浏览用 `ON DUPLICATE KEY UPDATE` 是因为语义不同——收藏是「存在即等价」（收藏时间不该被刷新），浏览是「最近一次」（`browse_time` 必须被刷新）。两者都不用「先查后改」：那是两段式，同一用户开两个标签页时两个请求都查到「没有」就都去 INSERT，有唯一索引则第二个抛异常（正常浏览变 500）。
- 浏览记录异步落库用有界队列 + 固定 2 线程 + `AbortPolicy`（`BrowseHistoryRecorder`），不用 `@Async`：Spring 默认的 `SimpleAsyncTaskExecutor` 每任务一个线程且无上限，详情页被打热时会瞬间拉起几千个线程。队列满了就丢掉这次足迹——反过来（`CallerRunsPolicy`）会让请求线程自己去做插入，正好在系统最忙的时候把异步失效成同步。
- 收藏列表不做 N+1：先按用户分页取收藏行，再用一次 `id IN (...)` 批量取本页商品，恒为 2 次往返，与页大小无关（逐条 `selectById` 在 50 条一页时是 51 次）。

### 🎯 推荐

- **推荐**：见上面 `/api/recommend` 的口径。离线任务按 `user_id` 游标分批（每批 200），覆盖写用 upsert + 删掉榜的而不是「先全删再插」——先删会开一个「热销榜为空」的窗口，而热销榜正是兜底本身。

### 🔒 对外只读契约（Agent）

- 对外只读契约（`/api/agent/**`）按「调用方是外部服务」设计，不是给浏览器用的：它只暴露查询，不暴露任何写接口，也不复用内部 Service —— `AgentCatalogQueryService` 只注入 5 个 Mapper 并只调 `selectList`/`selectOne`。冒这个约束的原因是越权写在这个边界上最难被发现：外部服务拿到的 token 一旦泄露，写能力会被放大成资金风险，而只读边界泄露最多是数据可见性问题。
- 商品目录的 `ORDER BY id ASC` 不是审美选择：下游按 `offset` 增量拉全量建索引，`LIMIT/OFFSET` 本身没有快照语义，只要排序里出现非唯一列（或默认的无序返回），翻页途中插入或删除一条数据就会让相邻两页整体漂移，结果是漏商品或重复商品。按主键升序是最便宜的唯一排序，能保证「上一次拉到的最大 id」是一个可续传的水位线。
- 商品的 `skuCount` / `minPrice` 用「先分页取本页 id，再 `IN` 批量取 SKU、内存聚合」：逐商品回查在 `limit=100` 时是 101 次往返，且延迟随下游页大小线性放大；批量只有 2 次，且与页大小无关。没有在售 SKU 时 `minPrice` 输出 `null` 而不是 0，是因为 0 会被下游当成「免费」，`null` 才表示「无价可展示」。
- 只读订单 VO 里没有收货人姓名 / 手机号 / 省市区 / 详细地址这五个字段，这不是「暂时没加」而是刻意的：AI 客服回答「我的订单到哪了」只需要订单号、状态、金额与商品明细，地址对这条链路零价值，却是泄露后无法撤回的隐私。脱敏放在 VO 边界上（而不是在 Controller 里删字段或靠 `@JsonIgnore`），因为 VO 就是序列化契约本身——字段不存在，将来任何人都没法顺手把它加回响应里。

### 📡 订单状态推送（SSE）

- 订单状态推送用 SSE 而不是 WebSocket（`OrderStreamRegistry`）：`AiController` 已经在用 `SseEmitter`，是同一套 MVC 异步出口，不引新依赖（WebSocket 要加 `spring-boot-starter-websocket`，而验收命令是离线的 `mvn -o`）；这个场景是单向推送，全双工能力用不上；SSE 的帧语义也让「心跳」退化成一帧注释，前端不必为它写分支。注册表是 `ConcurrentHashMap<userId, CopyOnWriteArrayList<SseEmitter>>`：一个用户多标签页都要收到，推送频率远高于注册频率，读多写少正合适。
- 推送在事务提交之后才发生（`OrderStatusNotifier` 里 `TransactionSynchronization#afterCommit`）：状态变更与推送如果在同一事务里，事务回滚时用户手机上就已经躺着一条「商家已发货」，而库里订单还是 `PAID`——这种不一致没有任何回收手段。推送失败一律只记日志：订单状态是事实，推送是观测，一条断掉的连接不该让一笔已经付成功的钱回滚。
- 连接泄漏的防线在三个回调上：`onCompletion` / `onTimeout` / `onError` 都注销，注销后列表空了就把 key 整个移除（用 `remove(key, value)` 而不是无条件 `remove(key)`，否则并发下会把另一个线程刚注册的连接连列表一起丢掉）。推送时单条连接失败就地静默移除那一条，绝不让一条死连接中断整轮推送——一个用户关掉一个标签页，另一个必须照常收到。

### 🤖 AI 转发

- AI 对话由独立 Python 服务提供，Java 只做鉴权、限流、内部票据签发与降级（`/api/ai/chat` -> `X-Internal-Ticket` -> tradepilot `/chat` -> 大模型）；Java 侧不引任何大模型 SDK。
- 商品搜索同一条链路（`/api/ai/search` -> `X-Internal-Ticket` -> tradepilot `/search` -> 商品目录 + 内存打分），但不经过大模型，所以读超时单独收短到 5s（`trademall.ai.search-read-timeout-millis`）：45s 是给推理留的，搜索卡 45s 只会白占 Tomcat 线程。失败一律 `R.fail(503)`，不用空列表冒充"没有匹配"。

### 📊 商家报表

- **商家报表**：营业额只求和 `pay_amount` 且要求 `pay_time` 落在窗口内（未支付订单 `pay_time` 为 NULL 天然排除）；退款额单独一列，另给 `netAmount`；按 `GROUP BY DATE(pay_time)` 而非创建时间，否则「今天下单明天付款」会算错天。
- 报表按「商家 + 支付时间」建了覆盖索引 `idx_merchant_pay_time`：三条报表查询的形状完全一致（`WHERE merchant_id = ? AND pay_time >= ? AND pay_time < ?`），只靠 `idx_merchant` 会把这家店的全部历史订单回表捞出来再逐行比时间，店铺开得越久越慢。`status` 刻意不放进索引：低基数枚举，对区间收窄没有贡献，只会让索引更宽。

### 📈 监控与告警

监控与告警：Actuator + Micrometer + 阈值告警引擎（见 monitor 包）。

## 📡 接口清单
`/api/activity`
- `GET /list` 活动列表（可选 `keyword`）
- `GET /{id}` 活动详情

`/api/product`
- `GET /list` 商品列表
- `GET /{productId}/skus` 某商品的在售规格（SKU）列表

`/api/cart`（买家，全部按当前登录用户隔离）
- `GET /` 我的购物车（联查 SKU 与商品，价格库存为实时值，附 `skuAvailable`）
- `POST /` 加入购物车（同 SKU 累加，单 SKU 上限 99）
- `PUT /{skuId}` 改数量，`PUT /{skuId}/selected` 勾选 / 取消勾选
- `DELETE /{skuId}` 删除一行，`DELETE /` 清空

`/api/address`（买家，全部按当前登录用户隔离）
- `GET /` 地址列表（默认地址最前）
- `POST /` 新增，`PUT /{id}` 修改，`DELETE /{id}` 删除（逻辑删除）
- `PUT /{id}/default` 设为默认

`/api/auth`
- `POST /register` 注册（手机号 + 密码）
- `POST /login` 登录，返回 JWT

`/api/coupon`（买家，领券与我的券，全部按当前登录用户隔离）
- `GET /list` 领券中心：当前可领取的券（发放中且在有效期内，按面额倒序）
- `POST /{templateId}/claim` 领取优惠券（受到发放总量与每人限领的双重约束）
- `GET /mine?status=` 我的优惠券（可按 `status` 过滤：`UNUSED` / `LOCKED` / `USED`）

`/api/seckill`
- `POST /{activityId}` 秒杀下单（Redis + Lua 预扣库存，下单结果异步落库）
- `GET /result/{orderNo}` 查询秒杀结果

`/api/order`
- `GET /mine` 我的订单
- `GET /{orderNo}` 订单详情
- `POST /{orderNo}/pay` 支付

`/api/order/trade`（买家，普通订单：用购物车已勾选的行结算）
- `POST /` 下单，body `{"addressId":123,"userCouponId":123}`（`userCouponId` 可空，不传 / 传 null 即无券）；金额口径：商品总额 = Σ(SKU 现价 × 数量)；运费由 `FreightAllocator` 按商品总额定价——满 9900 分（99 元）免运费，否则 1000 分（10 元），运费不参与券、不摊到行；带 `userCouponId` 时由 `CouponService` 校验可用、`CouponAllocator` 按行金额比例分摊优惠；实付 = 商品总额 − 优惠 + 运费；购物车里有多个店铺的商品时直接报错，要求分开结算
- `GET /mine` 我的普通订单（最新 50 条），`GET /{orderNo}` 订单详情
- `POST /{orderNo}/pay` 模拟支付，`POST /{orderNo}/cancel` 取消（仅待支付）
- `POST /{orderNo}/confirm` 确认收货（仅已发货）
- `POST /{orderNo}/after-sale` 申请整单退款，body `{"reason":"..."}`；金额取订单实付（商品总额 + 运费），整单退走 `after_sale` 的一单一条链路
- `POST /{orderNo}/refund` 申请部分退款（按订单行、按件退，一单可多次），body 只有 `{"reason":"...","items":[{"orderItemId":1,"quantity":2}]}`；金额由服务端按订单行快照与已占位件数计算（退分摊后的实付，不按原价），运费仅在整单商品退完且未发货时整笔退

`/api/order/stream`（买家，**SSE 长连接**）
- `GET` 订阅自己的订单状态变更：先推 `{"type":"connected"}`，之后每次状态变更推
  `{"type":"order_status","orderNo":"...","status":"...","ts":...}`；每 25 秒推一帧 `:ping` 注释帧防代理掐连接
- 一个用户可开多条连接（多标签页），只推**他自己的**订单；身份只来自 JWT，端点不接受任何 userId 参数
- 推送在**事务提交之后**才发生（`TransactionSynchronization#afterCommit`），推送失败一律静默

`/api/merchant`（商户）
- `POST /product` 创建商品，`GET /product/mine` 我的商品
- `POST /activity` 创建活动，`PUT /activity/{id}` 调整库存，`GET /activity/mine` 我的活动
- `GET /activity/{id}/orders` 活动订单
- `GET /sku/mine` 我店铺的规格，`POST /product/{productId}/sku` 新增规格，`PUT /sku/{skuId}` 改价 / 改库存 / 上下架
- `POST /coupon` 创建优惠券（满减券）：面额 / 门槛 / 有效期 / 发放总量 / 每人限领；商家身份取自当前登录商家，平台券不走这个入口

`/api/merchant/after-sale`（商户，退款审批）
- `GET /list` 本店退款申请（最新在前）
- `POST /{afterSaleNo}/approve` 同意（APPLIED→APPROVED→REFUNDED，订单转 REFUNDED）
- `POST /{afterSaleNo}/reject` 驳回，body `{"remark":"..."}`
- `GET /refund/list` 本店部分退款申请列表
- `POST /refund/{refundNo}/approve` 同意部分退款（APPLIED→APPROVED→REFUNDED，商品钱退光才把订单转 REFUNDED）
- `POST /refund/{refundNo}/reject` 驳回部分退款（APPLIED→REJECTED，并把申请时占住的件数放回可退余量）

`/api/merchant/order`（商户，履约发货）
- `GET /list` 本店订单（最新 50 条）
- `POST /{orderNo}/ship` 发货（仅已支付未发货），body 可空；填了就传 `{"expressCompany":"顺丰速运","trackingNo":"SF123"}`——**两者要么都填、要么都不填**（都不填表示自送/无需物流），只填一个是 400
- `POST /{orderNo}/logistics` 追加一条物流轨迹，body `{"traceTime":"2026-01-05T09:00:00","statusDesc":"【杭州】已揽收","location":"杭州"}`；`traceTime` 可空（取当前时间），`statusDesc` 必填；**仅 SHIPPED / COMPLETED 可追加，且追加不改变订单状态**
- 与退款审批拆成两个 Controller，履约写入和资金审批可以各自限流

`/api/merchant/report`（商户，统计报表；`days` 默认 30、**上限 90，超过直接拒绝不做静默截断**）
- `GET /overview?days=30` 营业额 / 退款额 / 净收入 / 订单数 / 客单价（全部「分」，整数）
- `GET /top-products?days=30&limit=10` 销量 Top N（按件数倒序，`limit` 上限 50）
- `GET /daily?days=30` 按天时间序列（前端画折线；没有成交的那天补 0 而不是缺行）
- **口径**：营业额只求和 `pay_amount`（实付），不含未支付订单；退款额是**单独一列**，不从营业额里偷偷扣掉
  （两个数都返回，另给一个 `netAmount` = 营业额 − 退款额）；按天分组用**支付时间 `pay_time`**，不是创建时间；
  时区统一用服务器本地时区（Java 侧算好区间、`DATE(pay_time)` 分组，两者同源）

`/api/order/{orderNo}/logistics`（买家）
- `GET` 该订单的物流轨迹（含快递公司 / 运单号 / 发货时间），**只能查自己的**：不存在 404、不是本人的 403
- 轨迹按 `trace_time` **正序**返回，同一秒内再按 id 升序（补录时很常见）

`/api/favorite`、`/api/browse`（买家，全部按当前登录用户隔离）
- `POST /favorite/{productId}` 收藏（**幂等**：重复收藏返回 `added=false`，收藏数不会再加）
- `DELETE /favorite/{productId}` 取消收藏（幂等：没收藏过返回 `removed=false`，**计数不会减成负数**）
- `GET /favorite/list?page=` 我的收藏（收藏时间倒序，带商品信息；商品下架时保留该行并标 `available=false`）
- `GET /browse/history?page=` 我的浏览记录（最近浏览在前，**同一商品只出现一次**）
- 浏览记录由 `GET /api/product/{id}` **自动异步写入**：未登录不记，写入失败静默，且不进入详情接口的返回路径

`/api/category`（公开，商品分类三级树）
- `GET /tree` 完整三级类目树（一次查库 + 内存组树，不走 N+1）；停用类目不出现在树上，其子树一并不可见
- `GET /{id}/children` 某个类目的直接子类目
- 商品列表 `GET /api/product/list?categoryId=xx` **传父类目会连子类目一起查**：传入的类目先逐层展开成 ID 列表再 `IN (...)`，
  展开循环上界是层级上限 3，所以最多 2 次额外查询必然收敛，与树的宽度无关。只做精确匹配的话，传二级类目会得到空列表——
  而真实电商的商品几乎全挂在三级

`/api/merchant/category`（商户，类目维护）
- `GET /` 本店类目、`POST /` 新增、`PUT /{id}` 改名、`PUT /{id}/status` 启用 / 停用
- 类目表**没有逻辑删除**：删掉中间节点会让子树变孤儿，「删类目」的正确做法是停用

`/api/review`（买家，商品评价）
- `POST /` 提交评价，body `{"orderItemId":1,"rating":5,"content":"...","anonymous":false}`
- 三条业务规则：只有 `COMPLETED` 的订单能评、**同一订单行只能评一次**、不能评别人的订单
- 幂等靠 `uk_order_item` 唯一索引兜底，不是先查后判；并发 10 个请求只能成功 1 个
- `GET /api/product/{id}/reviews?page=&size=` 分页查评价（匿名评价隐藏用户身份）

`/api/recommend`（买家，商品推荐）
- `GET /?limit=20&page=1` 我的推荐（`limit` 上限 50）
- **离线算、在线读**：结果由定时任务预先生成并写进 `user_recommendation`，接口只做「查结果表 + 批量查商品」两次查询，
  请求路径上不做任何聚合或相似度计算。如果请求时现算（查浏览 → 找相似 → 排序），热门用户一多就会把离线计算压进请求路径
- 输入信号与权重：成交 3 > 收藏 2 > 浏览 1，取 `max` 不叠加（叠加会让「浏览过 5 件」压过「买过 1 件」，而浏览是最弱信号）
- 每条推荐带 `reason` 枚举：`bought_same_category` / `favorited_same_category` / `browsed_same_category` / `hot`，可追溯到具体信号
- **冷启动**：新用户没有个性化结果时兜底全站热销榜并标 `fallback=true`；热销榜是离线写好的（`user_id=0`），兜底同样是一次索引点查

`/api/agent`（外部 Agent 服务调用，需 `X-Agent-Token`；**全部只读、全部 GET**，供下游 Python AI 服务建索引与查单）
- `GET /health` 探活
- `GET /activities?keyword=&limit=` 秒杀活动查询
- `GET /orders?userId=&orderNo=` 秒杀订单查询
- `GET /products?keyword=&limit=&offset=` 商品目录（分页；只返回在售 `status=1`，按 `id ASC` 稳定排序；每行带 `skuCount` 与 `minPrice`）
- `GET /products/{productId}` 商品详情 + 在售 SKU 列表（SKU 按 `price ASC, id ASC`）
- `GET /trade-orders?userId=&orderNo=` 普通订单查询（含 `items` 明细；**不含收货人姓名 / 手机号 / 省市区 / 详细地址**）
- `GET /after-sales?userId=&orderNo=&status=` 退款单查询（`status` 只接受 `APPLIED`/`APPROVED`/`REJECTED`/`REFUNDED`）

`/api/ai`（浏览器侧 AI 对话，转发给 Python Agent 服务）
- `POST /chat` 提问，body `{"message":"...","sessionId":null}`；返回 `R<ChatAnswerVO>`，`data.answer` 是回答正文、`data.sources` 是引用来源数组（`{productId, title, tool}`，**从工具返回里提取，不是模型标注**，详见 `tradepilot/app/agent/sources.py`）；单用户 60 秒 10 次限流，下游不可用时返回降级文案（`data.sources` 为空数组）而不是报错
- `POST /chat/stream` 同上，但走 SSE：`delta` 帧带 `text`（既有结构不变），`done` 帧带 `session_id` 与 `sources`，`error` 帧带 `message`
- `POST /search` 商品搜索，body `{"query":"...","topK":10}`（`topK` 可空，缺省 10，范围 1..50）；返回 `R<List<Hit>>`，`data` 是命中列表（`id` / `title` / `minPrice` / `skuCount` / `score`），前端直接渲染；单用户 60 秒 30 次限流，下游故障回 `R.fail(503, "搜索服务暂时不可用，请稍后再试。")`——**不回空列表**（空列表的意思是"没有匹配"，不是"坏了"）

`/api/bench`（压测辅助，仅用于本地验证）
- `POST /reset/{activityId}` 重置活动库存与缓存
- `POST /seckill-async/{activityId}`、`POST /seckill-sync/{activityId}` 同步 / 异步秒杀
- `POST /force-timeout/{orderNo}` 强制触发超时关单
- `GET /stats/{activityId}` 库存与订单统计
- `GET /cache-load-count`、`POST /cache-load-count/reset` 缓存回源计数
- `GET /blacklist-stats`、`POST /blacklist/reset` 黑名单状态

### 页面（Vue 3，hash 路由）

| 路由 | 页面 | 说明 |
| --- | --- | --- |
| `/activities`、`/activity/:id` | 抢购专区 | 活动列表与详情，倒计时 + 抢购 |
| `/products`、`/product/:id` | 商品 | 普通商品列表与详情（选规格、加购） |
| `/cart`、`/checkout` | 购物车、结算 | 勾选结算，结算页选收货地址后下单 |
| `/orders` | 我的订单 | 秒杀订单与普通订单两个页签，普通订单含支付 / 取消 / 确认收货 / 申请退款；**状态变化由 SSE 实时刷新，不用手动刷新页面** |
| `/addresses` | 收货地址 | 增删改与设默认 |
| `/ai/search` | AI 搜索 | 一句话检索商品；**空结果与服务故障分开渲染**（后端故障回 503，不会伪装成"没找到"） |
| `/ai/chat` | AI 导购 | 多轮对话，sessionId 由前端生成并自持；工具失败降级成一句可读回复，真异常（429 / 断网）才显式报错 |
| `/merchant` | 商家后台 | 商品、规格、活动、活动订单、履约发货、退款审批 |

未登录访问非 `public` 路由会跳 `/login`；`/merchant` 仅 `MERCHANT` 角色可进。

## ⚠️ 已知边界（如实）

以下都是当前实现的真实局限，不是待办清单的美化；正文里已有解释的保持原意。

- **不接真实快递公司 API**（可解释的取舍）：接 API 要签约、要按单号轮询并缓存，而验收命令是「离线、不需要任何中间件」，接了也验不了。轨迹靠商户手工追加，代价是商户要自己抄，收益是这条链路完全离线可测；将来接 API 只是把「谁调用 append」换掉，表结构一行都不用动。
- **订单状态推送是单实例的**（已知边界，不是 bug）：注册表在进程内存里，多实例部署时 A 实例推的消息到不了连在 B 实例上的用户，用户能否收到取决于他连到了哪台机器。正确做法是接 Redis Pub/Sub 或 MQ 广播（每个实例订阅后只推给**自己**注册表里的连接），本批不做 —— 它要连带引入消息去重、订阅断线重连、实例上下线这一整套语义。**扩容之前必须先补这一层，不要以为它能跨实例。**
- 一单只属于一个店铺，不自动拆单：下单时把购物车行的 SKU→SPU 商家汇总，出现第二个店铺就整单拒绝（`购物车里包含多个店铺的商品，请分开结算`），订单上落 `merchant_id`。没有做「按店铺自动拆单」，是因为拆单要连带拆金额、拆退款口径、拆运费与优惠分摊；需求里含多个店铺的商品时请分开结算（完整取舍见「实现机制与取舍 · 普通订单与退款」）。
- 部分退款不按行分摊运费，也不退部分运费：运费只在「本次退完之后整单商品全部退完」且「订单未发货」时整笔退回（`RefundAmountCalculator.refundFreight`）；已发货或只退了一部分商品时运费一分不退。
- 已发货 / 已完成的退款不回补库存：只有订单原本是 `PAID`（未发货）时才回补，`SHIPPED` / `COMPLETED` 货已出库，加回去会让库存虚高。
- 整单退的退款单被驳回是不可重提的终态（`REJECTED`）：退款单是资金凭证，真要再退只能走人工客服。

## ❓ 常见问题

**为什么订单状态推送用 SSE 而不是 WebSocket？**
项目其余部分是同步 MVC，`AiController` 已经用 `SseEmitter`；WebSocket 要新增 `spring-boot-starter-websocket`，而验收命令是离线的 `mvn -o`。场景是单向推送，SSE 的心跳可以退化成一帧注释，前端不用写分支。

**为什么推送只在单实例下有效？**
连接注册表是进程内内存的 `ConcurrentHashMap`，多实例时 A 实例推的消息到不了连在 B 实例上的用户。要跨实例需接 Redis Pub/Sub 或 MQ 广播，并补消息去重、断线重连、实例上下线语义；扩容前必须先补这一层。

**为什么不接真实快递公司 API？**
接 API 要签约、按单号轮询并缓存，而验收命令是「离线、不需要任何中间件」，接了也验不了。当前轨迹由商户手工追加，将来接 API 只需替换「谁调用 append」，表结构不用改。

**为什么一单只能是一个店铺的商品，不自动拆单？**
拆单要连带拆金额、拆退款口径、拆运费与优惠分摊，而这个项目要求每一分钱都对得上账；让买家分开结算，一笔订单就只有一笔钱、一个商家、一条退款链路。购物车里出现多个店铺会直接拒绝。

**为什么整单退和部分退款不合并成一张表？**
`after_sale` 的 `uk_order_no` 唯一索引保证整单退一单一条；部分退款天然一单多张（`refund_order` + `refund_item`）。拆掉唯一索引等于把老路径「同一笔钱不会被打两次」的数据库兜底也一起拆了。

## 🗺 路线图

- [ ] 多实例订单状态推送：把进程内 SSE 注册表换成 Redis Pub/Sub 或 MQ 广播，并补消息去重、断线重连、实例上下线语义（扩容前必须先补这一层）。
- [ ] 接入真实快递公司 API（当前物流轨迹由商户手工追加）。
- [ ] 多店铺自动拆单（当前一单只属于一个店铺，购物车含多个店铺商品时直接拒绝）。
- [ ] 部分退款按行分摊运费 / 退部分运费（当前仅整单商品退完且未发货时整笔退回）。

## 🙏 致谢

感谢以下开源项目：Spring Boot、MyBatis-Plus、RocketMQ、Redis、MySQL、Vue 3、Vite、JJWT、springdoc-openapi，以及所有测试与构建工具的作者。

## 📄 License

本项目采用 MIT License，详见 [LICENSE](LICENSE)。
