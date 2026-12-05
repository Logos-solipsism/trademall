-- TradeMall 数据库初始化脚本
CREATE DATABASE IF NOT EXISTS trademall DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE trademall;

-- 用户表（买家 BUYER / 商家 MERCHANT）
CREATE TABLE IF NOT EXISTS sys_user (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    phone       VARCHAR(20)  NOT NULL COMMENT '手机号',
    password    VARCHAR(100) NOT NULL COMMENT 'BCrypt 密码',
    nickname    VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '昵称',
    role        VARCHAR(20)  NOT NULL DEFAULT 'BUYER' COMMENT 'BUYER/MERCHANT',
    status      TINYINT      NOT NULL DEFAULT 1 COMMENT '1正常 0禁用',
    deleted     TINYINT      NOT NULL DEFAULT 0,
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_phone (phone)
) ENGINE = InnoDB COMMENT '用户表';

-- 商品类目表（三级类目树）
-- 用 parent_id + level 两条自关联路径而不是「一张表一个层级」：
-- 三个层级各建一张表，会让「按类目筛商品要包含子类目」变成三段不同的 join，
-- 每加一层就要改一次查询；自关联表则只有一个 parent_id 索引要吃。
--
-- level 是冗余列而不是「按 parent 递归算出来」：树的深度被业务钉死在 3（见 CategoryService 的建类目校验），
-- 把层级落库让「取某个类目的子树」不必递归求深度，也让越级挂载（二级挂到三级下面）在写入时就能被拒。
-- 代价是移动类目要同时改后代的 level —— 但本批不提供「移动类目」，宁可不做也不留一个会算错的接口。
CREATE TABLE IF NOT EXISTS product_category (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    parent_id   BIGINT      NOT NULL DEFAULT 0 COMMENT '父类目 ID；0 表示一级类目（刻意不用 NULL：NULL 参与不了索引等值匹配，也做不了 DEFAULT）',
    name        VARCHAR(50) NOT NULL COMMENT '类目名：同级允许重名，重名属于运营排版问题，不属于数据完整性问题',
    level       TINYINT     NOT NULL DEFAULT 1 COMMENT '层级 1/2/3：由 parent 的 level + 1 推得，写入时校验，最大 3',
    sort        INT         NOT NULL DEFAULT 0 COMMENT '同级排序（小的在前）；同值再按 id 升序，保证两次请求顺序一致',
    status      TINYINT     NOT NULL DEFAULT 1 COMMENT '1启用 0停用：停用类目不出现在树上，其下商品也不再被该类目筛出来',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_parent (parent_id)
) ENGINE = InnoDB COMMENT '商品类目表（三级）';

-- 商品表（金额统一用「分」存整数，避免浮点误差）
CREATE TABLE IF NOT EXISTS product (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    merchant_id  BIGINT       NOT NULL COMMENT '所属商家',
    title        VARCHAR(100) NOT NULL COMMENT '商品名',
    description  VARCHAR(500) NOT NULL DEFAULT '' COMMENT '商品描述',
    origin_price INT          NOT NULL DEFAULT 0 COMMENT '原价（分）',
    cover_color  VARCHAR(20)  NOT NULL DEFAULT '#4f7cff' COMMENT '演示用：前端据此渲染商品色块',
    status       TINYINT      NOT NULL DEFAULT 1 COMMENT '1上架 0下架',
    category_id  BIGINT       NOT NULL DEFAULT 0 COMMENT '所属类目（product_category.id）；0 表示未归类，不会被任何类目筛选命中',
    rating_avg   INT          NOT NULL DEFAULT 0 COMMENT '评分均值 × 10（4.7 分存 47）：整数存，全程不出现浮点；0 表示暂无评价',
    review_count INT          NOT NULL DEFAULT 0 COMMENT '评价条数：与 rating_avg 在同一条条件 UPDATE 里原子自增，两者永远同进同退',
    rating_sum   INT          NOT NULL DEFAULT 0 COMMENT '评分总和（分×10 的累加）：rating_avg 的唯一计算依据，存它才能保证均值与评价提交顺序无关',
    favorite_count INT        NOT NULL DEFAULT 0 COMMENT '收藏数：由条件 UPDATE 增量维护（+1 只在 user_favorite 真的插进一行时执行，-1 带 WHERE favorite_count > 0）；不做 count(*)',
    deleted      TINYINT      NOT NULL DEFAULT 0,
    create_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_merchant (merchant_id),
    KEY idx_category (category_id)
) ENGINE = InnoDB COMMENT '商品表';

-- 抢购活动表
CREATE TABLE IF NOT EXISTS flash_activity (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    product_id      BIGINT       NOT NULL,
    merchant_id     BIGINT       NOT NULL,
    title           VARCHAR(100) NOT NULL COMMENT '活动标题',
    flash_price     INT          NOT NULL COMMENT '抢购价（分）',
    total_stock     INT          NOT NULL COMMENT '活动总库存',
    available_stock INT          NOT NULL COMMENT '数据库侧剩余库存（Redis 扣减成功后由消费者异步回写）',
    limit_per_user  INT          NOT NULL DEFAULT 1 COMMENT '每人限购件数，默认 1（一人一单）',
    start_time      DATETIME     NOT NULL,
    end_time        DATETIME     NOT NULL,
    status          TINYINT      NOT NULL DEFAULT 1 COMMENT '1有效 0已下线',
    version         INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    deleted         TINYINT      NOT NULL DEFAULT 0,
    create_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_product (product_id),
    KEY idx_merchant (merchant_id),
    KEY idx_time (start_time, end_time)
) ENGINE = InnoDB COMMENT '限时抢购活动表';

