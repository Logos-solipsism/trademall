# trademall

Java 电商后端（Spring Boot 3）：商品与秒杀活动、Redis + Lua 原子扣减库存、RocketMQ 异步下单与超时关单、JWT 登录与商户/订单接口，前端为 Vue 3 单页应用。

## 技术栈

| 层 | 选型 |
| --- | --- |
| 运行时 | JDK 17 |
| 框架 | Spring Boot 3.2.5（Web / AOP / Validation / Actuator） |
| 持久层 | MyBatis-Plus 3.5.5 + MySQL 8.0 |
| 缓存与限流 | Redis 7.2（Lua 脚本扣减库存、空值缓存、黑名单） |
| 消息 | RocketMQ 5.1.4（rocketmq-spring-boot-starter 2.3.0） |
| 鉴权 | JWT（jjwt 0.12.5）+ Spring Security Crypto（BCrypt） |
| 接口文档 | Knife4j 4.5.0（OpenAPI 3） |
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

## 目录结构

```
trademall/
├── server/                 # Spring Boot 后端
│   └── src/main/java/com/trademall/
│       ├── TradeMallApplication.java
│       ├── common/         # 统一返回体、异常、缓存、限流、黑名单、MQ、链路追踪
│       ├── config/         # Web / MyBatis-Plus / Redis / Knife4j 等配置
│       ├── modules/        # 业务模块：activity agent auth bench cache merchant mq order product seckill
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

`/api/merchant`（商户）
- `POST /product` 创建商品，`GET /product/mine` 我的商品
- `POST /activity` 创建活动，`PUT /activity/{id}` 调整库存，`GET /activity/mine` 我的活动
- `GET /activity/{id}/orders` 活动订单

`/api/agent`（外部 Agent 服务调用，需 `X-Agent-Token`）
- `GET /health` 探活
- `GET /activities` 活动查询
- `GET /orders` 订单查询

`/api/bench`（压测辅助，仅用于本地验证）
- `POST /reset/{activityId}` 重置活动库存与缓存
- `POST /seckill-async/{activityId}`、`POST /seckill-sync/{activityId}` 同步 / 异步秒杀
- `POST /force-timeout/{orderNo}` 强制触发超时关单
- `GET /stats/{activityId}` 库存与订单统计
- `GET /cache-load-count`、`POST /cache-load-count/reset` 缓存回源计数
- `GET /blacklist-stats`、`POST /blacklist/reset` 黑名单状态

### 机制
- 秒杀库存走 Redis Lua 原子脚本，异步下单由 RocketMQ 消费者落库；下单失败回滚库存（`rollback_stock.lua`）。
- 订单超时：MQ 延时消息 + `OrderTimeoutFallbackScanner` 定时兜底扫描（依赖 `@EnableScheduling`）。
- 缓存：活动逻辑过期 + 空值缓存 + 延迟双删（`cache` 模块与 `cache_sync_task` 表）。
- 限流与黑名单：滑动窗口 Lua 脚本，超阈值临时封禁 IP。
- MQ 消费指标（topic/group/result 三维）+ 三个死信监听器把消息标记 DEAD 并可人工重放。
- 表结构：`sys_user`、`product`、`flash_activity`、`seckill_order`、`mq_consume_log`、`cache_sync_task`。

监控与告警：Actuator + Micrometer + 阈值告警引擎（见 monitor 包）。

## 测试

```bash
cd server && mvn -o test
```

## 许可

见 `LICENSE`。
