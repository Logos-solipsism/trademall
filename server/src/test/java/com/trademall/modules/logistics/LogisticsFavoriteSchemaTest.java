package com.trademall.modules.logistics;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.modules.favorite.entity.UserBrowseHistory;
import com.trademall.modules.favorite.entity.UserFavorite;
import com.trademall.modules.logistics.entity.OrderLogisticsTrace;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.trade.entity.TradeOrder;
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
 * schema.sql 与「物流轨迹 + 收藏/足迹」实体的对齐检查（与 CouponSchemaTest / CategorySchemaTest 同一套做法）。
 *
 * <p>本机没有 MySQL，所以「新表能建起来、唯一索引没被删、增量 ALTER 都给了」用两层钉住：
 * <ol>
 *   <li><b>结构层</b>：读 schema.sql，确认三张新表、两条新列、末尾的增量块都在；</li>
 *   <li><b>映射层</b>：用 {@link TableInfoHelper} 解析实体，确认每个 Java 字段在 DDL 里都有同名列 ——
 *       这条能挡住「加了字段忘了加列」，那类错误只在真连库插入时才会炸。</li>
 * </ol>
 *
 * <p>这里额外钉了两条<b>容易被后来人「优化」掉的约束</b>：
 * {@code uk_user_product} 唯一索引（收藏幂等与足迹去重的唯一保障），
 * 以及 {@code favorite_count} 的 DEFAULT 0（老库 ALTER 之后不能是 NULL）。
 */
