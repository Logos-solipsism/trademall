package com.trademall.modules.category.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 商品类目（三级树的一个节点）。
 *
 * <p>没有 {@code deleted}：类目是<b>树的一段结构</b>，逻辑删除一个中间节点会把它下面整棵子树
 * 变成孤儿（父不可见、子还在），而这种半残的树没有任何一处代码能正确处理。
 * 所以「删掉一个类目」在本项目里的正确做法是 {@code status = 0}（停用）：树结构与历史商品归属
 * 都还完整，只是不再出现在买家侧。
 *
 * <p>没有 {@code version}：类目是低频写入的运营数据，本批也不提供「移动类目」，
 * 并发写同一行的场景只剩下「两个运营同时改名」，后写的覆盖先写的完全可接受。
 */
@Data
@TableName("product_category")
public class ProductCategory {

    /** 一级类目的 parent_id：用 0 而不是 null，理由见 Product#categoryId 的注释（要能参与索引与 IN 筛选） */
    public static final long ROOT_PARENT_ID = 0L;

    /** 树的最大深度。钉死在这里，{@code CategoryService} 的建类目校验与树的组装都读它 */
    public static final int MAX_LEVEL = 3;

    public static final int STATUS_OFF = 0;
    public static final int STATUS_ON = 1;

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long parentId;

    private String name;

    /** 1/2/3：由父类目的 level + 1 推得，写入时校验；不做成「按 parent 递归算」是为了让越级挂载能被拒 */
    private Integer level;

    private Integer sort;

    private Integer status;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