-- 抢购订单表
CREATE TABLE IF NOT EXISTS seckill_order (
    id            BIGINT      NOT NULL AUTO_INCREMENT,
    order_no      VARCHAR(40) NOT NULL COMMENT '订单号（对外暴露的业务主键）',
    user_id       BIGINT      NOT NULL,
    activity_id   BIGINT      NOT NULL,
    product_id    BIGINT      NOT NULL,
    flash_price   INT         NOT NULL COMMENT '成交价（分）',
    status        VARCHAR(20) NOT NULL DEFAULT 'PENDING_PAY' COMMENT 'PENDING_PAY/PAID/CANCELLED/TIMEOUT',
    pay_trade_no  VARCHAR(64) NULL COMMENT '支付网关流水号',
    pay_time      DATETIME    NULL,
    cancel_time   DATETIME    NULL,
    cancel_reason VARCHAR(50) NULL COMMENT 'TIMEOUT/CANCELLED',
    version       INT         NOT NULL DEFAULT 0 COMMENT '乐观锁：支付回调与超时关单并发时只有一方生效',
    deleted       TINYINT     NOT NULL DEFAULT 0,
    create_time   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no),
    -- 数据库层兜底「一人一单」：即使 Redis 判断失效，也不可能落下两单
    UNIQUE KEY uk_user_activity (user_id, activity_id),
    KEY idx_user_status (user_id, status),
    KEY idx_activity (activity_id)
) ENGINE = InnoDB COMMENT '抢购订单表';

-- MQ 消费幂等表：msg_id 唯一索引，插入成功 = 首次消费
CREATE TABLE IF NOT EXISTS mq_consume_log (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    msg_id      VARCHAR(64)  NOT NULL COMMENT 'RocketMQ 消息唯一 ID',
    topic       VARCHAR(100) NOT NULL,
    biz_key     VARCHAR(100) NOT NULL DEFAULT '' COMMENT '业务幂等键',
    status      VARCHAR(20)  NOT NULL DEFAULT 'CONSUMING' COMMENT 'CONSUMING/SUCCESS/FAILED/DEAD',
    retry_count INT          NOT NULL DEFAULT 0,
    error_msg   VARCHAR(500) NOT NULL DEFAULT '',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_msg_id (msg_id),
    KEY idx_status (status)
) ENGINE = InnoDB COMMENT 'MQ 消费幂等表';

-- 缓存补偿表：删缓存失败时落一条待补偿记录，由 MQ 消费者重试删除（TTL 兜底）
CREATE TABLE IF NOT EXISTS cache_sync_task (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    cache_key    VARCHAR(200) NOT NULL COMMENT '需要删除的缓存 key',
    status       VARCHAR(20)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/SUCCESS/FAILED',
    retry_count  INT          NOT NULL DEFAULT 0,
    error_msg    VARCHAR(500) NOT NULL DEFAULT '',
    create_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_status (status)
) ENGINE = InnoDB COMMENT '缓存删除补偿任务表';

-- SKU 表：一个 SPU（product）下挂多个规格库存单元。
-- 抢购活动仍然挂在 SPU 维度（flash_activity.product_id），普通销售才分规格 —— 刻意取舍。
CREATE TABLE IF NOT EXISTS product_sku (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    product_id   BIGINT       NOT NULL COMMENT '所属 SPU（product.id）',
    sku_code     VARCHAR(64)  NOT NULL COMMENT '商家侧规格编码，同 SPU 内唯一',
    spec_json    VARCHAR(200) NOT NULL DEFAULT '{}' COMMENT '规格键值对 JSON，如 {"颜色":"黑","尺码":"42"}',
    spec_desc    VARCHAR(100) NOT NULL DEFAULT '' COMMENT '展示用规格串，如 黑色 / 42',
    price        INT          NOT NULL COMMENT '售价（分）',
    stock        INT          NOT NULL DEFAULT 0 COMMENT '可售库存（扣减判定只认它）',
    locked_stock INT          NOT NULL DEFAULT 0 COMMENT '已下单未支付占用的库存：只做观测与对账，不参与扣减判定',
    status       TINYINT      NOT NULL DEFAULT 1 COMMENT '1在售 0下架',
    version      INT          NOT NULL DEFAULT 0,
    deleted      TINYINT      NOT NULL DEFAULT 0,
    create_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_product_sku_code (product_id, sku_code),
    KEY idx_product (product_id)
) ENGINE = InnoDB COMMENT '商品规格库存单元表';

-- 购物车表：没有 deleted 列 —— 购物车不是账本，删除即物理删除，不需要留痕
CREATE TABLE IF NOT EXISTS cart_item (
    id          BIGINT   NOT NULL AUTO_INCREMENT,
    user_id     BIGINT   NOT NULL,
    sku_id      BIGINT   NOT NULL,
    quantity    INT      NOT NULL DEFAULT 1 COMMENT '购买数量（1~99）',
    selected    TINYINT  NOT NULL DEFAULT 1 COMMENT '1勾选 0未勾选',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_sku (user_id, sku_id),
    KEY idx_user (user_id)
) ENGINE = InnoDB COMMENT '购物车表';

-- 收货地址表：同一用户最多一个默认地址（由服务层在事务内先清后设保证）
CREATE TABLE IF NOT EXISTS user_address (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    user_id        BIGINT       NOT NULL,
    receiver_name  VARCHAR(50)  NOT NULL COMMENT '收货人',
    receiver_phone VARCHAR(20)  NOT NULL COMMENT '收货手机号',
    province       VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '省',
    city           VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '市',
    district       VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '区/县',
    detail         VARCHAR(200) NOT NULL COMMENT '详细地址',
    is_default     TINYINT      NOT NULL DEFAULT 0 COMMENT '1默认 0非默认',
    deleted        TINYINT      NOT NULL DEFAULT 0,
    create_time    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_user (user_id)
) ENGINE = InnoDB COMMENT '收货地址表';

