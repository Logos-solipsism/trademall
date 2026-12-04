package com.trademall.modules.agent.vo;

/**
 * 面向外部 Agent 服务的商品目录条目。
 *
 * <p>这是"全量建索引"的载体，所以必须同时满足两个条件：
 * <ol>
 *   <li><b>可增量拉取</b>：调用方按 offset 翻页，因此查询侧必须给出稳定排序（id ASC），
 *       否则一页之内商品顺序变化会导致某些商品被跳过、另一些被重复索引；</li>
 *   <li><b>自带价格锚点</b>：skuCount / minPrice 让下游不查详情就能回答"多少钱起"，
 *       这两个值由聚合一次算好，不留给调用方自己拼。</li>
 * </ol>
 *
 * <p>minPrice 可为 null（该商品没有在售 SKU），此时 skuCount 必为 0 —— 用"空"表达
 * "没有可卖的东西"，而不是塞一个 0 让人误以为免费。
 *
 * <p><b>类目与评分是追加的三个组件，不是改动：</b>它们挂在 record 末尾，之前的九个组件
 * 名字、顺序、类型一律没动。record 的组件顺序就是序列化顺序，而下游 Python 的
 * {@code ProductDoc} 是按字段名解析的 —— 追加字段对它是兼容变更（旧代码读不到就忽略），
 * 但<b>删改或重排既有字段会当场打断它</b>。所以这三个字段只能加在最后，也不能插到中间。
 *
 * @param createTime 商品创建时间，ISO_LOCAL_DATE_TIME；为 null 时输出空串
 * @param skuCount   在售 SKU 数量
 * @param minPrice   在售 SKU 的最低售价（分），无在售 SKU 时为 null
 * @param categoryId 所属类目 ID；0 表示未归类（显式状态，不是"没有这个字段"）
 * @param ratingAvg  评分均值 × 10 的整数（4.7 分 = 47）；0 表示暂无评价。全程不出现浮点
 * @param reviewCount 评价条数；与 ratingAvg 由同一条条件 UPDATE 维护，两者永远同进同退
 */
public record AgentProductVO(Long id,
                             String title,
                             String description,
                             Integer originPrice,
                             String coverColor,
                             Integer status,
                             String createTime,
                             Integer skuCount,
                             Integer minPrice,
                             Long categoryId,
                             Integer ratingAvg,
                             Integer reviewCount) {
}
