package com.trademall.modules.category;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.modules.category.entity.ProductCategory;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.review.entity.ProductReview;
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
 * schema.sql 与「商品类目 + 商品评价」实体的对齐检查（与 CouponSchemaTest / TradeRefundSchemaTest 同一套做法）。
 *
 * <p>本机没有 MySQL，所以「新表能建起来、新列都在、索引与唯一约束没被删」用两层钉住：
 * <ol>
 *   <li><b>结构层</b>：读 schema.sql，确认两张新表、product 的三个新列、
 *       以及末尾的增量 ALTER 块都真的写进去了；</li>
 *   <li><b>映射层</b>：用 {@link TableInfoHelper} 解析实体，确认每个 Java 字段在 DDL 里都有同名列 ——
 *       这条能挡住「加了字段忘了加列」，那类错误只在真连库插入时才会炸。</li>
 * </ol>
 */
class CategorySchemaTest {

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
    @DisplayName("schema.sql 里有 product_category 与 product_review 两张新表")
    void schemaCreatesNewTables() {
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS product_category"), "缺少 product_category 建表语句");
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS product_review"), "缺少 product_review 建表语句");
    }

    @Test
    @DisplayName("product_category：parent_id + level + sort + status 齐全，且有 idx_parent (parent_id)")
    void categoryTableHasRequiredColumnsAndIndex() {
        String ddl = tableBlock("product_category");
        for (String column : List.of("parent_id", "name", "level", "sort", "status",
                "create_time", "update_time")) {
            assertTrue(ddl.contains(column), "product_category 缺少列 " + column);
        }
        assertTrue(ddl.contains("KEY idx_parent (parent_id)"),
                "idx_parent 是「取子类目」的唯一索引，删了它每次展开子树都要全表扫：" + ddl);
    }

    @Test
    @DisplayName("product_category：parent_id 不是 NULL 而是 0（NULL 参与不了索引等值匹配，也做不了 DEFAULT）")
    void categoryParentIdIsZeroNotNull() {
        String ddl = tableBlock("product_category");
        assertTrue(ddl.contains("parent_id   BIGINT      NOT NULL DEFAULT 0"), ddl);
    }

    @Test
    @DisplayName("product 新增 category_id / rating_avg / review_count，并有 idx_category")
    void productHasCategoryAndRatingColumns() {
        String ddl = tableBlock("product");
        for (String column : List.of("category_id", "rating_avg", "review_count")) {
            assertTrue(ddl.contains(column), "product 缺少列 " + column);
        }
        assertTrue(ddl.contains("KEY idx_category (category_id)"),
                "按类目筛商品（含子类目就是 IN）走的就是这条索引：" + ddl);
        // 三列都必须是 NOT NULL DEFAULT 0：老库里的商品 ALTER 之后要落在「未归类 / 暂无评价」上
        assertTrue(ddl.contains("category_id  BIGINT       NOT NULL DEFAULT 0"), ddl);
        assertTrue(ddl.contains("rating_avg   INT          NOT NULL DEFAULT 0"), ddl);
        assertTrue(ddl.contains("review_count INT          NOT NULL DEFAULT 0"), ddl);
    }

    @Test
    @DisplayName("product_review：uk_order_item 唯一索引存在 —— 「同一订单行只能评一次」的数据库兜底")
    void reviewKeepsUniqueOrderItemIndex() {
        String ddl = tableBlock("product_review");
        assertTrue(ddl.contains("UNIQUE KEY uk_order_item (order_item_id)"),
                "uk_order_item 是评价幂等的唯一保障，不能被删掉或改成普通索引：" + ddl);
        for (String column : List.of("order_no", "order_item_id", "product_id", "user_id",
                "rating", "content", "images", "anonymous", "create_time")) {
            assertTrue(ddl.contains(column), "product_review 缺少列 " + column);
        }
    }

    @Test
    @DisplayName("product_review：idx_product 的列顺序必须是 (product_id, create_time) —— 与列表的 ORDER BY 对齐")
    void reviewListIndexMatchesOrderBy() {
        String ddl = tableBlock("product_review");
        assertTrue(ddl.contains("KEY idx_product (product_id, create_time)"),
                "评价列表按 商品 + 时间倒序 翻页，索引顺序必须一致：" + ddl);
        // 反过来建就等于每次翻页都要 filesort
        assertFalse(ddl.contains("KEY idx_product (create_time, product_id)"), ddl);
    }

    @Test
    @DisplayName("product_review 没有 deleted：评价是不可变证据，删一条聚合就得反向重算，本批不做")
    void reviewHasNoLogicDeleteColumn() {
        assertFalse(tableBlock("product_review").contains("deleted"),
                "评价表刻意没有逻辑删除列：见 ProductReview 的类注释");
    }

    @Test
    @DisplayName("migrations.sql 的增量迁移块：两张新表 + product 三列 + idx_category 都有对应的 ALTER/CREATE")
    void schemaHasIncrementalMigration() {
        assertTrue(migrations.contains("-- ============ 增量迁移"),
                "必须同时给出现有库用的 ALTER 语句，否则老库跑起来就缺列");
        String tail = migrations.substring(migrations.indexOf("-- ============ 增量迁移"));
        assertTrue(tail.contains("ADD COLUMN category_id"), "增量块缺少 category_id");
        assertTrue(tail.contains("ADD COLUMN rating_avg"), "增量块缺少 rating_avg");
        assertTrue(tail.contains("ADD COLUMN review_count"), "增量块缺少 review_count");
        assertTrue(tail.contains("ADD KEY idx_category (category_id)"), "增量块缺少 idx_category");
        assertTrue(tail.contains("CREATE TABLE IF NOT EXISTS product_review"), "增量块缺少 product_review 建表");
        assertTrue(tail.contains("CREATE TABLE IF NOT EXISTS product_category"), "增量块缺少 product_category 建表");
    }

    @Test
    @DisplayName("映射层对齐：ProductCategory / ProductReview / Product 的每个字段在 DDL 里都有同名列")
    void entitiesMatchDdlColumns() {
        assertEntityColumnsMatchDdl(ProductCategory.class, tableBlock("product_category"));
        assertEntityColumnsMatchDdl(ProductReview.class, tableBlock("product_review"));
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
     * 截出某张表的建表语句块（从 CREATE TABLE 到该语句的结尾分号）。
     *
     * <p>表名后面必须紧跟空白：只做 {@code indexOf} 时，{@code "product"} 会先命中
     * {@code product_category} 与 {@code product_sku} 的建表语句 —— 那样断言的其实是别人的 DDL，
     * 而且会因为「恰好在别人的表里找到了这一列」而假绿。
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
