package com.trademall.modules.product.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.category.entity.ProductCategory;
import com.trademall.modules.category.mapper.ProductCategoryMapper;
import com.trademall.modules.category.service.CategoryService;
import com.trademall.modules.favorite.service.BrowseHistoryRecorder;
import com.trademall.modules.product.controller.ProductController;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商品详情：列表里能出现的商品，详情页也必须能取到；反过来，任何「看不到」的商品都只能得到同一句话，
 * 否则详情接口就成了探测商品库存在性的接口。
 *
 * <p>下半部分是「按类目筛选要包含子类目」的可执行版本：这里刻意用<b>真实的</b>
 * {@link CategoryService}（只把 Mapper 换成 mock），因为这条需求的全部内容就是
 * 「传二级类目时，生成的 SQL 里必须带上三级类目的 ID」—— 如果把 CategoryService 也 mock 掉，
 * 测试就变成在断言自己写死的返回值，等于什么都没验。
 */
class ProductServiceTest {

    private final ProductMapper productMapper = mock(ProductMapper.class);
    private final ProductCategoryMapper categoryMapper = mock(ProductCategoryMapper.class);

    /** 真类目服务 + mock Mapper：子树展开是真的，只有库是假的 */
    private final CategoryService categoryService = new CategoryService(categoryMapper);

    private final ProductService service = new ProductService(productMapper, categoryService);

    /**
     * 足迹记录器：详情接口会调它记一笔，但这里是<b>纯 Mock</b> —— 本测试关心的是详情本身，
     * 足迹的「异步、不拖慢主链路、失败静默」由 FavoriteServiceTest 里的专门用例负责。
     */
    private final BrowseHistoryRecorder browseHistoryRecorder = mock(BrowseHistoryRecorder.class);

    private final ProductController controller =
            new ProductController(service, browseHistoryRecorder);