-- 普通交易订单表：从购物车结算生成，一单可含多个 SKU。
-- 金额一律「分」存整数；收货信息在下单时抄成快照，地址之后被改/删都不影响历史订单。
CREATE TABLE IF NOT EXISTS trade_order (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    order_no       VARCHAR(40)  NOT NULL COMMENT '订单号：TR + 时间戳 + 用户尾号 3 位 + 6 位自增序列',
    user_id        BIGINT       NOT NULL COMMENT '下单用户',
    merchant_id    BIGINT       NOT NULL COMMENT '订单所属商家：下单时按购物车行反查 SPU 写入，一单只属于一个店铺',
    total_amount   INT          NOT NULL DEFAULT 0 COMMENT '商品总额（分）= Σ(SKU 单价 × 数量)',
    pay_amount     INT          NOT NULL DEFAULT 0 COMMENT '应付金额（分）= total_amount − discount_amount + freight_amount（券只抵商品，运费不参与券但计入实付）',
    discount_amount INT         NOT NULL DEFAULT 0 COMMENT '优惠总额（分）：本单券抵扣合计，等于各行 discount_amount 之和',
    freight_amount INT          NOT NULL DEFAULT 0 COMMENT '运费（分）：商品总额满 9900 免运费，否则 1000；不参与优惠券，退款一律不退',
    refunded_amount INT         NOT NULL DEFAULT 0 COMMENT '已退金额（分，累加）：部分退款审批通过时由条件 UPDATE 累加；等于 total_amount − discount_amount 即视为整单退完',

    user_coupon_id BIGINT       NULL COMMENT '本单锁定的用户券 ID；为 NULL 表示无券订单（无券路径不进任何优惠分支）',
    status         VARCHAR(20)  NOT NULL DEFAULT 'PENDING_PAY' COMMENT 'PENDING_PAY/PAID/SHIPPED/COMPLETED/CANCELLED/TIMEOUT/REFUNDED',
    receiver_name  VARCHAR(50)  NOT NULL COMMENT '收货人快照',
    receiver_phone VARCHAR(20)  NOT NULL COMMENT '收货手机号快照',
    province       VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '省快照',
    city           VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '市快照',
    district       VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '区/县快照',
    detail         VARCHAR(200) NOT NULL COMMENT '详细地址快照',
    pay_trade_no   VARCHAR(64)  NULL COMMENT '支付网关流水号',
    pay_time       DATETIME     NULL,
    ship_time      DATETIME     NULL COMMENT '发货时间',
    express_company VARCHAR(30) NOT NULL DEFAULT '' COMMENT '快递公司：与 tracking_no 成对填写，两者都空表示自送/无需物流',
    tracking_no    VARCHAR(50)  NOT NULL DEFAULT '' COMMENT '运单号：与 express_company 成对填写，两者都空表示自送/无需物流',
    finish_time    DATETIME     NULL COMMENT '确认收货（交易完成）时间',
    cancel_time    DATETIME     NULL,
    cancel_reason  VARCHAR(50)  NULL COMMENT 'TIMEOUT/CANCELLED',
    version        INT          NOT NULL DEFAULT 0 COMMENT '乐观锁：支付与超时关单/取消并发时只有一方生效',
    deleted        TINYINT      NOT NULL DEFAULT 0,
    create_time    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no),
    KEY idx_user (user_id),
    KEY idx_merchant (merchant_id),
    KEY idx_status (status),
    -- 商家报表：按「商家 + 支付时间区间」聚合（说明见文件末尾 ⑧）
    KEY idx_merchant_pay_time (merchant_id, pay_time)
) ENGINE = InnoDB COMMENT '普通交易订单表';

-- 普通订单明细表：下单时把 SKU 编码/规格/单价抄成快照，商家之后改价改名不影响历史订单。
-- 没有 deleted / version：明细行是不可变快照，不单独改状态，逻辑删除只会让历史订单缺行。
CREATE TABLE IF NOT EXISTS trade_order_item (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    order_no    VARCHAR(40)  NOT NULL COMMENT '所属订单号',
    sku_id      BIGINT       NOT NULL COMMENT '规格 ID（回补库存时按它定位）',
    product_id  BIGINT       NOT NULL COMMENT '所属 SPU',
    sku_code    VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '规格编码快照',
    spec_desc   VARCHAR(100) NOT NULL DEFAULT '' COMMENT '规格展示串快照，如 黑色 / 42',
    price       INT          NOT NULL COMMENT '成交单价快照（分）',
    quantity    INT          NOT NULL COMMENT '购买数量',
    item_amount INT          NOT NULL COMMENT '小计（分）= price × quantity，不含优惠',
    discount_amount INT      NOT NULL DEFAULT 0 COMMENT '本行分摊到的优惠（分）：各行之和恒等于订单 discount_amount，尾差归最后一行',
    refunded_quantity INT    NOT NULL DEFAULT 0 COMMENT '已占用退款件数：可退件数 = quantity − refunded_quantity，只由带 WHERE quantity − refunded_quantity >= n 的条件 UPDATE 增加',
    refunded_amount   INT    NOT NULL DEFAULT 0 COMMENT '本行已退金额（分，累加）：审批通过时累加，且不许超过 item_amount − discount_amount（这一行真正付掉的钱）',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_order_no (order_no)
) ENGINE = InnoDB COMMENT '普通订单明细表';

-- 售后退款单表：一单一笔、整单退。
-- uk_order_no 把「一个订单只能申请一次退款」焊在数据库上：退款单是资金凭证，
-- 重复申请意味着可能重复打款，这条不变量不能只靠应用层。
CREATE TABLE IF NOT EXISTS after_sale (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    after_sale_no VARCHAR(40)  NOT NULL COMMENT '退款单号：AS + 时间戳 + 用户尾号 3 位 + 6 位自增序列',
    order_no      VARCHAR(40)  NOT NULL COMMENT '被退款的订单号（唯一索引：一单只允许一条退款单）',
    user_id       BIGINT       NOT NULL COMMENT '申请退款的买家',
    merchant_id   BIGINT       NOT NULL COMMENT '订单所属商家快照（申请时抄订单的 merchant_id，审批时以订单为准）',
    amount        INT          NOT NULL COMMENT '退款金额（分）：整单退，等于订单实付 total_amount + freight_amount（引入运费后仍保持「金额 = 实付」这条不变量）',
    reason        VARCHAR(200) NOT NULL DEFAULT '' COMMENT '买家填写的退款原因',
    status        VARCHAR(20)  NOT NULL DEFAULT 'APPLIED' COMMENT 'APPLIED/APPROVED/REJECTED/REFUNDED',
    remark        VARCHAR(200) NOT NULL DEFAULT '' COMMENT '商家审批备注（驳回原因）',
    refund_time   DATETIME     NULL COMMENT '打款完成时间',
    version       INT          NOT NULL DEFAULT 0 COMMENT '乐观锁：审批与驳回并发时只有一方生效',
    deleted       TINYINT      NOT NULL DEFAULT 0,
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_after_sale_no (after_sale_no),
    UNIQUE KEY uk_order_no (order_no),
    KEY idx_merchant (merchant_id)
) ENGINE = InnoDB COMMENT '售后退款单表';

