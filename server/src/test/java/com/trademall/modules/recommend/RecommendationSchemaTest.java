package com.trademall.modules.recommend;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.modules.recommend.entity.UserRecommendation;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code user_recommendation} 与 schema.sql 的对齐检查（与 CouponSchemaTest /
 * LogisticsFavoriteSchemaTest 同一套做法）。
 *
 * <p>本机没有 MySQL，所以「新表能建起来、两个索引没被删、增量 ALTER 都给了」用两层钉住：
 * 结构层读 schema.sql，映射层用 {@link TableInfoHelper} 解析实体。
 *
 * <p>额外钉住的几条都是<b>容易被后来人「优化」掉的约束</b>：
 * {@code uk_user_product}（同一用户同一商品只留一条）、
 * {@code idx_user_score (user_id, score DESC)}（在线查询必须走索引，且方向与 ORDER BY 一致）、
 * {@code score INT}（不让浮点混进来）、以及 {@code user_id = 0} 这个热销榜保留值的说明。
 */
class RecommendationSchemaTest {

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
    @DisplayName("schema.sql 里有 user_recommendation 建表语句")
    void schemaCreatesRecommendationTable() {
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS user_recommendation"),
                "缺少 user_recommendation 建表语句");
    }

    @Test
    @DisplayName("六个字段齐全，score 是 INT（不是浮点）")
    void tableHasAllColumnsWithIntegerScore() {
        String ddl = tableBlock("user_recommendation");
        for (String column : List.of("user_id", "product_id", "score", "reason", "generated_at")) {
            assertTrue(ddl.contains(column), "user_recommendation 缺少列 " + column);
        }
        assertTrue(ddl.contains("score        INT") || ddl.contains("score INT"),
                "score 必须是 INT（分数 ×1000 的整数）：" + ddl);
        for (String floating : List.of("DOUBLE", "FLOAT", "DECIMAL")) {
            assertFalse(ddl.toUpperCase(Locale.ROOT).contains(floating),
                    "推荐分不许用浮点列（AGENTS.md 第 4 条同一口径）：" + floating);
        }
        // reason 的每一个枚举值都必须真的塞得进去。这里断言的是「最长的那一个」而不是「够用就行」：
        // favorited_same_category 是 23 个字符，用 VARCHAR(20) 会在严格模式下直接插入失败、
        // 在非严格模式下被静默截断成 'favorited_same_cate' —— 一个再也认不出来的值
        for (String reason : List.of(UserRecommendation.REASON_BOUGHT, UserRecommendation.REASON_FAVORITED,
                UserRecommendation.REASON_BROWSED, UserRecommendation.REASON_HOT)) {
            assertTrue(ddl.matches("(?s).*reason\\s+VARCHAR\\((\\d+)\\).*"), "reason 列必须声明长度：" + ddl);
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("reason\\s+VARCHAR\\((\\d+)\\)").matcher(ddl);
            assertTrue(matcher.find(), "取不到 reason 列的长度：" + ddl);
            int length = Integer.parseInt(matcher.group(1));
            assertTrue(reason.length() <= length,
                    "枚举值 " + reason + "（" + reason.length() + " 字符）比列宽 " + length + " 还长，写进去会被截断");
        }
    }

    @Test
    @DisplayName("uk_user_product：同一用户同一商品只留一条")
    void keepsUniqueUserProductIndex() {
        String ddl = tableBlock("user_recommendation");
        assertTrue(ddl.contains("UNIQUE KEY uk_user_product (user_id, product_id)"),
                "uk_user_product 不能被删掉或改成普通索引：" + ddl);
    }

    @Test
    @DisplayName("idx_user_score (user_id, score DESC)：在线查询走它，方向必须与 ORDER BY 一致")
    void keepsUserScoreIndexInDescendingOrder() {
        String ddl = tableBlock("user_recommendation");
        assertTrue(ddl.contains("KEY idx_user_score (user_id, score DESC)"),
                "在线查询是 WHERE user_id=? ORDER BY score DESC，索引必须是这个形状：" + ddl);
        // 反过来建（ASC）等于每次查询都要 filesort
        assertFalse(ddl.contains("idx_user_score (user_id, score ASC)"), ddl);
        assertFalse(ddl.contains("idx_user_score (score, user_id)"), ddl);
    }

    @Test
    @DisplayName("migrations.sql 的增量迁移块：老库靠末尾的 CREATE TABLE 建出新表，注释说明了 user_id=0 的含义")
    void schemaHasIncrementalMigrationWithHotUserNote() {
        assertTrue(migrations.contains("-- ============ 增量迁移"),
                "必须同时给出现有库用的增量语句，否则老库跑起来就缺表");
        String tail = migrations.substring(migrations.indexOf("-- ============ 增量迁移"));
        assertTrue(tail.contains("CREATE TABLE IF NOT EXISTS user_recommendation"),
                "增量块缺少 user_recommendation 建表");
        assertTrue(tail.contains("user_id = 0"),
                "增量块必须写明 user_id=0 是热销榜保留值：不写的话没人知道那一行是干嘛的");
    }

    @Test
    @DisplayName("回归：schema.sql 只做新库初始化，不含 ALTER TABLE，且直接建好 user_recommendation")
    void schemaIsPureInitializationWithoutAlter() {
        assertFalse(schema.contains("ALTER TABLE"),
                "schema.sql 是首次初始化脚本：混入 ALTER TABLE 会让新库重复加列（1060），docker entrypoint 中断、data.sql 不执行");
        assertTrue(schema.contains("CREATE TABLE IF NOT EXISTS user_recommendation"),
                "新库必须由 schema.sql 直接建出全部 22 张表，包括 user_recommendation");
    }

    @Test
    @DisplayName("映射层对齐：UserRecommendation 的每个字段在 DDL 里都有同名列")
    void entityMatchesDdlColumns() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfo info = TableInfoHelper.initTableInfo(assistant, UserRecommendation.class);
        assertNotNull(info, "无法解析实体 UserRecommendation");
        List<String> missing = new ArrayList<>();
        info.getFieldList().forEach(field -> {
            String column = field.getColumn().toLowerCase(Locale.ROOT);
            if (!tableBlock("user_recommendation").contains(column)) {
                missing.add(column);
            }
        });
        assertTrue(missing.isEmpty(), "UserRecommendation 的字段在 schema.sql 里没有对应列：" + missing);
    }

    @Test
    @DisplayName("实体上没有 deleted：推荐结果是可重算的派生数据，覆盖写靠物理删除")
    void entityHasNoLogicDelete() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfo info = TableInfoHelper.initTableInfo(assistant, UserRecommendation.class);
        assertNotNull(info);
        assertFalse(info.getFieldList().stream()
                        .anyMatch(f -> "deleted".equalsIgnoreCase(f.getColumn())),
                "user_recommendation 刻意没有逻辑删除列：见 UserRecommendation 的类注释");
        assertFalse(tableBlock("user_recommendation").contains("deleted"),
                "DDL 里也不该有 deleted");
    }

    @Test
    @DisplayName("热销榜保留值就是 0：DDL 注释与实体常量必须是同一个数")
    void hotUserIsZero() {
        assertEquals(0L, UserRecommendation.HOT_USER_ID, "热销榜靠 user_id=0 承载");
        assertTrue(tableBlock("user_recommendation").contains("user_id      BIGINT"),
                "user_id 是 BIGINT：热销榜的 0 与真人的自增 ID 共用一个列");
    }

    /**
     * 截出某张表的建表语句块。表名后面必须紧跟空白，否则 {@code user_recommendation}
     * 这类前缀相同的表名会互相误命中（与 LogisticsFavoriteSchemaTest 同一个坑）。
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
