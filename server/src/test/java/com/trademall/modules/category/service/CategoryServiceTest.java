package com.trademall.modules.category.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.exception.BizException;
import com.trademall.modules.category.entity.ProductCategory;
import com.trademall.modules.category.mapper.ProductCategoryMapper;
import com.trademall.modules.category.vo.CategoryNode;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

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
 * 三级类目树：组装、排序、停用过滤、层级校验、子树展开。
 *
 * <p>这一组断言的共同目标是「树的形状必须由数据决定，而不是由查询顺序决定」：
 * 组树全在内存里做，所以每条形状规则都能在纯单测里验，不需要真库。
 */
class CategoryServiceTest {

    private final ProductCategoryMapper mapper = mock(ProductCategoryMapper.class);

    private final CategoryService service = new CategoryService(mapper);

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, ProductCategory.class);
    }

    @Test
    @DisplayName("三级树：一次查库组出 1 → 2 → 3 三层，children 恒非 null（叶子是空列表）")
    void treeAssemblesThreeLevelsInOneQuery() {
        when(mapper.selectList(any())).thenReturn(List.of(
                category(100L, 0L, 1, "服饰", 0),
                category(201L, 100L, 2, "上装", 0),
                category(301L, 201L, 3, "卫衣", 0),
                category(302L, 201L, 3, "衬衫", 1)));

        List<CategoryNode> tree = service.tree();

        // 库往返恒为 1：组树不许逐层回查
        verify(mapper, times(1)).selectList(any());
        assertEquals(1, tree.size());
        CategoryNode root = tree.get(0);
        assertEquals(100L, root.id());
        assertEquals(1, root.children().size());
        CategoryNode level2 = root.children().get(0);
        assertEquals(201L, level2.id());
        // sort 升序：302 的 sort=1 排在 301 之后（301 是 0）
        assertEquals(List.of(301L, 302L), level2.children().stream().map(CategoryNode::id).toList());
        // 叶子节点的 children 是空列表而不是 null：前端只需要判「空」一种情况
        assertTrue(level2.children().get(0).children() != null);
        assertTrue(level2.children().get(0).children().isEmpty());
    }

    @Test
    @DisplayName("同级排序：sort 升序，sort 相同按 id 升序 —— 两次请求的顺序必须一致")
    void siblingsSortedBySortThenId() {
        when(mapper.selectList(any())).thenReturn(List.of(
                category(3L, 0L, 1, "C", 5),
                category(2L, 0L, 1, "B", 1),
                category(1L, 0L, 1, "A", 1)));

        List<CategoryNode> tree = service.tree();

        // sort=1 的 A(id=1)、B(id=2) 排在 sort=5 的 C 之前；A/B 同 sort，按 id 升序
        assertEquals(List.of("A", "B", "C"), tree.stream().map(CategoryNode::name).toList());
    }

    @Test
    @DisplayName("停用节点的子节点即使自己是启用的，也不会出现在树上（不许出现挂在空气里的孤儿）")
    void childrenOfDisabledParentAreNotOnTree() {
        // 查询侧已经把停用的 100 过滤掉了，但 201 仍然是启用的 —— 它挂在一个看不见的父节点下
        when(mapper.selectList(any())).thenReturn(List.of(category(201L, 100L, 2, "上装", 0)));

        List<CategoryNode> tree = service.tree();

        assertTrue(tree.isEmpty(), "从根不可达的节点不许出现在树上：" + tree);
    }

    @Test
    @DisplayName("树查询带 status=1：买家侧导航不出现停用类目")
    void treeQueriesOnlyEnabled() {
        when(mapper.selectList(any())).thenReturn(List.of());

        service.tree();

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<ProductCategory>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(captor.capture());
        String sql = ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) captor.getValue())
                .getSqlSegment().toUpperCase();
        assertTrue(sql.contains("STATUS ="), sql);
    }

    @Test
    @DisplayName("子树展开：一级 → 自己 + 二级 + 三级，且不会多查一层（最多 MAX_LEVEL - 1 次）")
    void subtreeExpandsToLeaf() {
        when(mapper.selectList(any()))
                .thenReturn(List.of(category(201L, 100L, 2, "上装", 0), category(202L, 100L, 2, "下装", 0)))
                .thenReturn(List.of(category(301L, 201L, 3, "卫衣", 0)));

        assertEquals(List.of(100L, 201L, 202L, 301L), service.subtreeIds(100L));
        // 2 = MAX_LEVEL - 1：展开两次就到顶，第三次不会再发
        verify(mapper, times(2)).selectList(any());
    }

    @Test
    @DisplayName("子树展开：三级类目不再向下查，直接返回自己")
    void subtreeOfLeafIsJustItself() {
        when(mapper.selectList(any())).thenReturn(List.of());

        assertEquals(List.of(301L), service.subtreeIds(301L));
        verify(mapper, times(1)).selectList(any());
    }

    @Test
    @DisplayName("子树展开：空 ID / 0 / 负数返回空列表，绝不拼出 IN () 这种语法错误")
    void subtreeRejectsEmptyId() {
        assertTrue(service.subtreeIds(null).isEmpty());
        assertTrue(service.subtreeIds(0L).isEmpty());
        assertTrue(service.subtreeIds(-1L).isEmpty());
        verify(mapper, never()).selectList(any());
    }

    @Test
    @DisplayName("新增一级类目：level 由父推得（parent=0 → 1），不查父类目")
    void createRootCategory() {
        service.create(null, " 服饰 ", 3);

        ArgumentCaptor<ProductCategory> captor = ArgumentCaptor.forClass(ProductCategory.class);
        verify(mapper).insert(captor.capture());
        ProductCategory saved = captor.getValue();
        assertEquals(ProductCategory.ROOT_PARENT_ID, saved.getParentId());
        assertEquals(1, saved.getLevel());
        assertEquals("服饰", saved.getName(), "名字要 trim");
        assertEquals(3, saved.getSort());
        assertEquals(ProductCategory.STATUS_ON, saved.getStatus());
        verify(mapper, never()).selectById(anyLong());
    }

    @Test
    @DisplayName("新增子类目：level = 父 level + 1")
    void createChildInheritsLevelPlusOne() {
        when(mapper.selectById(201L)).thenReturn(category(201L, 100L, 2, "上装", 0));

        service.create(201L, "卫衣", null);

        ArgumentCaptor<ProductCategory> captor = ArgumentCaptor.forClass(ProductCategory.class);
        verify(mapper).insert(captor.capture());
        assertEquals(3, captor.getValue().getLevel());
        assertEquals(201L, captor.getValue().getParentId());
    }

    @Test
    @DisplayName("非法 parent：不存在 / 已停用 / 已经是三级 —— 三种都拒绝，不许写出第四层或孤儿")
    void createRejectsIllegalParent() {
        when(mapper.selectById(404L)).thenReturn(null);
        BizException missing = assertThrows(BizException.class, () -> service.create(404L, "X", 0));
        assertEquals("父类目不存在或已停用", missing.getMessage());

        ProductCategory disabled = category(201L, 100L, 2, "上装", 0);
        disabled.setStatus(ProductCategory.STATUS_OFF);
        when(mapper.selectById(201L)).thenReturn(disabled);
        BizException off = assertThrows(BizException.class, () -> service.create(201L, "X", 0));
        assertEquals("父类目不存在或已停用", off.getMessage());

        when(mapper.selectById(301L)).thenReturn(category(301L, 201L, 3, "卫衣", 0));
        BizException tooDeep = assertThrows(BizException.class, () -> service.create(301L, "X", 0));
        assertEquals("最多支持 3 级类目", tooDeep.getMessage());

        verify(mapper, never()).insert(any(ProductCategory.class));
    }

    @Test
    @DisplayName("空名字 / 超长名字一律拒绝")
    void createRejectsBadName() {
        assertEquals("类目名不能为空",
                assertThrows(BizException.class, () -> service.create(0L, "   ", 0)).getMessage());
        assertEquals("类目名不能超过 50 字",
                assertThrows(BizException.class, () -> service.create(0L, "x".repeat(51), 0)).getMessage());
        verify(mapper, never()).insert(any(ProductCategory.class));
    }

    @Test
    @DisplayName("改状态只接受 0/1，其它值当场拒绝（否则库里会出现一个谁都没定义过的状态）")
    void updateStatusRejectsUnknownValue() {
        assertEquals("类目状态只能是 0（停用）或 1（启用）",
                assertThrows(BizException.class, () -> service.updateStatus(1L, 2)).getMessage());
        assertEquals("类目状态只能是 0（停用）或 1（启用）",
                assertThrows(BizException.class, () -> service.updateStatus(1L, null)).getMessage());
        verify(mapper, never()).updateById(any(ProductCategory.class));
    }

    @Test
    @DisplayName("改不存在的类目：404，不落一次空更新")
    void renameRejectsUnknownCategory() {
        when(mapper.selectById(404L)).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.rename(404L, "新名字"));

        assertEquals(404, error.getCode());
        verify(mapper, never()).updateById(any(ProductCategory.class));
    }

    @Test
    @DisplayName("挂商品时的类目校验：0（未归类）放行且不查库；不存在的类目拒绝")
    void requireUsableChecksCategory() {
        service.requireUsable(0L);
        service.requireUsable(null);
        verify(mapper, never()).selectById(anyLong());

        when(mapper.selectById(404L)).thenReturn(null);
        assertEquals("类目不存在或已停用",
                assertThrows(BizException.class, () -> service.requireUsable(404L)).getMessage());
    }

    private ProductCategory category(long id, long parentId, int level, String name, int sort) {
        ProductCategory category = new ProductCategory();
        category.setId(id);
        category.setParentId(parentId);
        category.setName(name);
        category.setLevel(level);
        category.setSort(sort);
        category.setStatus(ProductCategory.STATUS_ON);
        return category;
    }
}