-- ============ 优惠券（满减券） ============
-- 两张表分工：coupon_template 是「券长什么样、发多少」，user_coupon 是「谁手里有一张、现在什么状态」。
-- 不做券类型（满减/折扣/品类只做满减）与叠加：一旦允许叠加，"这一单的优惠该怎么摊到每一行商品上"
-- 就从一条公式变成一道分配题，而 trade_order_item.discount_amount 必须逐分对得上账。

-- 优惠券模板
-- 发放总量与每人限领的并发安全都落在数据库上（见 CouponTemplateMapper / UserCouponMapper 的条件 UPDATE
-- 与 user_coupon 的唯一索引），不引入分布式锁 —— 领券是超发高发场景，但项目里只有缓存重建用 SETNX，
-- 为领券扩大锁的使用面，等于让"哪些地方有锁"变得难以回答。
CREATE TABLE IF NOT EXISTS coupon_template (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    title            VARCHAR(60)  NOT NULL COMMENT '券名：展示在领券中心与订单上',
    merchant_id      BIGINT       NULL COMMENT '发行商家：NULL = 平台券（全场可用），非 NULL 时只能抵扣该店订单',
    discount_amount  INT          NOT NULL COMMENT '面额（分）：满 X 减 Y 里的 Y',
    threshold_amount INT          NOT NULL DEFAULT 0 COMMENT '使用门槛（分）：满 X 减 Y 里的 X，0 表示无门槛',
    total_count      INT          NOT NULL COMMENT '发放总量（张）',
    issued_count     INT          NOT NULL DEFAULT 0 COMMENT '已领数量：只允许由带条件的 UPDATE 自增，绝不由应用层读出来加一再写回',
    limit_per_user   INT          NOT NULL DEFAULT 1 COMMENT '每人限领张数',
    start_time       DATETIME     NOT NULL COMMENT '生效时间',
    end_time         DATETIME     NOT NULL COMMENT '失效时间',
    status           TINYINT      NOT NULL DEFAULT 1 COMMENT '1可领 0停止发放（已发出的券仍按各自有效期使用）',
    deleted          TINYINT      NOT NULL DEFAULT 0,
    create_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_status_end (status, end_time)
) ENGINE = InnoDB COMMENT '优惠券模板表';

-- 用户券（券实例）
-- 状态机：UNUSED →(下单)LOCKED →(支付)USED；订单取消/超时关单时 LOCKED → UNUSED，券回到用户手里。
-- 状态一变就带 status 条件 UPDATE，靠影响行数判断胜负 —— 与 trade_order 的状态流转同一套写法。
--
-- uk_template_seq 是每人限领的数据库兜底：条件 UPDATE 只能管住 issued_count（总量），
-- 管不住"同一个人领了几张"。两个并发请求都读到「我已领 1 张、限领 2 张」时会各自插一行，
-- 只有唯一索引能把第二行拦下来 —— 这里刻意把 (template_id, seq) 而不是 (template_id, user_id)
-- 做成唯一：seq 是"本模板下第几张"，它同时约束了总量口径，也让"每人最多 limit 张"变成可数的行数。
CREATE TABLE IF NOT EXISTS user_coupon (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    template_id BIGINT       NOT NULL COMMENT '所属券模板',
    user_id     BIGINT       NOT NULL COMMENT '持有人',
    seq         INT          NOT NULL COMMENT '本模板下的第几张（0 起）：与 template_id 组成唯一索引，兜底每人限领',
    status      VARCHAR(20)  NOT NULL DEFAULT 'UNUSED' COMMENT 'UNUSED/LOCKED/USED',
    order_no    VARCHAR(40)  NULL COMMENT '锁定/核销它的订单号，退回时清空（券要能被下一单复用）',
    use_time    DATETIME     NULL COMMENT '核销时间：支付成功那一刻写入',
    expire_time DATETIME     NOT NULL COMMENT '本张券的失效时间：领取时从模板抄一份，模板之后改有效期不影响已发出的券',
    version     INT          NOT NULL DEFAULT 0 COMMENT '乐观锁：与状态条件 UPDATE 并存，改状态一律带 status 条件',
    deleted     TINYINT      NOT NULL DEFAULT 0,
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_template_seq (template_id, seq),
    KEY idx_user_status (user_id, status),
    KEY idx_order_no (order_no)
) ENGINE = InnoDB COMMENT '用户优惠券实例表';


