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
    pay_amount     INT          NOT NULL DEFAULT 0 COMMENT '应付金额（分）：本期不接优惠券与运费，恒等于商品总额',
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
    item_amount INT          NOT NULL COMMENT '小计（分）= price × quantity',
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
    amount        INT          NOT NULL COMMENT '退款金额（分）：整单退，等于订单 total_amount',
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
