-- TradeMall 增量迁移脚本（只给已有库手工按需执行，不是新库初始化脚本）
--
-- 为什么单独拆出来：新库由 schema.sql 一次建好全部 22 张表，不需要这些 ALTER；
-- 若和新库初始化混在同一个文件里执行，ALTER TABLE 会给 CREATE TABLE 已经建好的列再加一次，
-- 报 Duplicate column name 并以非零码退出，docker entrypoint 的 set -e 会直接中断，后续 data.sql 从不执行。
--
-- 已有库按需手工挑选尚未执行过的语句执行；同一段 ALTER 重复执行会报 Duplicate column name。
-- 本文件不在 /docker-entrypoint-initdb.d 中，docker-compose 首次启动不会自动执行它。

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