-- ============ 部分退款：退款单 + 退款明细 ============
-- 与 after_sale 的分工（两张表并存，各有各的账）：
--   after_sale 是「整单退」的老链路，uk_order_no 保证一单一条；
--   refund_order 是「按行部分退」的新链路，一单可以有多张（先退一件，过两天再退一件）。
--   合并成一张表会把 uk_order_no 这条不变量拆掉，而它正是"同一笔钱不会被打两次"的地基。
--
-- ⚠️ 退款金额口径（全套里最容易算错的地方，写死在这里，改之前先读完）：
--
--   一行商品真正付掉的钱 = item_amount − discount_amount        （不含运费，运费单独处理）
--     减 discount：退的是分摊后的实付，不是原价（按原价退＝把券的钱也退了，平台白亏一次补贴）。
--     不倒过来减运费份额：运费是加项不是减项 —— 用户付的是
--       Σ(item_amount − discount) + freight_amount = pay_amount，
--     把运费摊进商品里再退，等于「退一箱的一半时莫名其妙退一半运费」，而运费从来不是按件买的。
--     因此运费<b>不按行分摊</b>（trade_order_item 上刻意没有 freight 列）：它要么整笔退，要么一分不退。
--
--   退 k 件（k ≤ quantity − refunded_quantity）时：
--     goods = floor((item_amount − discount_amount) × 累计已退件数 / quantity) − 该行已退金额
--     ↑ 按「累计已退件数」算累计应收，本次只取增量：单件 333.33 分分三次退，是 333 + 333 + 334，
--       而不是 333 × 3 = 999 分永远差 1 分退不完。尾差自动落在最后一笔上。
--
--   运费退不退：只有「本次把整单所有行都退光」且「订单还没发货」时，才把 freight_amount 整笔退回。
--     收运费买的是「一次配送服务」：未发货＝服务还没开始，整单撤销就该把这一笔一起撤销；
--     已发货＝配送真实发生过（来回运费都是真金白银），部分退＝剩下的商品还要送，这两种一分不退。
--
--   因此退款单分两列记：goods_amount（商品钱，随明细逐行退）+ freight_amount（运费，要么整笔要么 0）。
--   amount = goods_amount + freight_amount。三列互相独立可查：算错哪一个，一眼就能看出是哪一个错。
CREATE TABLE IF NOT EXISTS refund_order (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    refund_no     VARCHAR(40)  NOT NULL COMMENT '退款单号：RF + 时间戳 + 用户尾号 3 位 + 6 位自增序列',
    order_no      VARCHAR(40)  NOT NULL COMMENT '被退款的订单号：允许多张（部分退款），不做唯一索引',
    user_id       BIGINT       NOT NULL COMMENT '申请退款的买家',
    merchant_id   BIGINT       NOT NULL COMMENT '订单所属商家快照：申请时抄订单的 merchant_id，审批时以订单为准',
    amount        INT          NOT NULL COMMENT '退款总额（分）= goods_amount + freight_amount',
    goods_amount  INT          NOT NULL COMMENT '退的商品钱（分）= Σ 各行按分摊后退回的钱；不含运费',
    freight_amount INT         NOT NULL DEFAULT 0 COMMENT '退的运费（分）：只有整单退完且订单未发货才 > 0，其余情况恒为 0',
    reason        VARCHAR(200) NOT NULL DEFAULT '' COMMENT '买家填写的退款原因',
    status        VARCHAR(20)  NOT NULL DEFAULT 'APPLIED' COMMENT 'APPLIED/APPROVED/REJECTED/REFUNDED',
    remark        VARCHAR(200) NOT NULL DEFAULT '' COMMENT '商家审批备注（驳回原因）',
    refund_time   DATETIME     NULL COMMENT '打款完成时间',
    version       INT          NOT NULL DEFAULT 0 COMMENT '乐观锁：审批与驳回并发时只有一方生效',
    deleted       TINYINT      NOT NULL DEFAULT 0,
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_no (refund_no),
    KEY idx_order_no (order_no),
    KEY idx_merchant_status (merchant_id, status)
) ENGINE = InnoDB COMMENT '部分退款单表';

-- 退款明细：退的是哪一行、退几件、这一行退多少钱。
-- 为什么件数与金额分开记而不"用单价算回来"：单价 × 件数 是原价口径，而退款要退的是分摊之后的钱；
-- 反过来「金额 ÷ 单价」也推不回件数（有优惠时除不尽）。两个数都是事实，都落库，对账时互相验证。
CREATE TABLE IF NOT EXISTS refund_item (
    id            BIGINT   NOT NULL AUTO_INCREMENT,
    refund_no     VARCHAR(40) NOT NULL COMMENT '所属退款单号',
    order_no      VARCHAR(40) NOT NULL COMMENT '所属订单号（冗余：按订单统计已退金额时不必 join 退款单）',
    order_item_id BIGINT   NOT NULL COMMENT 'trade_order_item.id：退的是哪一行',
    sku_id        BIGINT   NOT NULL COMMENT '规格 ID 快照：审核通过要回补库存时按它定位',
    quantity      INT      NOT NULL COMMENT '本次退几件',
    amount        INT      NOT NULL COMMENT '本行本次退回的钱（分）：按分摊后的实付口径算（item_amount − discount_amount 按件取增量），不含运费',
    create_time   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_refund_no (refund_no),
    KEY idx_order_item (order_item_id)
) ENGINE = InnoDB COMMENT '退款明细表（退的哪一行、几件、多少钱）';


-- ============ 商品评价 ============
-- uk_order_item 是「同一订单行只能评一次」的唯一保障，也是这条业务规则的数据库兜底：
-- 应用层的「查一下有没有评过」只能给人一句人话，管不住并发 —— 两个请求同时读到"没评过"时
-- 都会去插，只有唯一索引能把第二行拦下来。评价是公开内容，重复两次就是刷屏。
--
-- 为什么还要 order_no / user_id / product_id 三列都落库而不靠 order_item_id 反查：
--   · user_id：评价列表与「我的评价」都会直接按它过滤，join 回订单表只为拿一个已知的归属人，
--     而归属在插入那一刻就该被钉死（订单表日后若归档，历史评价不该跟着失联）；
--   · product_id：评分聚合与详情页拉评价都按它走，见下面的 idx_product；
--   · order_no：售后/风控要按订单看评价，缺了它就要 join 明细表才能知道这条评价属于哪一单。
--
-- images 只存字符串（逗号分隔的 URL 或不存），本批不接文件服务 —— 列留着是为了以后加图片评价时
-- 不必再改一次表结构，而不是承诺这个接口能上传图片。
CREATE TABLE IF NOT EXISTS product_review (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    order_no      VARCHAR(40)  NOT NULL COMMENT '所属订单号快照',
    order_item_id BIGINT       NOT NULL COMMENT 'trade_order_item.id：唯一索引落在这里，同一订单行只能评一次',
    product_id    BIGINT       NOT NULL COMMENT '被评商品：评分聚合与详情页评价列表都按它走',
    user_id       BIGINT       NOT NULL COMMENT '评价人：插入时从订单抄下来，之后不再回查订单',
    rating        TINYINT      NOT NULL COMMENT '评分 1~5 分（整数，不存 4.5 这种半个星）',
    content       VARCHAR(500) NOT NULL DEFAULT '' COMMENT '评价正文',
    images        VARCHAR(1000) NOT NULL DEFAULT '' COMMENT '图片地址串（逗号分隔）：本批只存字符串，不接文件服务',
    anonymous     TINYINT      NOT NULL DEFAULT 0 COMMENT '1匿名 0实名：匿名只影响展示，归属与去重照常按 user_id',
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    -- 「同一订单行只能评一次」焊在数据库上：并发 10 个请求，只有一个能插进来
    UNIQUE KEY uk_order_item (order_item_id),
    -- 评价列表按 商品 + 时间倒序 翻页；索引顺序必须与 ORDER BY 一致，否则退化成 filesort
    KEY idx_product (product_id, create_time)
) ENGINE = InnoDB COMMENT '商品评价表';

