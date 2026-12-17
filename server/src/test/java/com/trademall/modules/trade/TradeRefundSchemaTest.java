package com.trademall.modules.trade;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.modules.trade.entity.RefundItem;
import com.trademall.modules.trade.entity.RefundOrder;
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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * schema.sql 与「部分退款 + 运费」实体的对齐检查（与 CouponSchemaTest 同一套做法、同一个理由）。
 *
 * <p>本机没有 MySQL，所以「新表能建起来、新列都在」用两层钉住：
 * <ol>
 *   <li><b>结构层</b>：把 schema.sql 读出来，确认两张新表、四个新列、
 *       以及末尾的增量 ALTER 块都真的写进去了，且关键约束（唯一索引、条件 UPDATE 依赖的列）没被删；</li>
 *   <li><b>映射层</b>：用 {@link TableInfoHelper} 解析实体，确认每个 Java 字段在 DDL 里都有同名列 ——
 *       这条能挡住"加了字段忘了加列"，那类错误只在真连库插入时才会炸。</li>
 * </ol>
 */
class TradeRefundSchemaTest {

    private static final Path SCHEMA = Path.of("src/main/resources/db/schema.sql");
    private static final Path MIGRATIONS = Path.of("src/main/resources/db/migrations.sql");

    private static String schema;

    private static String migrations;

    @BeforeAll
    static void loadSchema() throws IOException {
        assertTrue(Files.exists(SCHEMA), "schema.sql 必须存在于 " + SCHEMA.toAbsolutePath());
        schema = Files.readString(SCHEMA, StandardCharsets.UTF_8);
        assertTrue(Files.exists(MIGRATIONS), "migrations.sql 必须存在于 " + MIGRATIONS.toAbsolutePath());
        migrations = Files.readString(MIGRATIONS, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("schema.sql 里有 refund_order 与 refund_item 两张表（任务 A 的两张新表）")
    void schemaCreatesRefundTables() {
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS refund_order"), "缺少 refund_order 建表语句");
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS refund_item"), "缺少 refund_item 建表语句");
    }

    @Test
    @DisplayName("refund_order：refund_no 唯一、order_no 不唯一（部分退款天然一单多张）")
    void refundOrderAllowsMultiplePerOrder() {
        String ddl = tableBlock("refund_order");
        assertTrue(ddl.contains("UNIQUE KEY uk_refund_no (refund_no)"), "退款单号必须唯一：" + ddl);
        assertTrue(!ddl.contains("UNIQUE KEY uk_order_no (order_no)"),
                "部分退款一单可有多张，order_no 上不能有唯一索引 —— 那是整单退（after_sale）的不变量：" + ddl);
        for (String column : List.of("order_no", "amount", "goods_amount", "freight_amount", "status", "reason")) {
            assertTrue(ddl.contains(column), "refund_order 缺少列 " + column);
        }
    }

    @Test
    @DisplayName("refund_item：记「退的哪一行、几件、多少钱」三件事，一件都不能少")
    void refundItemRecordsWhatWasRefunded() {
        String ddl = tableBlock("refund_item");
        for (String column : List.of("refund_no", "order_item_id", "quantity", "amount", "sku_id")) {
            assertTrue(ddl.contains(column), "refund_item 缺少列 " + column);
        }
    }

    @Test
    @DisplayName("trade_order 新增 freight_amount 与 refunded_amount（运费与已退金额各记一列）")
    void tradeOrderHasFreightAndRefundedColumns() {
        String ddl = tableBlock("trade_order");
        assertTrue(ddl.contains("freight_amount"), "trade_order 缺少 freight_amount");
        assertTrue(ddl.contains("refunded_amount"), "trade_order 缺少 refunded_amount");
        // pay_amount 的公式必须把运费写进去，否则读注释的人会以为运费不计入实付
        assertTrue(ddl.contains("freight_amount（券只抵商品，运费不参与券但计入实付）"),
                "pay_amount 的注释必须写清含运费：" + ddl);
    }

    @Test
    @DisplayName("trade_order_item 新增 refunded_quantity 与 refunded_amount —— 可退余量的并发闸门靠这两列")
    void tradeOrderItemHasRefundColumns() {
        String ddl = tableBlock("trade_order_item");
        assertTrue(ddl.contains("refunded_quantity"), "缺少 refunded_quantity：条件 UPDATE 没有它就没法锁住可退余量");
        assertTrue(ddl.contains("refunded_amount"), "缺少 refunded_amount：行级退款金额无处累加");
    }

    @Test
    @DisplayName("migrations.sql 有增量迁移块：已有库靠 ALTER 补列，不能只改 CREATE TABLE")
    void schemaHasIncrementalMigrationBlock() {
        assertTrue(migrations.contains("-- ============ 增量迁移"),
                "必须同时给出现有库用的 ALTER 语句，否则老库跑起来就缺列");
        String tail = migrations.substring(migrations.indexOf("-- ============ 增量迁移"));
        assertTrue(tail.contains("ADD COLUMN freight_amount"), "增量块缺少 freight_amount");
        assertTrue(tail.contains("ADD COLUMN refunded_amount"), "增量块缺少 refunded_amount");
        assertTrue(tail.contains("ADD COLUMN refunded_quantity"), "增量块缺少 refunded_quantity");
        assertTrue(tail.contains("MODIFY COLUMN pay_amount"), "增量块必须同步 pay_amount 的注释口径");
    }

    @Test
    @DisplayName("映射层对齐：RefundOrder / RefundItem / TradeOrder / TradeOrderItem 的每个字段在 DDL 里都有同名列")
    void entitiesMatchDdlColumns() {
        assertEntityColumnsMatchDdl(RefundOrder.class, tableBlock("refund_order"));
        assertEntityColumnsMatchDdl(RefundItem.class, tableBlock("refund_item"));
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
        assertTrue(missing.isEmpty(), entity.getSimpleName() + " 的字段在 schema.sql 里没有对应列：" + missing);
    }

    /** 截出某张表的建表语句块（从 CREATE TABLE 到该语句的结尾分号） */
    private static String tableBlock(String table) {
        int start = schema.indexOf("CREATE TABLE IF NOT EXISTS " + table);
        assertTrue(start >= 0, "schema.sql 里找不到表 " + table);
        int end = schema.indexOf(';', start);
        return schema.substring(start, end < 0 ? schema.length() : end);
    }
}