class LogisticsFavoriteSchemaTest {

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
    @DisplayName("schema.sql 里有 order_logistics_trace / user_favorite / user_browse_history 三张新表")
    void schemaCreatesThreeNewTables() {
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS order_logistics_trace"),
                "缺少 order_logistics_trace 建表语句");
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS user_favorite"),
                "缺少 user_favorite 建表语句");
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS user_browse_history"),
                "缺少 user_browse_history 建表语句");
    }

    @Test
    @DisplayName("order_logistics_trace：六个字段齐全，且有 idx_order_time (order_no, trace_time)")
    void traceTableHasColumnsAndIndex() {
        String ddl = tableBlock("order_logistics_trace");
        for (String column : List.of("order_no", "trace_time", "status_desc", "location", "create_time")) {
            assertTrue(ddl.contains(column), "order_logistics_trace 缺少列 " + column);
        }
        assertTrue(ddl.contains("KEY idx_order_time (order_no, trace_time)"),
                "轨迹恒为「按订单查、按时间正序」，索引顺序必须与 ORDER BY 一致：" + ddl);
        // 反过来建就等于每次查物流都要 filesort
        assertFalse(ddl.contains("KEY idx_order_time (trace_time, order_no)"), ddl);
    }

    @Test
    @DisplayName("order_logistics_trace 没有 deleted：轨迹是不可变事件流，写错了应该补一条更正而不是删")
    void traceTableHasNoLogicDelete() {
        assertFalse(tableBlock("order_logistics_trace").contains("deleted"),
                "物流轨迹刻意没有逻辑删除列：见 OrderLogisticsTrace 的类注释");
    }

    @Test
    @DisplayName("user_favorite / user_browse_history：uk_user_product 唯一索引是幂等与去重的唯一保障")
    void bothUserTablesKeepUniqueIndex() {
        for (String table : List.of("user_favorite", "user_browse_history")) {
            String ddl = tableBlock(table);
            assertTrue(ddl.contains("UNIQUE KEY uk_user_product (user_id, product_id)"),
                    table + " 的 uk_user_product 不能被删掉或改成普通索引：" + ddl);
            assertTrue(ddl.contains("KEY idx_user_time (user_id,"),
                    table + " 的列表按「用户 + 时间倒序」翻页，索引必须与 ORDER BY 对齐：" + ddl);
            for (String column : List.of("user_id", "product_id")) {
                assertTrue(ddl.contains(column), table + " 缺少列 " + column);
            }
        }
        // 时间列名不同、语义不同：收藏时间是「什么时候收的」，浏览时间是「最近一次看」
        assertTrue(tableBlock("user_favorite").contains("create_time"), "收藏表用 create_time");
        assertTrue(tableBlock("user_browse_history").contains("browse_time"), "足迹表用 browse_time");
    }

    @Test
    @DisplayName("trade_order 新增 express_company / tracking_no，且都是 NOT NULL DEFAULT ''（空串=自送/无需物流）")
    void tradeOrderHasExpressColumns() {
        String ddl = tableBlock("trade_order");
        assertTrue(ddl.contains("express_company VARCHAR(30)  NOT NULL DEFAULT ''")
                        || ddl.contains("express_company VARCHAR(30) NOT NULL DEFAULT ''"),
                "express_company 必须是 NOT NULL DEFAULT ''：" + ddl);
        assertTrue(ddl.contains("tracking_no    VARCHAR(50)  NOT NULL DEFAULT ''")
                        || ddl.contains("tracking_no VARCHAR(50) NOT NULL DEFAULT ''"),
                "tracking_no 必须是 NOT NULL DEFAULT ''：" + ddl);
    }

    @Test
    @DisplayName("product 新增 favorite_count INT NOT NULL DEFAULT 0（老库 ALTER 之后不能是 NULL）")
    void productHasFavoriteCount() {
        String ddl = tableBlock("product");
        assertTrue(ddl.contains("favorite_count"), "product 缺少 favorite_count");
        assertTrue(ddl.contains("favorite_count INT        NOT NULL DEFAULT 0")
                        || ddl.contains("favorite_count INT NOT NULL DEFAULT 0"),
                "favorite_count 必须是 NOT NULL DEFAULT 0：" + ddl);
    }

    @Test
    @DisplayName("migrations.sql 的增量迁移块：三张新表 + 三条新列都有对应的 ALTER/CREATE")
    void schemaHasIncrementalMigration() {
        assertTrue(migrations.contains("-- ============ 增量迁移"),
                "必须同时给出现有库用的 ALTER 语句，否则老库跑起来就缺列");
        String tail = migrations.substring(migrations.indexOf("-- ============ 增量迁移"));
        assertTrue(tail.contains("ADD COLUMN express_company"), "增量块缺少 express_company");
        assertTrue(tail.contains("ADD COLUMN tracking_no"), "增量块缺少 tracking_no");
        assertTrue(tail.contains("ADD COLUMN favorite_count"), "增量块缺少 favorite_count");
        assertTrue(tail.contains("CREATE TABLE IF NOT EXISTS order_logistics_trace"),
                "增量块缺少 order_logistics_trace 建表");
        assertTrue(tail.contains("CREATE TABLE IF NOT EXISTS user_favorite"), "增量块缺少 user_favorite 建表");
        assertTrue(tail.contains("CREATE TABLE IF NOT EXISTS user_browse_history"),
                "增量块缺少 user_browse_history 建表");
    }

    @Test
    @DisplayName("映射层对齐：OrderLogisticsTrace / UserFavorite / UserBrowseHistory / TradeOrder / Product 的每个字段都有同名列")
    void entitiesMatchDdlColumns() {
        assertEntityColumnsMatchDdl(OrderLogisticsTrace.class, tableBlock("order_logistics_trace"));
        assertEntityColumnsMatchDdl(UserFavorite.class, tableBlock("user_favorite"));
        assertEntityColumnsMatchDdl(UserBrowseHistory.class, tableBlock("user_browse_history"));
        assertEntityColumnsMatchDdl(TradeOrder.class, tableBlock("trade_order"));
        assertEntityColumnsMatchDdl(Product.class, tableBlock("product"));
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

    /**
     * 截出某张表的建表语句块。表名后面必须紧跟空白：只做 indexOf 时
     * {@code "user_favorite"} 不会误命中，但 {@code "product"} 会先命中 {@code product_category} ——
     * 那样断言的其实是别人的 DDL，还会因为「恰好在别人的表里找到了这一列」而假绿。
     */
    private static String tableBlock(String table) {
        String marker = "CREATE TABLE IF NOT EXISTS " + table;
        int start = -1;
        int from = 0;
        while (true) {
            int candidate = schema.indexOf(marker, from);
            if (candidate < 0) {
                break;
            }
            int after = candidate + marker.length();
            if (after < schema.length() && Character.isWhitespace(schema.charAt(after))) {
                start = candidate;
                break;
            }
            from = candidate + 1;
        }
        assertTrue(start >= 0, "schema.sql 里找不到表 " + table);
        int end = schema.indexOf(';', start);
        return schema.substring(start, end < 0 ? schema.length() : end);
    }
}