-- 物流轨迹表：发货之后「包裹到哪了」。
--
-- 只有商家手工追加，不接任何真实快递公司 API —— 这是可解释的取舍：接 API 要签约、要按单号
-- 逐个轮询并落缓存，而本项目的验收命令是「离线、不需要任何中间件」，接了也验不了。
-- 手工追加的代价是商家要自己抄，收益是这条链路完全离线可测，且轨迹的写法与真实接口一致
-- （一条追加 = 一条事件），将来要接 API 时只是把「谁调用 append」换掉，表结构不用动。
--
-- 刻意<b>没有 deleted</b>：物流轨迹是<b>不可变的事件流</b>。写错了应该补一条更正
-- （例如「上一站的到达时间录错了，实际 14:05 到达」），而不是把历史抹掉 ——
-- 抹掉之后就再也答不上「用户当时看到的是什么」，而这正是售后纠纷里唯一能对质的东西。
-- 逻辑删除列在这里是有害的：它给了「删掉一条轨迹」一个看起来无害的入口。
--
-- 也刻意<b>没有 status 列</b>：轨迹的状态描述就是一段人话（status_desc），
-- 把它枚举化会立刻遇到「快递公司有 30 种状态而本平台只认 5 种」的映射问题，
-- 而那张映射表在这个项目里没有任何下游消费者。
CREATE TABLE IF NOT EXISTS order_logistics_trace (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    order_no    VARCHAR(40)  NOT NULL COMMENT '所属订单号（trade_order.order_no）',
    trace_time  DATETIME     NOT NULL COMMENT '轨迹发生时间：由商家填写，不是入库时间（补录历史轨迹很常见）',
    status_desc VARCHAR(100) NOT NULL COMMENT '状态描述，如「【杭州转运中心】已发出」：展示原文，不做枚举',
    location    VARCHAR(100) NOT NULL DEFAULT '' COMMENT '所在地，可为空串',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入库时间：与 trace_time 分开，才能分辨「补录」与「实时上报」',
    PRIMARY KEY (id),
    -- 查询恒为「按订单查、按时间正序」：索引顺序必须与 ORDER BY 一致，反过来建就是 filesort
    KEY idx_order_time (order_no, trace_time)
) ENGINE = InnoDB COMMENT '订单物流轨迹表（事件流，不可变、无逻辑删除）';

-- 收藏表。
-- uk_user_product 是「重复收藏幂等」的<b>唯一</b>保障：并发 10 个收藏请求都会读到「没收藏过」，
-- 前置查询挡不住任何一个，只有唯一索引能让第二个到第十个插入失败。
-- 而「收藏数只加 1」依赖的正是「插入成功」这个事实 —— 计数绝不能由前置查询驱动。
CREATE TABLE IF NOT EXISTS user_favorite (
    id          BIGINT   NOT NULL AUTO_INCREMENT,
    user_id     BIGINT   NOT NULL COMMENT '收藏人（只来自 UserContext，永远不是请求参数）',
    product_id  BIGINT   NOT NULL COMMENT '被收藏的商品',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '收藏时间：取消后重收会得到新的一行、新的时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_product (user_id, product_id),
    -- 收藏列表按「收藏时间倒序」翻页，索引顺序与 ORDER BY 对齐
    KEY idx_user_time (user_id, create_time)
) ENGINE = InnoDB COMMENT '商品收藏表';

-- 浏览记录表。
-- 与收藏表最大的区别：<b>同一商品只保留一条</b>，再次浏览是更新 browse_time 而不是插新行 ——
-- 否则翻十次详情页就会在「我的足迹」里留下十行一模一样的商品，这个列表就没人看了。
-- 这个「更新而非插入」由 uk_user_product + INSERT ... ON DUPLICATE KEY UPDATE 实现，
-- 见 UserBrowseHistoryMapper 的注释（先查后改会有并发问题，那里写了为什么不选它）。
CREATE TABLE IF NOT EXISTS user_browse_history (
    id          BIGINT   NOT NULL AUTO_INCREMENT,
    user_id     BIGINT   NOT NULL COMMENT '浏览人（未登录不记录：没有身份的足迹既拼不出「我的」，也归不了属）',
    product_id  BIGINT   NOT NULL COMMENT '被浏览的商品',
    browse_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最近一次浏览时间：重复浏览只更新这一列',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_product (user_id, product_id),
    KEY idx_user_time (user_id, browse_time)
) ENGINE = InnoDB COMMENT '商品浏览记录表';

-- ============ 增量迁移（已有库执行这一段；新建库由上面对应的 CREATE TABLE 覆盖） ============
-- 说明：MySQL 不支持 ADD COLUMN IF NOT EXISTS，重复执行会报 Duplicate column name，可按需手工挑选；
-- 每条语句只加一列 / 一个索引，失败一条不影响其它条。

-- ① 运费与已退金额（任务 B）
ALTER TABLE trade_order
    ADD COLUMN freight_amount  INT NOT NULL DEFAULT 0
        COMMENT '运费（分）：商品总额满 9900 免运费，否则 1000；不参与优惠券，只在整单退完且未发货时随单退' AFTER discount_amount;

ALTER TABLE trade_order
    ADD COLUMN refunded_amount INT NOT NULL DEFAULT 0
        COMMENT '已退金额（分，累加）：部分退款审批通过时由条件 UPDATE 累加；等于 total_amount − discount_amount 即视为整单退完' AFTER freight_amount;

ALTER TABLE trade_order
    MODIFY COLUMN pay_amount INT NOT NULL DEFAULT 0
        COMMENT '应付金额（分）= total_amount − discount_amount + freight_amount（券只抵商品，运费不参与券但计入实付）';

-- ② 逐行退款余量（任务 A 的并发安全底座）
ALTER TABLE trade_order_item
    ADD COLUMN refunded_quantity INT NOT NULL DEFAULT 0
        COMMENT '已占用退款件数：可退件数 = quantity − refunded_quantity，只由带 WHERE quantity − refunded_quantity >= n 的条件 UPDATE 增加' AFTER discount_amount;