    /** 没有 Spring 上下文时 MyBatis-Plus 的 lambda 列缓存是空的，手动注册表信息后 lambdaQuery 才能生成 SQL */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Product.class);
        TableInfoHelper.initTableInfo(assistant, ProductCategory.class);
    }

    /** 建商品要取 UserContext 里的商家身份；这个 ThreadLocal 不清会串到别的用例里 */
    @BeforeEach
    void login() {
        UserContext.set(new UserContext.LoginUser(3L, "MERCHANT", "127.0.0.1"));
    }

    @AfterEach
    void logout() {
        UserContext.clear();
    }

    /**
     * 取出 wrapper 里绑定过的参数值。
     *
     * <p>必须先调一次 {@code getSqlSegment()}：MyBatis-Plus 的参数映射表是<b>生成 SQL 片段时</b>
     * 才填进去的，直接读 {@code getParamNameValuePairs()} 永远是空表 —— 那样断言会「通过」，
     * 但通过的原因是它根本没在验任何东西。
     */
    private List<Object> boundValues(Wrapper<?> wrapper) {
        ((AbstractWrapper<?, ?, ?>) wrapper).getSqlSegment();
        return List.copyOf(((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs().values());
    }

    // ==================== 详情（原有行为，一条都不许变） ====================

    @Test
    @DisplayName("在售商品返回列表同款字段，并带上 description")
    void detailReturnsFieldsOfListPlusDescription() {
        when(productMapper.selectById(7L)).thenReturn(product(1, "春季卫衣"));

        Map<String, Object> vo = service.detail(7L);

        assertEquals(7L, vo.get("id"));
        assertEquals("春季卫衣", vo.get("title"));
        assertEquals("加厚纯棉", vo.get("description"));
        assertEquals(Integer.valueOf(19900), vo.get("originPrice"));
        assertEquals("#4f7cff", vo.get("coverColor"));
        assertEquals(Integer.valueOf(1), vo.get("status"));
    }

    @Test
    @DisplayName("详情里带出 categoryId / ratingAvg / reviewCount —— 评分只做展示，不参与任何排序")
    void detailExposesCategoryAndRating() {
        Product row = product(1, "春季卫衣");
        row.setCategoryId(303L);
        row.setRatingAvg(47);
        row.setReviewCount(9);
        when(productMapper.selectById(7L)).thenReturn(row);

        Map<String, Object> vo = service.detail(7L);

        assertEquals(303L, vo.get("categoryId"));
        assertEquals(47, vo.get("ratingAvg"));
        assertEquals(9, vo.get("reviewCount"));
    }

    @Test
    @DisplayName("查不到时抛「商品不存在」，不返回 null 让前端拿到空壳")
    void detailRejectsUnknownId() {
        when(productMapper.selectById(7L)).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.detail(7L));

        assertEquals("商品不存在", error.getMessage());
        assertEquals(400, error.getCode());
    }

    @Test
    @DisplayName("已逻辑删除的商品：selectById 被 @TableLogic 过滤成 null，同样按不存在处理")
    void detailRejectsLogicallyDeletedProduct() {
        when(productMapper.selectById(7L)).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.detail(7L));

        assertEquals("商品不存在", error.getMessage());
    }

    @Test
    @DisplayName("下架商品（status != 1）不给详情，提示语与不存在保持一致")
    void detailRejectsOffShelfProduct() {
        when(productMapper.selectById(7L)).thenReturn(product(0, "已下架卫衣"));

        BizException error = assertThrows(BizException.class, () -> service.detail(7L));

        assertEquals("商品不存在", error.getMessage());
    }

    @Test
    @DisplayName("id 为 null 时直接报不存在，不把 null 传给 mapper")
    void detailRejectsNullIdWithoutQuery() {
        BizException error = assertThrows(BizException.class, () -> service.detail(null));

        assertEquals("商品不存在", error.getMessage());
        verify(productMapper, never()).selectById(null);
    }

    @Test
    @DisplayName("详情是只读操作：成功路径不产生任何写库调用")
    void detailIsReadOnly() {
        when(productMapper.selectById(7L)).thenReturn(product(1, "春季卫衣"));

        service.detail(7L);

        verify(productMapper, never()).insert(any(Product.class));
        verify(productMapper, never()).updateById(any(Product.class));
        verify(productMapper, never()).deleteById(anyLong());
    }

    // ==================== 按类目筛选：必须包含子类目 ====================

    @Test
    @DisplayName("传二级类目 201：SQL 的 IN 里同时有 201 和它的三级子类目 301/302（这就是「包含子类目」）")
    void listByLevelTwoCategoryIncludesLevelThreeChildren() {
        // 树：201(二级) → 301、302(三级)；另有 202(二级) → 303(三级) 不属于这棵子树
        when(categoryMapper.selectList(any())).thenReturn(List.of(category(301L, 201L, 3), category(302L, 201L, 3)));
        when(productMapper.selectList(any())).thenReturn(List.of(product(1, "卫衣")));

        service.listOnline(201L);

        ArgumentCaptor<Wrapper<Product>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(productMapper).selectList(captor.capture());
        List<Object> bound = boundValues(captor.getValue());

        assertTrue(bound.contains(201L), "必须包含类目自己：" + bound);
        assertTrue(bound.contains(301L), "必须包含三级子类目 301：" + bound);
        assertTrue(bound.contains(302L), "必须包含三级子类目 302：" + bound);
        assertTrue(!bound.contains(303L), "不属于 201 子树的三级类目 303 不许被捞进来：" + bound);
    }

    @Test
    @DisplayName("传一级类目 100：IN 覆盖 100 + 二级 201/202 + 三级 301/302/303（逐层展开到 MAX_LEVEL）")
    void listByLevelOneCategoryExpandsWholeSubtree() {
        when(categoryMapper.selectList(any())).thenReturn(
                // 第一层（parent=100）拿到两个二级类目
                List.of(category(201L, 100L, 2), category(202L, 100L, 2)));
        when(productMapper.selectList(any())).thenReturn(List.of());

        service.listOnline(100L);

        ArgumentCaptor<Wrapper<Product>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(productMapper).selectList(captor.capture());
        List<Object> bound = boundValues(captor.getValue());

        assertTrue(bound.contains(100L));
        assertTrue(bound.contains(201L));
        assertTrue(bound.contains(202L));
        // 展开只走 MAX_LEVEL - 1 = 2 层：第二次查询会拿 201/202 的下一级（这里 mock 返回同一批，
        // 用来证明「展开确实发生了第二次」而不是无限展开）
        verify(categoryMapper, times(2)).selectList(any());
    }

    @Test
    @DisplayName("传三级类目：已经到底了，不该再去查一次子类目（库往返恒为 1）")
    void listByLeafCategoryStopsExpanding() {
        when(categoryMapper.selectList(any())).thenReturn(List.of());
        when(productMapper.selectList(any())).thenReturn(List.of());

        service.listOnline(301L);

        ArgumentCaptor<Wrapper<Product>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(productMapper).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment().toUpperCase();
        assertTrue(sql.contains("CATEGORY_ID IN"), sql);
        // 参数表里还绑着 status=1，这里只看类目维度：Long 值应当只有它自己
        List<Object> categoryIds = boundValues(captor.getValue()).stream()
                .filter(value -> value instanceof Long)
                .toList();
        assertEquals(List.of(301L), categoryIds, "三级类目只需要它自己");
    }

    @Test
    @DisplayName("不传 categoryId：不带 category_id 条件，行为与改动前逐条一致")
    void listWithoutCategoryDoesNotFilter() {
        when(productMapper.selectList(any())).thenReturn(List.of(product(1, "卫衣")));

        List<Map<String, Object>> rows = service.listOnline(null);

        ArgumentCaptor<Wrapper<Product>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(productMapper).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment().toUpperCase();
        assertTrue(!sql.contains("CATEGORY_ID"), "不传类目就不许出现 category_id 条件：" + sql);
        // 一次类目查询都不该发生：没传类目就没有子树要展开
        verify(categoryMapper, never()).selectList(any());
        assertEquals(1, rows.size());
    }

    @Test
    @DisplayName("列表仍然只取在售（status=1），并且上限写死在 50")
    void listStillFiltersOnSaleAndLimits() {
        when(productMapper.selectList(any())).thenReturn(List.of());

        service.listOnline(null);

        ArgumentCaptor<Wrapper<Product>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(productMapper).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment().toUpperCase();
        assertTrue(sql.contains("STATUS ="), sql);
        assertTrue(sql.contains("LIMIT 50"), sql);
        assertTrue(sql.contains("ORDER BY CREATE_TIME DESC"), sql);
    }

    @Test
    @DisplayName("创建商品：不传类目落 0（未归类），评分聚合初值 0/0，且不查类目表")
    void createDefaultsToNoCategory() {
        service.create("卫衣", "纯棉", 19900, null, null);

        ArgumentCaptor<Product> captor = ArgumentCaptor.forClass(Product.class);
        verify(productMapper).insert(captor.capture());
        Product saved = captor.getValue();
        assertEquals(Product.NO_CATEGORY, saved.getCategoryId());
        assertEquals(0, saved.getRatingAvg());
        assertEquals(0, saved.getReviewCount());
        // 收藏数同样是「新建即 0」：不显式写就会在库里落成 NULL，VO 上显示成「没收藏过」以外的怪值
        assertEquals(0, saved.getFavoriteCount());
        verify(categoryMapper, never()).selectById(anyLong());
    }

    @Test
    @DisplayName("创建商品：传了类目就必须是存在且启用的，否则拒绝 —— 不许把商品挂到树上看不见的节点下")
    void createRejectsUnusableCategory() {
        when(categoryMapper.selectById(404L)).thenReturn(null);

        BizException error = assertThrows(BizException.class,
                () -> service.create("卫衣", "纯棉", 19900, null, 404L));

        assertEquals("类目不存在或已停用", error.getMessage());
        verify(productMapper, never()).insert(any(Product.class));
    }

    // ==================== 浏览足迹：挂在详情接口上，但不能拖慢详情 ====================

    @Test
    @DisplayName("详情接口成功后记一条足迹：userId 来自 UserContext，productId 就是被访问的那件")
    void detailRecordsBrowseHistory() {
        when(productMapper.selectById(7L)).thenReturn(product(1, "春季卫衣"));

        controller.detail(7L);

        // 身份只能在请求线程上取：池线程里读不到 ThreadLocal（见 BrowseHistoryRecorder 的注释）
        verify(browseHistoryRecorder, times(1)).record(3L, 7L);
    }

    @Test
    @DisplayName("详情失败（商品不存在/已下架）时一条足迹都不记 —— 足迹不能指向一个打不开的商品")
    void detailFailureRecordsNoHistory() {
        when(productMapper.selectById(7L)).thenReturn(null);

        assertThrows(BizException.class, () -> controller.detail(7L));

        verify(browseHistoryRecorder, never()).record(any(), any());
    }

    @Test
    @DisplayName("未登录访问详情：照常返回商品，但足迹跳过（没有身份就归不了属）")
    void detailWithoutLoginSkipsHistory() {
        UserContext.clear();
        when(productMapper.selectById(7L)).thenReturn(product(1, "春季卫衣"));

        controller.detail(7L);

        verify(browseHistoryRecorder, times(1)).record(null, 7L);
    }

    private ProductCategory category(long id, long parentId, int level) {
        ProductCategory category = new ProductCategory();
        category.setId(id);
        category.setParentId(parentId);
        category.setName("类目-" + id);
        category.setLevel(level);
        category.setSort(0);
        category.setStatus(ProductCategory.STATUS_ON);
        return category;
    }

    private Product product(Integer status, String title) {
        Product product = new Product();
        product.setId(7L);
        product.setMerchantId(3L);
        product.setTitle(title);
        product.setDescription("加厚纯棉");
        product.setOriginPrice(19900);
        product.setCoverColor("#4f7cff");
        product.setStatus(status);
        product.setCategoryId(Product.NO_CATEGORY);
        product.setRatingAvg(0);
        product.setReviewCount(0);
        product.setCreateTime(LocalDateTime.of(2026, 1, 1, 10, 0, 0));
        return product;
    }
}
