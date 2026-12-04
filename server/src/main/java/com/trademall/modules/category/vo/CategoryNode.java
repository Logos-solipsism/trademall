package com.trademall.modules.category.vo;

import java.util.List;

/**
 * 类目树的一个节点（买家侧 {@code GET /api/category/tree} 的返回单元）。
 *
 * <p>{@code children} 恒非 null：叶子节点给空列表，而不是 null。
 * 前端渲染树时「有没有孩子」和「孩子是不是空」在 null 与 [] 两种表示下必须写两个分支，
 * 而这两个分支里总有一个从来没被数据覆盖过 —— 空列表只有一个含义，不需要判断。
 */
public record CategoryNode(Long id,
                           Long parentId,
                           String name,
                           Integer level,
                           Integer sort,
                           Integer status,
                           List<CategoryNode> children) {
}
