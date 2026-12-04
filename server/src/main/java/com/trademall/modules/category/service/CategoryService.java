package com.trademall.modules.category.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.exception.BizException;
import com.trademall.modules.category.entity.ProductCategory;
import com.trademall.modules.category.mapper.ProductCategoryMapper;
import com.trademall.modules.category.vo.CategoryNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商品类目（三级树）。
 *
 * <p><b>三次刻意取舍，都写在这里：</b>
 * <ol>
 *   <li><b>组树在内存里做，不在 SQL 里递归。</b>类目总量是百级（运营手工维护的导航结构，
 *       不是商品量级），一次 {@code selectList} 全取回来再按 parent_id 分组，库往返恒为 1。
 *       用 MySQL 8 的递归 CTE 也能做到一次往返，但那样「树的形状对不对」就只能在真库上验证，
 *       而本机没有 MySQL —— 这里的每一次形状断言都必须是纯单测能跑的。</li>
 *   <li><b>「含子类目」靠层级展开，不靠路径字段。</b>{@link #subtreeIds(Long)} 按 level 逐层
 *       向下取，最多 {@code MAX_LEVEL - 1} 次查询就必然收敛（深度被 {@code MAX_LEVEL} 钉死）。
 *       被否决的方案是「在 product_category 上加 path 字段存 /1/12/123/ 再 LIKE 前缀匹配」：
 *       它把「改一个类目的父节点」变成一次字符串批量重写，而本批根本没有移动类目的需求 ——
 *       为一个用不到的能力引入一个会写错的字段，是纯粹的负债。</li>
 *   <li><b>停用 = 整棵子树不可见。</b>树是从「启用节点」里从根开始挂的，挂在停用父节点下的
 *       启用子节点既不会出现在树上，也不会被 {@link #subtreeIds(Long)} 展开 ——
 *       「父停用了、孩子还能被选中」在真实后台是常见的脏状态，正确的处理是让它们一起消失，
 *       而不是让前端去猜该不该显示一个孤儿节点。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CategoryService {

    /** 同级排序：sort 升序，同值按 id 升序 —— 没有 id 兜底时，两条 sort 相同的记录在两次请求里可能换位置 */
    private static final Comparator<ProductCategory> SIBLING_ORDER =
            Comparator.comparing(ProductCategory::getSort, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(ProductCategory::getId);

    private final ProductCategoryMapper categoryMapper;

    /**
     * 完整三级树（一次查库 + 内存组树，没有 N+1）。
     *
     * <p>为什么只取 {@code status = 1}：买家侧导航不该出现停用类目。这是<b>读侧</b>过滤，
     * 不是删数据 —— 停用类目仍然在库里，商家后台（{@link #listAll()}）看得到，随时能启用回来。
     */
    public List<CategoryNode> tree() {
        return buildTree(enabledCategories());
    }

    /** 商家侧：全部类目（含停用），平铺返回。后台要能看见自己停用的东西，否则就没法把它启用回来 */
    public List<ProductCategory> listAll() {
        return categoryMapper.selectList(Wrappers.<ProductCategory>lambdaQuery()
                .orderByAsc(ProductCategory::getLevel)
                .orderByAsc(ProductCategory::getSort)
                .orderByAsc(ProductCategory::getId));
    }

    /** 某个类目的直接子类目（一次查询）；类目不存在或已停用时返回空列表，不抛错 —— 「没有孩子」是合法答案 */
    public List<ProductCategory> children(Long parentId) {
        if (parentId == null || parentId < ProductCategory.ROOT_PARENT_ID) {
            throw new BizException("类目 ID 非法");
        }
        return categoryMapper.selectList(Wrappers.<ProductCategory>lambdaQuery()
                .eq(ProductCategory::getParentId, parentId)
                .eq(ProductCategory::getStatus, ProductCategory.STATUS_ON)
                .orderByAsc(ProductCategory::getSort)
                .orderByAsc(ProductCategory::getId));
    }

    /**
     * 某个类目及其全部后代的 ID（含自己），供「按类目筛商品要包含子类目」使用。
     *
     * <p>逐层向下展开、每层一次 {@code parent_id IN (...)} 查询，循环上界是
     * {@link ProductCategory#MAX_LEVEL}，所以<b>最多 2 次额外查询</b>，与树的实际宽度无关。
     * 这一点是刻意的：把「无限深度」当默认假设会逼出一个递归 + 环检测的实现，
     * 而本项目的层级是被 {@link #create} 的校验焊死在 3 层的。
     *
     * <p>停用节点不会进入展开结果（{@link #childrenOf} 带 status=1），
     * 与 {@link #tree()} 的口径一致：树上看不到的类目，筛出来的商品也不该算在它头上。
     */
    public List<Long> subtreeIds(Long categoryId) {
        if (categoryId == null || categoryId <= ProductCategory.ROOT_PARENT_ID) {
            return List.of();
        }
        List<Long> collected = new ArrayList<>();
        collected.add(categoryId);

        List<Long> frontier = List.of(categoryId);
        for (int level = 1; level < ProductCategory.MAX_LEVEL && !frontier.isEmpty(); level++) {
            List<Long> childIds = childrenOf(frontier);
            if (childIds.isEmpty()) {
                break;
            }
            collected.addAll(childIds);
            frontier = childIds;
        }
        return collected;
    }

    /**
     * 新增类目。
     *
     * <p>level 由父类目的 level + 1 推得，不接受调用方传入 —— 让客户端传层级，
     * 就等于允许「二级类目挂在一级下面却自称三级」，而这种数据一旦落库，
     * 树上每个消费者都得自己再判一次真伪。
     *
     * <p>父类目必须是<b>启用</b>的：往一个已停用的类目下挂孩子，孩子一出生就不可见，
     * 运营只会以为是「保存失败」。
     */
    public Long create(Long parentId, String name, Integer sort) {
        long parent = parentId == null ? ProductCategory.ROOT_PARENT_ID : parentId;
        String trimmed = requireName(name);
        int level = 1;
        if (parent != ProductCategory.ROOT_PARENT_ID) {
            ProductCategory parentCategory = categoryMapper.selectById(parent);
            if (parentCategory == null || !Integer.valueOf(ProductCategory.STATUS_ON).equals(parentCategory.getStatus())) {
                throw new BizException("父类目不存在或已停用");
            }
            if (parentCategory.getLevel() == null || parentCategory.getLevel() >= ProductCategory.MAX_LEVEL) {
                throw new BizException("最多支持 " + ProductCategory.MAX_LEVEL + " 级类目");
            }
            level = parentCategory.getLevel() + 1;
        }

        ProductCategory category = new ProductCategory();
        category.setParentId(parent);
        category.setName(trimmed);
        category.setLevel(level);
        category.setSort(sort == null ? 0 : sort);
        category.setStatus(ProductCategory.STATUS_ON);
        category.setCreateTime(LocalDateTime.now());
        category.setUpdateTime(LocalDateTime.now());
        categoryMapper.insert(category);
        log.info("新增类目 id={} parentId={} level={}", category.getId(), parent, level);
        return category.getId();
    }

    /** 改名：只改 name，不动 parent/level —— 移动类目要同时改后代 level，本批不提供（见类注释） */
    public void rename(Long id, String name) {
        ProductCategory category = requireExisting(id);
        category.setName(requireName(name));
        category.setUpdateTime(LocalDateTime.now());
        categoryMapper.updateById(category);
        log.info("类目改名 id={} name={}", id, category.getName());
    }

    /**
     * 上下架（启用/停用）。
     *
     * <p>只改自己的 status，不级联改子节点的状态：级联写会让「临时停用一级类目」变成一次
     * 不可逆的批量操作（谁记得原来哪些孩子是停用的？）。停用父类目时子树已自动不可见
     * （见类注释第 3 条），所以级联写入既不必要，又有把运营数据改坏的风险。
     */
    public void updateStatus(Long id, Integer status) {
        if (status == null || (status != ProductCategory.STATUS_ON && status != ProductCategory.STATUS_OFF)) {
            throw new BizException("类目状态只能是 0（停用）或 1（启用）");
        }
        ProductCategory category = requireExisting(id);
        category.setStatus(status);
        category.setUpdateTime(LocalDateTime.now());
        categoryMapper.updateById(category);
        log.info("类目改状态 id={} status={}", id, status);
    }

    /** 校验类目可用于挂商品：必须存在且启用，否则商品的 category_id 指向一个看不见的节点 */
    public void requireUsable(Long categoryId) {
        if (categoryId == null || categoryId == ProductCategory.ROOT_PARENT_ID) {
            return;
        }
        ProductCategory category = categoryMapper.selectById(categoryId);
        if (category == null || !Integer.valueOf(ProductCategory.STATUS_ON).equals(category.getStatus())) {
            throw new BizException("类目不存在或已停用");
        }
    }

    private List<ProductCategory> enabledCategories() {
        return categoryMapper.selectList(Wrappers.<ProductCategory>lambdaQuery()
                .eq(ProductCategory::getStatus, ProductCategory.STATUS_ON)
                .orderByAsc(ProductCategory::getSort)
                .orderByAsc(ProductCategory::getId));
    }

    /** 一批父节点的启用子节点 ID；空入参不发 SQL（部分数据库对空 IN 直接语法错误） */
    private List<Long> childrenOf(List<Long> parentIds) {
        if (parentIds.isEmpty()) {
            return List.of();
        }
        return categoryMapper.selectList(Wrappers.<ProductCategory>lambdaQuery()
                        .in(ProductCategory::getParentId, parentIds)
                        .eq(ProductCategory::getStatus, ProductCategory.STATUS_ON))
                .stream()
                .sorted(SIBLING_ORDER)
                .map(ProductCategory::getId)
                .toList();
    }

    /**
     * 内存组树：按 parent_id 分组后从 {@link ProductCategory#ROOT_PARENT_ID} 递归挂载。
     *
     * <p>只从根挂载（而不是「把每个节点都挂到它的 parent 上」）是刻意的：
     * 后一种写法遇到 status 过滤后的孤儿节点（父被停用、子仍启用）会把它一并塞进结果，
     * 于是树上出现了「挂在空气里的节点」。从根出发可达性是这份数据唯一有意义的视图。
     */
    private List<CategoryNode> buildTree(List<ProductCategory> rows) {
        Map<Long, List<ProductCategory>> byParent = new LinkedHashMap<>();
        for (ProductCategory row : rows) {
            long parentId = row.getParentId() == null ? ProductCategory.ROOT_PARENT_ID : row.getParentId();
            byParent.computeIfAbsent(parentId, key -> new ArrayList<>()).add(row);
        }
        for (List<ProductCategory> siblings : byParent.values()) {
            siblings.sort(SIBLING_ORDER);
        }
        return buildLevel(ProductCategory.ROOT_PARENT_ID, byParent, 1);
    }

    private List<CategoryNode> buildLevel(long parentId, Map<Long, List<ProductCategory>> byParent, int depth) {
        List<ProductCategory> rows = byParent.get(parentId);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        // 防御性上界：DDL 允许 level 最大 3，但脏数据（或被手工改库）可能造出更深的环。
        // 到顶就停，返回空 children，而不是让递归把栈打穿。
        if (depth > ProductCategory.MAX_LEVEL) {
            return List.of();
        }
        List<CategoryNode> nodes = new ArrayList<>(rows.size());
        for (ProductCategory row : rows) {
            if (row.getId() == null) {
                continue;
            }
            nodes.add(new CategoryNode(row.getId(), parentId, row.getName(), row.getLevel(), row.getSort(),
                    row.getStatus(), buildLevel(row.getId(), byParent, depth + 1)));
        }
        return nodes;
    }

    private String requireName(String name) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty()) {
            throw new BizException("类目名不能为空");
        }
        if (trimmed.length() > 50) {
            throw new BizException("类目名不能超过 50 字");
        }
        return trimmed;
    }

    private ProductCategory requireExisting(Long id) {
        ProductCategory category = id == null ? null : categoryMapper.selectById(id);
        if (category == null) {
            throw new BizException(404, "类目不存在");
        }
        return category;
    }
}
