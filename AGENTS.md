# AGENTS.md · trademall 仓库约束

给在这个仓库里动代码的人（和 AI）看的规则。**先读这一页，再改代码。**
这里每一条都对应仓库里真实存在的约束，不是通用建议；与本文件冲突的做法以本文件为准。

---

## 1. 边界：只在这个仓库里干活

- 根目录是 `E:\my-project\trademall`。**不要读、不要写、不要「顺手修一下」任何同级目录**（`tradepilot`、`offermate`、`xhblogs` 等）。
- 唯一例外：需要核对跨语言契约（票据签名公式、`/api/agent/**` 字段）时，**只读** `tradepilot` 对应文件，不许改。
- 临时脚本、日志放 `server/target/` 等被 `.gitignore` 覆盖的位置，不要落到仓库根目录。
- 不提交 `.env`、真实密钥、数据库密码。

## 2. 依赖：不新增，除非有明确理由

- `server/pom.xml` 的依赖**不要随手加**。这个工程要能 `mvn -o`（离线）构建，新增依赖会让离线构建直接失败。
- 当前技术栈（**都是最新稳定版，不要降级**）：Spring Boot **4.2.0** / Java **17** / MyBatis-Plus **3.5.19**（`mybatis-plus-spring-boot4-starter`）/ RocketMQ starter **2.3.6** / JJWT **0.13.0** / springdoc **3.2.1**。
- **Knife4j 已移除**，接口文档是 springdoc，地址 `/swagger-ui.html`、OpenAPI JSON 在 `/v3/api-docs`。不要把 Knife4j 加回来（它没有 Boot 4 版本）。
- 前端 `web/package.json` 同理：`vue` / `vue-router` 之外谨慎新增。

## 3. 构建与测试

```bash
cd server && mvn -o test            # 唯一验收命令：离线、可重复、不需要任何中间件
cd server && mvn -o -DskipTests package
cd web && npm run build
```

- **测试数基线 464，只许增不许减。** 不要为了跑绿删断言、加 `@Disabled`、或把 `never()` 断言放宽。
- 绝大多数测试是纯 JUnit 5 + Mockito，不依赖中间件；只有 2 个文件用 `@SpringBootTest`，改动它们要额外小心。
- 改任何代码后都要跑一遍 `mvn -o test`。
- **跑测试前确认没有别的进程在同一个 `target/` 上构建**（并发 mvn 会互相覆盖，产生假的 `NoClassDefFound`）。

## 4. 数据库：schema.sql 是初始化脚本，不是迁移脚本

- `server/src/main/resources/db/schema.sql` 只在 MySQL 容器**首次启动**时执行，是纯粹的新库初始化脚本：只含 `CREATE DATABASE`/`USE`/全部 22 张表的 `CREATE TABLE IF NOT EXISTS`，不得出现 `ALTER TABLE`。
- 对**已存在的库**，改 `CREATE TABLE` 不会生效，必须手工按需执行 `server/src/main/resources/db/migrations.sql` 里的增量语句：该文件不在 `/docker-entrypoint-initdb.d` 中，不会自动执行；其中 `ALTER TABLE` 重复执行会报 `Duplicate column name`，按需挑选尚未执行过的语句。
- 金额一律用「分」（`int`/`long`），**全程不出现 `double`/`float`**。

## 5. 金额与并发：这是本项目最容易出错的地方

- **扣库存/扣券/退款一律用条件 UPDATE + 影响行数判断**，不许「先查后改」。
- 优惠分摊在 `CouponAllocator`，退款金额在 `RefundAmountCalculator`——**两者都是必须逐分对得上账的纯函数**，改动前先看它们的注释。
- 恒等式是硬约束：
  - `Σ(每行 discount_amount) == 订单总优惠`（一分不差）
  - 「无论分几次退、按什么顺序退，累计退回恰好等于该行净额」
  改动后必须补/跑不变量测试，不能只验一个固定用例。
- **秒杀链路不参与优惠券、不收运费**，这是**结构性约束**（`SeckillService` 不持有 `CouponService`，`SeckillOrder` 无券字段）。不要给它加券参数。

## 6. 对外契约：只读接口是设计，不是偷懒

- `/api/agent/**` 只暴露只读查询，**只注入查询 Mapper 且只调 `select`**。不要在这里加写操作。
- 鉴权走 **HMAC 内部票据**（`X-Internal-Ticket`），请求体**不含 `userId`**——用户身份只能来自票据。
- 返回体 `R<T>` 的字段顺序被 Jackson 固定为 `code, message, data`（`application.yml` 的 `spring.jackson.use-jackson2-defaults: true`）。**不要为了迁就实现去改测试断言。**

## 7. 代码风格

- `com.trademall.{common,modules,monitor}`。新类放进与其职责一致的包，不建平级杂项包。
- 用户身份只能从 `UserContext` 取，永远不要把 `userId` 作为请求参数接受。
- 统一响应体 `R.ok(...)` / `R.fail(...)`；异常走 `GlobalExceptionHandler`，不要在 controller 里手搓 `ResponseEntity`。
- **注释用中文，解释「为什么」而不是「做了什么」**；关键取舍要写清被否决的方案及原因。现有代码的注释密度就是标准，别写一句话注释了事。
- 日志用占位符：`log.info("... traceId={} userId={}", traceId, userId)`。

## 8. 观测：埋点不能改变行为

- `AiMetrics` 的计时用 Micrometer `Timer.Sample`，**不另起一套计时机制**。
- 分段耗时的起点必须在 `aiMetrics.start()` **之后**取，否则「转发 + 开销 ≤ 总耗时」这条恒等式不成立（这是踩过的坑）。
- 埋点失败必须静默，不能因为观测把主链路搞挂。

## 9. 文档是契约

- `README.md` 里的「已知边界」是对真实局限的披露，**不得删改、弱化或美化**。新局限可以加，旧的不能删。
- README 里的实测数字都要能复现。**不要编造没跑过的数字**，也不要拿「看起来合理」的估算值冒充实测。
- 删注释、删文档、把中文说明换成英文缩写，都算破坏性改动。