ALTER TABLE trade_order_item
    ADD COLUMN refunded_amount INT NOT NULL DEFAULT 0
        COMMENT '本行已退金额（分，累加）：审批通过时累加，且不许超过 item_amount − discount_amount（这一行真正付掉的钱）' AFTER refunded_quantity;

-- ③ 商品分类 + 评分聚合（本批：三级类目树 / 商品评价）
-- 三列的 DEFAULT 都不是摆设：老库里的商品本来就存在，ALTER 之后它们会一律落在
-- category_id=0（未归类，不会被任何类目筛选命中）与 rating_avg=0 / review_count=0（暂无评价）上，
-- 语义与「从没评过」完全一致，不需要任何回填脚本。
ALTER TABLE product
    ADD COLUMN category_id BIGINT NOT NULL DEFAULT 0
        COMMENT '所属类目（product_category.id）；0 表示未归类，不会被任何类目筛选命中' AFTER status;

ALTER TABLE product
    ADD COLUMN rating_avg INT NOT NULL DEFAULT 0
        COMMENT '评分均值 × 10（4.7 分存 47）：整数存，全程不出现浮点；0 表示暂无评价' AFTER category_id;

ALTER TABLE product
    ADD COLUMN review_count INT NOT NULL DEFAULT 0
        COMMENT '评价条数：与 rating_avg 在同一条条件 UPDATE 里原子自增，两者永远同进同退' AFTER rating_avg;
ALTER TABLE product
    ADD COLUMN rating_sum INT NOT NULL DEFAULT 0
    COMMENT '评分总和（分×10 的累加）：rating_avg 的唯一计算依据' AFTER review_count;

-- 按类目筛商品走的就是这条索引（含子类目是 IN (...) ，同样是等值匹配）
ALTER TABLE product
    ADD KEY idx_category (category_id);

-- ④ 商品评价表（已有的库靠这一条建表；新建库由上面的 CREATE TABLE IF NOT EXISTS 覆盖）
CREATE TABLE IF NOT EXISTS product_review (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    order_no      VARCHAR(40)  NOT NULL COMMENT '所属订单号快照',
    order_item_id BIGINT       NOT NULL COMMENT 'trade_order_item.id：唯一索引落在这里，同一订单行只能评一次',
    product_id    BIGINT       NOT NULL COMMENT '被评商品：评分聚合与详情页评价列表都按它走',
    user_id       BIGINT       NOT NULL COMMENT '评价人：插入时从订单抄下来，之后不再回查订单',
    rating        TINYINT      NOT NULL COMMENT '评分 1~5 分（整数，不存 4.5 这种半个星）',
    content       VARCHAR(500) NOT NULL DEFAULT '' COMMENT '评价正文',
    images        VARCHAR(1000) NOT NULL DEFAULT '' COMMENT '图片地址串（逗号分隔）：本批只存字符串，不接文件服务',
    anonymous     TINYINT      NOT NULL DEFAULT 0 COMMENT '1匿名 0实名：匿名只影响展示，归属与去重照常按 user_id',
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_item (order_item_id),
    KEY idx_product (product_id, create_time)
) ENGINE = InnoDB COMMENT '商品评价表';

-- ⑤ 商品类目树（同样的理由：老库要靠这一条建表）
CREATE TABLE IF NOT EXISTS product_category (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    parent_id   BIGINT      NOT NULL DEFAULT 0 COMMENT '父类目 ID；0 表示一级类目（刻意不用 NULL：NULL 参与不了索引等值匹配，也做不了 DEFAULT）',
    name        VARCHAR(50) NOT NULL COMMENT '类目名：同级允许重名，重名属于运营排版问题，不属于数据完整性问题',
    level       TINYINT     NOT NULL DEFAULT 1 COMMENT '层级 1/2/3：由 parent 的 level + 1 推得，写入时校验，最大 3',
    sort        INT         NOT NULL DEFAULT 0 COMMENT '同级排序（小的在前）；同值再按 id 升序，保证两次请求顺序一致',
    status      TINYINT     NOT NULL DEFAULT 1 COMMENT '1启用 0停用：停用类目不出现在树上，其下商品也不再被该类目筛出来',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_parent (parent_id)
) ENGINE = InnoDB COMMENT '商品类目表（三级）';

-- ⑤ 物流轨迹 + 收藏计数（本批）
--
-- 两个列的 DEFAULT 都是空串：老库里的订单本来就「没有快递信息」，
-- ALTER 之后它们落在 '' 上，语义是「自送 / 无需物流」，不需要任何回填脚本。
-- 不用 NULL 表示「没填」：这一对字段的校验规则是「要么都填、要么都不填」，
-- 用 NULL 就得同时处理 '' 与 NULL 两种「空」，校验会退化成三个分支。
ALTER TABLE trade_order
    ADD COLUMN express_company VARCHAR(30) NOT NULL DEFAULT ''
        COMMENT '快递公司：与 tracking_no 成对填写，两者都空表示自送/无需物流' AFTER ship_time;

ALTER TABLE trade_order
    ADD COLUMN tracking_no VARCHAR(50) NOT NULL DEFAULT ''
        COMMENT '运单号：与 express_company 成对填写，两者都空表示自送/无需物流' AFTER express_company;

-- 收藏数从 0 起算：老库里的商品确实一次都没被收藏过，语义与「从没收藏」完全一致
ALTER TABLE product
    ADD COLUMN favorite_count INT NOT NULL DEFAULT 0
        COMMENT '收藏数：由条件 UPDATE 增量维护（+1 只在 user_favorite 真的插进一行时执行，-1 带 WHERE favorite_count > 0）；不做 count(*)' AFTER review_count;

