# trademall —— 全链路电商交易平台

![CI](https://github.com/Logos-solipsism/trademall/actions/workflows/ci.yml/badge.svg) ![Java](https://img.shields.io/badge/Java-17-007396) ![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F) ![Vue](https://img.shields.io/badge/Vue-3-42B883) ![License](https://img.shields.io/badge/license-MIT-green)

Java 电商后端（Spring Boot 4）：商品与秒杀活动、Redis + Lua 原子扣减库存、RocketMQ 异步下单与超时关单、JWT 登录与商户/订单接口，前端为 Vue 3 单页应用。

## 速览

Java 后端 + Vue 3 前端的一体化电商，两条业务线：限时抢购与普通多规格商品销售。

- 抢购链路：Redis + Lua 原子扣减，RocketMQ 异步落单，超时关单双保险（延迟消息 + 兜底扫描）。
- 普通交易闭环：SKU / 购物车 / 收货地址 / 下单 / 支付 / 履约 / 整单退款。
- AI 能力由独立 Python 服务承载，Java 只做鉴权、限流、内部票据签发与降级。

AI 导购与商品检索在独立仓库：[Logos-solipsism/tradepilot](https://github.com/Logos-solipsism/tradepilot)。

## 技术栈

| 层 | 选型 |
| --- | --- |
| 运行时 | JDK 17 |
| 框架 | Spring Boot 4.2.0（Web / AspectJ / Validation / Actuator） |
| 持久层 | MyBatis-Plus 3.5.19（boot4 starter）+ MySQL 8.0 |
| 缓存与限流 | Redis 7.2（Lua 脚本扣减库存、空值缓存、黑名单） |
| 消息 | RocketMQ 5.1.4（rocketmq-spring-boot-starter 2.3.6） |
| 鉴权 | JWT（jjwt 0.13.0）+ Spring Security Crypto（BCrypt） |
| 接口文档 | springdoc-openapi 3.2.1（OpenAPI 3，`/swagger-ui.html`，JSON 在 `/v3/api-docs`） |
| 前端 | Vue 3 + Vue Router 4 + Vite 6 |

## 本地运行

```bash
# 1. 起中间件（MySQL 13307 / Redis 6380 / RocketMQ namesrv 9877 / broker 10912 / dashboard 8181）
docker-compose up -d

# 2. 提供两个没有默认值的环境变量（其余配置项 application.yml 里都有本地默认值）
export JWT_SECRET=replace-with-your-own-random-secret-min-32-bytes
export AGENT_SERVICE_TOKEN=replace-with-your-own-random-agent-token

# 3. 启动后端（默认 18090）
cd server && mvn spring-boot:run

# 4. 启动前端（默认 5274，/api 代理到 18090）
cd web && npm install && npm run dev
```

`JWT_SECRET` 与 `AGENT_SERVICE_TOKEN` 都没有默认值：前者为空时登录签不出 token，后者为空时 `/api/agent/**` 全部返回 401（fail-closed）。其余变量见 `.env.example`。

数据库由 `server/src/main/resources/db/schema.sql` 与 `data.sql` 在 MySQL 容器首次启动时自动初始化。

> 接口文档：升级到 Spring Boot 4 后 Knife4j 没有对应版本，改用官方 springdoc-openapi。
> 文档页由 Knife4j 的 `/doc.html` 变为 `/swagger-ui.html`，原始 OpenAPI JSON 在 `/v3/api-docs`。

## 目录结构

```
trademall/
├── server/                 # Spring Boot 后端
│   └── src/main/java/com/trademall/
│       ├── TradeMallApplication.java
│       ├── common/         # 统一返回体、异常、缓存、限流、黑名单、MQ、链路追踪
│       ├── config/         # Web / MyBatis-Plus / Redis 等配置
│       ├── modules/        # 业务模块：activity address agent ai auth bench cache cart merchant mq order product seckill sku trade
│       └── monitor/        # 监控指标与阈值告警（alert / config / metrics）
├── web/                    # Vue 3 前端（Vite，开发端口 5274）
├── bench/                  # 并发压测入口（Bench.java）
├── deploy/                 # broker.conf、mysql-client.cnf
└── docker-compose.yml      # MySQL / Redis / RocketMQ / Dashboard
```

## 当前实现清单

### 接口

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

`/api/seckill`
- `POST /{activityId}` 秒杀下单（Redis + Lua 预扣库存，下单结果异步落库）
- `GET /result/{orderNo}` 查询秒杀结果

`/api/order`
- `GET /mine` 我的订单
- `GET /{orderNo}` 订单详情
- `POST /{orderNo}/pay` 支付

`/api/order/trade`（买家，普通订单：用购物车已勾选的行结算）
- `POST /` 下单，body `{"addressId":123}`；金额 = Σ(SKU 现价 × 数量)，不叠加优惠券与运费；购物车里有多个店铺的商品时直接报错，要求分开结算
- `GET /mine` 我的普通订单（最新 50 条），`GET /{orderNo}` 订单详情
- `POST /{orderNo}/pay` 模拟支付，`POST /{orderNo}/cancel` 取消（仅待支付）
- `POST /{orderNo}/confirm` 确认收货（仅已发货）
- `POST /{orderNo}/after-sale` 申请退款，body `{"reason":"..."}`

`/api/merchant`（商户）
- `POST /product` 创建商品，`GET /product/mine` 我的商品
- `POST /activity` 创建活动，`PUT /activity/{id}` 调整库存，`GET /activity/mine` 我的活动
- `GET /activity/{id}/orders` 活动订单
- `GET /sku/mine` 我店铺的规格，`POST /product/{productId}/sku` 新增规格，`PUT /sku/{skuId}` 改价 / 改库存 / 上下架

`/api/merchant/after-sale`（商户，退款审批）
- `GET /list` 本店退款申请（最新在前）
- `POST /{afterSaleNo}/approve` 同意（APPLIED→APPROVED→REFUNDED，订单转 REFUNDED）
- `POST /{afterSaleNo}/reject` 驳回，body `{"remark":"..."}`

`/api/merchant/order`（商户，履约发货）
- `GET /list` 本店订单（最新 50 条）
- `POST /{orderNo}/ship` 发货（仅已支付未发货）
- 与退款审批拆成两个 Controller，履约写入和资金审批可以各自限流

`/api/agent`（外部 Agent 服务调用，需 `X-Agent-Token`；**全部只读、全部 GET**，供下游 Python AI 服务建索引与查单）
- `GET /health` 探活
- `GET /activities?keyword=&limit=` 秒杀活动查询
- `GET /orders?userId=&orderNo=` 秒杀订单查询
- `GET /products?keyword=&limit=&offset=` 商品目录（分页；只返回在售 `status=1`，按 `id ASC` 稳定排序；每行带 `skuCount` 与 `minPrice`）
- `GET /products/{productId}` 商品详情 + 在售 SKU 列表（SKU 按 `price ASC, id ASC`）
- `GET /trade-orders?userId=&orderNo=` 普通订单查询（含 `items` 明细；**不含收货人姓名 / 手机号 / 省市区 / 详细地址**）
- `GET /after-sales?userId=&orderNo=&status=` 退款单查询（`status` 只接受 `APPLIED`/`APPROVED`/`REJECTED`/`REFUNDED`）

`/api/ai`（浏览器侧 AI 对话，转发给 Python Agent 服务）
- `POST /chat` 提问，body `{"message":"...","sessionId":null}`；返回 `R<String>`，`data` 就是回答正文；单用户 60 秒 10 次限流，下游不可用时返回降级文案而不是报错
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
| `/orders` | 我的订单 | 秒杀订单与普通订单两个页签，普通订单含支付 / 取消 / 确认收货 / 申请退款 |
| `/addresses` | 收货地址 | 增删改与设默认 |
| `/ai/search` | AI 搜索 | 一句话检索商品；**空结果与服务故障分开渲染**（后端故障回 503，不会伪装成"没找到"） |
| `/ai/chat` | AI 导购 | 多轮对话，sessionId 由前端生成并自持；工具失败降级成一句可读回复，真异常（429 / 断网）才显式报错 |
| `/merchant` | 商家后台 | 商品、规格、活动、活动订单、履约发货、退款审批 |

未登录访问非 `public` 路由会跳 `/login`；`/merchant` 仅 `MERCHANT` 角色可进。

### 机制
- 秒杀库存走 Redis Lua 原子脚本，异步下单由 RocketMQ 消费者落库；下单失败回滚库存（`rollback_stock.lua`）。
- 订单超时：MQ 延时消息 + `OrderTimeoutFallbackScanner` 定时兜底扫描（依赖 `@EnableScheduling`）。
- 缓存：活动逻辑过期 + 空值缓存 + 延迟双删（`cache` 模块与 `cache_sync_task` 表）。
- 限流与黑名单：滑动窗口 Lua 脚本，超阈值临时封禁 IP。
- AI 对话由独立 Python 服务提供，Java 只做鉴权、限流、内部票据签发与降级（`/api/ai/chat` -> `X-Internal-Ticket` -> tradepilot `/chat` -> 大模型）；Java 侧不引任何大模型 SDK。
- 商品搜索同一条链路（`/api/ai/search` -> `X-Internal-Ticket` -> tradepilot `/search` -> 商品目录 + 内存打分），但不经过大模型，所以读超时单独收短到 5s（`trademall.ai.search-read-timeout-millis`）：45s 是给推理留的，搜索卡 45s 只会白占 Tomcat 线程。失败一律 `R.fail(503)`，不用空列表冒充"没有匹配"。
- MQ 消费指标（topic/group/result 三维）+ 四个死信监听器把消息标记 DEAD 并可人工重放。
- 商品拆成 SPU（`product`）+ SKU（`product_sku`）：抢购仍按 SPU 维度挂活动（`flash_activity.product_id`），普通销售才分规格。SKU 扣减走条件 UPDATE（`WHERE stock >= #{quantity}`），库存不会扣成负数；并发扣减语义靠数据库保证，未在单测中覆盖。
- 购物车同一 SKU 再次加购是累加而非新增行（`uk_user_sku` 唯一索引兜底），单 SKU 上限 99，超出直接报错而不是静默截断；加购不预占库存，只校验并提示。
- 收货地址「同一用户最多一个默认地址」由服务层在事务内先清后设保证（跨行不变量数据库约束表达不了）。
- 普通订单：`trade_order` + `trade_order_item`。下单事务内校验地址归属与 SKU 在售、累加金额、逐条条件扣减库存（任一条扣不到就整单回滚并指明规格）、快照地址与规格、删掉已结算的购物车行，事务提交后才投超时关单的延迟消息——消息先发、事务后回滚，就会给一个不存在的订单关单。
- 一单只属于一个店铺：下单时把购物车行的 SKU→SPU 商家汇总，出现第二个店铺就整单拒绝（`购物车里包含多个店铺的商品，请分开结算`），订单上落 `merchant_id`。没有做「按店铺自动拆单」，是因为拆单要连带拆金额、拆退款口径、拆运费与优惠分摊，而这个项目里每一分钱都要能对得上；让买家分开结算，一笔订单就只有一笔钱、一个商家、一条退款链路。
- 普通订单的订单号前缀是 `TR`，秒杀订单是 `FM`，两条业务线各用各的进程内自增序列（见 `TradeOrderNoGenerator`）：共用一个生成器会让两条线互相拖慢，前缀分开后单号本身就能看出这笔钱来自哪条链路。
- 超时关单两套机制防重：延迟消息（`topic_trade_order_timeout`）是主路径，`TradeOrderTimeoutScanner` 只兜延迟消息丢了的那几条，两者都走同一条条件 UPDATE（`WHERE status='PENDING_PAY'`），只有真改动了一行才回补库存，所以同一条订单被关三次也只回补一次。
- 退款：一单一条（`after_sale` 的 `uk_order_no` 唯一索引 + 服务层前置校验），整单退，金额直接取订单 `total_amount`。整单退而不是部分退，是因为做部分退要引入退款明细、可退余量、多次退款的对账口径，这套东西没有支付网关的真实回调就只能靠约定，反而更容易算错账。驳回是终态（`REJECTED`）：退款单是资金凭证，允许改主意重提等于给重复打款留口子，真要再退走人工客服。
- 订单状态机：`PENDING_PAY → PAID → SHIPPED → COMPLETED`（另有 `PENDING_PAY → CANCELLED/TIMEOUT`，`PAID/SHIPPED/COMPLETED → REFUNDED`）。发货与确认收货都是条件 UPDATE（`WHERE status='PAID'` / `WHERE status='SHIPPED'`），并发下只会有一个请求真正改到行，改不到的那次按状态冲突报错，不靠先查后改。`ship_time` / `finish_time` 由同一句 UPDATE 用 `NOW()` 写入，时间戳和状态迁移永远一致。
- 退款审批的归属按订单判定：`after_sale.merchant_id` 只是申请时抄下的快照，商家能不能批，取决于订单自己的 `merchant_id`。如果按退款单上的快照判权，快照一旦写错或被改，A 店就能批掉 B 店的钱。
- 退款回补库存只在订单还是 `PAID`（未发货）时做：货已经发出去了，库存早就变成了在途或已签收的实物，把它加回可售库存会让同一件货卖两次；`SHIPPED`/`COMPLETED` 的退款只退钱不动库存。
- 表结构：`sys_user`、`product`、`flash_activity`、`seckill_order`、`mq_consume_log`、`cache_sync_task`、`product_sku`、`cart_item`、`user_address`、`trade_order`、`trade_order_item`、`after_sale`。
- 对外只读契约（`/api/agent/**`）按「调用方是外部服务」设计，不是给浏览器用的：它只暴露查询，不暴露任何写接口，也不复用内部 Service —— `AgentCatalogQueryService` 只注入 5 个 Mapper 并只调 `selectList`/`selectOne`。冒这个约束的原因是越权写在这个边界上最难被发现：外部服务拿到的 token 一旦泄露，写能力会被放大成资金风险，而只读边界泄露最多是数据可见性问题。
- 商品目录的 `ORDER BY id ASC` 不是审美选择：下游按 `offset` 增量拉全量建索引，`LIMIT/OFFSET` 本身没有快照语义，只要排序里出现非唯一列（或默认的无序返回），翻页途中插入或删除一条数据就会让相邻两页整体漂移，结果是漏商品或重复商品。按主键升序是最便宜的唯一排序，能保证「上一次拉到的最大 id」是一个可续传的水位线。
- 商品的 `skuCount` / `minPrice` 用「先分页取本页 id，再 `IN` 批量取 SKU、内存聚合」：逐商品回查在 `limit=100` 时是 101 次往返，且延迟随下游页大小线性放大；批量只有 2 次，且与页大小无关。没有在售 SKU 时 `minPrice` 输出 `null` 而不是 0，是因为 0 会被下游当成「免费」，`null` 才表示「无价可展示」。
- 只读订单 VO 里没有收货人姓名 / 手机号 / 省市区 / 详细地址这五个字段，这不是「暂时没加」而是刻意的：AI 客服回答「我的订单到哪了」只需要订单号、状态、金额与商品明细，地址对这条链路零价值，却是泄露后无法撤回的隐私。脱敏放在 VO 边界上（而不是在 Controller 里删字段或靠 `@JsonIgnore`），因为 VO 就是序列化契约本身——字段不存在，将来任何人都没法顺手把它加回响应里。
- 退款单的 `status` 走白名单而不是原样透传：`after_sale.status` 是枚举字符串，透传等于把「未知值返回空列表」伪装成「没有退款」，下游无法区分参数写错和真的没退款；白名单让非法值当场变成业务错误。

监控与告警：Actuator + Micrometer + 阈值告警引擎（见 monitor 包）。

## 测试

后端 338 个单元测试（`mvn -o test`，纯单测，不起 Spring 上下文、不需要 MySQL / Redis / RocketMQ），前端 `npm run build` 构建通过（42 个模块）。

CI 只跑这两步：后端 `mvn -B test` 与前端 `npm ci && npm run build`（见 `.github/workflows/ci.yml`）。

## 许可

见 `LICENSE`。
