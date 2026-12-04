package com.trademall.modules.coupon;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.modules.coupon.entity.CouponTemplate;
import com.trademall.modules.coupon.entity.UserCoupon;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * schema.sql 与实体类的对齐检查。
 *
 * <p>本机没有 MySQL（docker-compose 里的库起不来），所以「新表能被 schema.sql 正确创建」
 * 这件事用两层来钉：
 * <ol>
 *   <li><b>结构层</b>：把 schema.sql 读出来，确认三件新表 / 新列真的写进去了，
 *       且注释里的关键约束（唯一索引、状态枚举）没有在后续编辑中被删掉；</li>
 *   <li><b>映射层</b>：用 MyBatis-Plus 的 {@link TableInfoHelper} 解析实体，确认每个 Java 字段
 *       在 DDL 里都有同名列 —— 这一条能挡住"加了字段忘了加列"这类运行时才会炸的错误，
 *       而那个错误只在真连上数据库插入时才会出现。</li>
 * </ol>
 *
 * <p>为什么不用 H2 跑一遍：H2 与 MySQL 的 DDL 方言不完全兼容（ENGINE / COMMENT / ON UPDATE
 * 这些写法都要改），在 H2 上通过并不能证明 MySQL 能建起来，反而会让人误以为验过了。
 */
class CouponSchemaTest {

    private static final Path SCHEMA = Path.of("src/main/resources/db/schema.sql");

    private static String schema;

    @BeforeAll
    static void loadSchema() throws IOException {
        assertTrue(Files.exists(SCHEMA), "schema.sql 必须存在于 " + SCHEMA.toAbsolutePath());
        schema = Files.readString(SCHEMA, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("schema.sql 里新增了 coupon_template 与 user_coupon 两张表")
    void schemaCreatesCouponTables() {
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS coupon_template"),
                "缺少 coupon_template 建表语句");
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS user_coupon"),
                "缺少 user_coupon 建表语句");
    }

    @Test
    @DisplayName("coupon_template：面额/门槛/有效期/总量/每人限领五个业务字段齐全")
    void couponTemplateHasAllBusinessColumns() {
        String ddl = tableBlock("coupon_template");
        for (String column : List.of("discount_amount", "threshold_amount", "total_count",
                "issued_count", "limit_per_user", "start_time", "end_time", "status")) {
            assertTrue(ddl.contains(column), "coupon_template 缺少列 " + column);
        }
    }

    @Test
    @DisplayName("user_coupon：uk_template_seq 唯一索引存在 —— 每人限领的数据库兜底，删了它领券就会超领")
    void userCouponKeepsPerUserLimitIndex() {
        String ddl = tableBlock("user_coupon");
        assertTrue(ddl.contains("UNIQUE KEY uk_template_seq (template_id, seq)"),
                "uk_template_seq 是每人限领的唯一保障，不能被删掉或改成普通索引");
        assertTrue(ddl.contains("status"), "user_coupon 必须有状态列");
        assertTrue(ddl.contains("order_no"), "user_coupon 必须记订单号，退券时要靠它证明锁的是哪一单");
    }

    @Test
    @DisplayName("user_coupon 的 status 注释里写全了三个状态，不会出现第四个没人处理的取值")
    void userCouponStatusSetIsExplicit() {
        String ddl = tableBlock("user_coupon");
        assertTrue(ddl.contains("'UNUSED/LOCKED/USED'"), "状态枚举必须与 UserCoupon 的三个常量一致：" + ddl);
    }

    @Test
    @DisplayName("trade_order 新增 discount_amount 与 user_coupon_id 两列（无券订单靠 user_coupon_id 为 NULL 分流）")
    void tradeOrderHasDiscountAndCouponColumns() {
        String ddl = tableBlock("trade_order");
        assertTrue(ddl.contains("discount_amount"), "trade_order 缺少 discount_amount");
        assertTrue(ddl.contains("user_coupon_id"), "trade_order 缺少 user_coupon_id");
        // pay_amount 的注释不能再写「恒等于商品总额」——那是改动前的事实，留着会误导后来人
        assertFalse(ddl.contains("恒等于商品总额'"),
                "pay_amount 的旧注释（恒等于商品总额）已经过时，必须改掉");
    }

    @Test
    @DisplayName("trade_order_item 新增 discount_amount 列（分摊明细的落库位置）")
    void tradeOrderItemHasDiscountColumn() {
        assertTrue(tableBlock("trade_order_item").contains("discount_amount"),
                "trade_order_item 缺少 discount_amount：没有它就没法证明各行分摊之和等于订单优惠");
    }

    @Test
    @DisplayName("映射层对齐：CouponTemplate / UserCoupon 的每个字段在 DDL 里都有同名列")
    void entitiesMatchDdlColumns() {
        assertEntityColumnsMatchDdl(CouponTemplate.class, tableBlock("coupon_template"));
        assertEntityColumnsMatchDdl(UserCoupon.class, tableBlock("user_coupon"));
        // 订单侧新增的两个字段同样要求列存在
        assertEntityColumnsMatchDdl(TradeOrder.class, tableBlock("trade_order"));
        assertEntityColumnsMatchDdl(TradeOrderItem.class, tableBlock("trade_order_item"));
    }

    private static void assertEntityColumnsMatchDdl(Class<?> entity, String ddl) {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfo info = TableInfoHelper.initTableInfo(assistant, entity);
        assertNotNull(info, "无法解析实体 " + entity.getSimpleName());
        List<String> missing = new ArrayList<>();
        info.getFieldList().forEach(field -> {
            String column = field.getColumn().toLowerCase(Locale.ROOT);
            if (!ddl.contains(column)) {
                missing.add(column);
            }
        });
        assertTrue(missing.isEmpty(),
                entity.getSimpleName() + " 的字段在 schema.sql 里没有对应列：" + missing);
    }

    /** 截出某张表的建表语句块（从 CREATE TABLE 到该语句的结尾分号） */
    private static String tableBlock(String table) {
        int start = schema.indexOf("CREATE TABLE IF NOT EXISTS " + table);
        assertTrue(start >= 0, "schema.sql 里找不到表 " + table);
        int end = schema.indexOf(';', start);
        return schema.substring(start, end < 0 ? schema.length() : end);
    }
}