-- ⑥ 物流轨迹表（老库靠这一条建表；新建库由上面的 CREATE TABLE IF NOT EXISTS 覆盖）
CREATE TABLE IF NOT EXISTS order_logistics_trace (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    order_no    VARCHAR(40)  NOT NULL COMMENT '所属订单号（trade_order.order_no）',
    trace_time  DATETIME     NOT NULL COMMENT '轨迹发生时间：由商家填写，不是入库时间（补录历史轨迹很常见）',
    status_desc VARCHAR(100) NOT NULL COMMENT '状态描述，如「【杭州转运中心】已发出」：展示原文，不做枚举',
    location    VARCHAR(100) NOT NULL DEFAULT '' COMMENT '所在地，可为空串',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入库时间：与 trace_time 分开，才能分辨「补录」与「实时上报」',
    PRIMARY KEY (id),
    KEY idx_order_time (order_no, trace_time)
) ENGINE = InnoDB COMMENT '订单物流轨迹表（事件流，不可变、无逻辑删除）';

-- ⑦ 收藏表与浏览记录表
CREATE TABLE IF NOT EXISTS user_favorite (
    id          BIGINT   NOT NULL AUTO_INCREMENT,
    user_id     BIGINT   NOT NULL COMMENT '收藏人（只来自 UserContext，永远不是请求参数）',
    product_id  BIGINT   NOT NULL COMMENT '被收藏的商品',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '收藏时间：取消后重收会得到新的一行、新的时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_product (user_id, product_id),
    KEY idx_user_time (user_id, create_time)
) ENGINE = InnoDB COMMENT '商品收藏表';

CREATE TABLE IF NOT EXISTS user_browse_history (
    id          BIGINT   NOT NULL AUTO_INCREMENT,
    user_id     BIGINT   NOT NULL COMMENT '浏览人（未登录不记录：没有身份的足迹既拼不出「我的」，也归不了属）',
    product_id  BIGINT   NOT NULL COMMENT '被浏览的商品',
    browse_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最近一次浏览时间：重复浏览只更新这一列',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_product (user_id, product_id),
    KEY idx_user_time (user_id, browse_time)
) ENGINE = InnoDB COMMENT '商品浏览记录表';

-- ⑧ 商家报表的覆盖索引
--
-- 报表的三条查询形状完全一致：WHERE merchant_id = ? AND pay_time >= ? AND pay_time < ?
--   GROUP BY ...（其中两条还要按 pay_time 分组/排序）。
-- 只靠 idx_merchant 的话，MySQL 会先把这家店的全部历史订单回表捞出来，再逐行比 pay_time ——
-- 店铺开得越久越慢，而报表恰恰是「每开一次页面就重跑一遍」的查询。
-- (merchant_id, pay_time) 让「这家店 + 这段时间」直接落在一段连续索引上，回表行数只剩窗口内的那些。
--
-- 为什么不把 status 也塞进索引：status 是低基数枚举，作为第三列对区间收窄几乎没有贡献
-- （pay_time 已经把范围限死了），却会让索引更宽、写入更贵。
ALTER TABLE trade_order
    ADD KEY idx_merchant_pay_time (merchant_id, pay_time);


-- ⑨ 商品推荐结果表（离线算好、在线只查）
--
-- 这张表存在的唯一理由：推荐不能现算。请求时现算 = 查足迹 → 找相似 → 排序，
-- 那是把离线计算塞进请求路径，热门用户一多就扛不住（参考 Gorse 的分层：master 训练 / worker 算 / server 只读）。
-- 所以「算什么」发生在 RecommendationJob 里，「读什么」发生在 RecommendationService 里，两边只通过这张表见面。
--
-- user_id = 0 是**保留值**，代表「全站热销榜」而不是某个真人（真人 id 从 1 开始）：
-- 冷启动/兜底必须读到一个离线就算好的热销榜，否则在线接口为了兜底又得现算一遍，
-- 这张表「在线只读」的边界当场就破了。用 0 而不是单独建一张 hot_product 表：
-- 两张表意味着两套读法、两套排序、两处 DDL，而它们的查询形状完全一样。
--
-- 覆盖写：Job 每轮「先批量 upsert 新结果，再删掉掉榜的旧行」，所以同一用户的结果永远是同一轮算出来的，
-- 不会出现「一半是上个月的、一半是这个月的」；顺序也不能反过来 —— 先全删再插会留下一个
-- 「这个用户没有任何推荐」的窗口，而热销榜（user_id=0）正是兜底本身，它一空新用户就看到空列表。
CREATE TABLE IF NOT EXISTS user_recommendation (
    id           BIGINT      NOT NULL AUTO_INCREMENT,
    user_id      BIGINT      NOT NULL COMMENT '被推荐的用户；0 = 全站热销榜（保留值，不对应任何真人）',
    product_id   BIGINT      NOT NULL COMMENT '被推荐的商品',
    score        INT         NOT NULL DEFAULT 0 COMMENT '推荐分 × 1000 的整数（1000 = 满分）：整数存，全程不出现浮点',
    -- 长度 32 而不是任务书写的 20：枚举值里 favorited_same_category 是 23 个字符，
    -- 用 VARCHAR(20) 在严格模式下插入直接报错、在非严格模式下会被静默截断成
    -- 'favorited_same_cate' —— 而 reason 的全部价值就是「可追溯」，截断之后它既不等于任何枚举值，
    -- 也没法按它分组统计。宁可把列放宽，也不让一个语义列存进读得出来但认不出来的东西。
    reason       VARCHAR(32) NOT NULL DEFAULT 'hot' COMMENT '推荐理由（枚举值，不做自然语言生成）：bought_same_category / favorited_same_category / browsed_same_category / hot',
    generated_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '这一行是哪一轮算出来的：覆盖写会把整批一起刷新',
    PRIMARY KEY (id),
    -- 同一用户同一商品只留一条：覆盖写的 upsert 依赖它才能把「重复插入」变成「更新分数」
    UNIQUE KEY uk_user_product (user_id, product_id),
    -- 在线查询只走这一个索引：WHERE user_id = ? ORDER BY score DESC LIMIT ?
    -- 索引方向必须与 ORDER BY 一致（降序），否则 MySQL 要先把该用户全部候选读出来再 filesort。
    -- 注意 DESC 索引需要 MySQL 8.0+；低版本会忽略方向但仍能用于等值前缀，正确性不受影响，只是多一次排序。
    KEY idx_user_score (user_id, score DESC)
) ENGINE = InnoDB COMMENT '商品推荐结果表（离线算好、在线只查；user_id=0 为全站热销榜）';
