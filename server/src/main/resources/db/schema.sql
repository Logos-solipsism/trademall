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

-- 商品表（金额统一用「分」存整数，避免浮点误差）
CREATE TABLE IF NOT EXISTS product (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    merchant_id  BIGINT       NOT NULL COMMENT '所属商家',
    title        VARCHAR(100) NOT NULL COMMENT '商品名',
    description  VARCHAR(500) NOT NULL DEFAULT '' COMMENT '商品描述',
    origin_price INT          NOT NULL DEFAULT 0 COMMENT '原价（分）',
    cover_color  VARCHAR(20)  NOT NULL DEFAULT '#4f7cff' COMMENT '演示用：前端据此渲染商品色块',
    status       TINYINT      NOT NULL DEFAULT 1 COMMENT '1上架 0下架',
    deleted      TINYINT      NOT NULL DEFAULT 0,
    create_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_merchant (merchant_id)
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
    KEY idx_status (status)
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

