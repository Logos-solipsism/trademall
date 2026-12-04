package com.trademall.modules.agent.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.exception.BizException;
import com.trademall.modules.agent.vo.AgentAfterSaleVO;
import com.trademall.modules.agent.vo.AgentProductDetailVO;
import com.trademall.modules.agent.vo.AgentProductVO;
import com.trademall.modules.agent.vo.AgentSkuVO;
import com.trademall.modules.agent.vo.AgentTradeOrderItemVO;
import com.trademall.modules.agent.vo.AgentTradeOrderVO;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.AfterSale;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.AfterSaleMapper;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 商品目录 / 普通订单 / 退款单的只读查询（外部 Agent 服务的数据源）。
 *
 * <p>与 {@link AgentQueryService} 分开的理由是构造签名：那个类被既有单测按
 * {@code new AgentQueryService(activityService, activityMapper, orderMapper, productMapper)}
 * 直接实例化，往里塞四个新 Mapper 会让一条与本次改动无关的测试变红。
 * 这里只注入 Mapper、且只调 {@code selectXxx}，没有任何写通道（类里连 Service 都没注入）。
 *
 * <p>只读为什么是结构性的而不是纪律性的：这一层的依赖全是 {@code BaseMapper} 的查询方法面，
 * 想写库得先改依赖类型；即使有人手滑换成写方法，{@code AgentCatalogQueryServiceTest} 与
 * {@code AgentSensitiveFieldTest} 里对五个 Mapper 的 {@code never()}/{@code verifyNoMoreInteractions}
 * 断言也会立刻报警。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentCatalogQueryService {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    /**
     * 在售：{@code product} 表没有像 {@code ProductSku} 那样定义 STATUS_ON 常量，
     * 这里按 {@code ProductService} 的既有口径（字面量 1）对齐，不复用 SKU 的常量 ——
     * 两张表的 status 是各自独立的语义，借常量会制造"改一张表影响另一张表"的错觉。
     */
    private static final int PRODUCT_ON_SALE = 1;

    /** 退款单状态白名单：只放这四个，避免下游为"可能存在第五种状态"写兜底分支 */
    private static final Set<String> AFTER_SALE_STATUSES = Set.of(
            AfterSale.STATUS_APPLIED, AfterSale.STATUS_APPROVED,
            AfterSale.STATUS_REJECTED, AfterSale.STATUS_REFUNDED);

    private final ProductMapper productMapper;
    private final ProductSkuMapper productSkuMapper;
    private final TradeOrderMapper tradeOrderMapper;
    private final TradeOrderItemMapper tradeOrderItemMapper;
    private final AfterSaleMapper afterSaleMapper;

    /**
     * 商品目录（分页，供下游全量建索引）。
     *
     * <p><b>排序为什么必须按 id ASC：</b>下游是按 offset 翻页把整张目录灌进向量库的，
     * 一次同步要发几十个请求。MySQL 对不带 ORDER BY 的查询不保证行序，加了
     * {@code create_time DESC} 在时间戳相同（批量导入数据极常见）时也不稳定。
     * 一旦两页之间顺序发生漂移，就会同时出现"某些商品永远拉不到"和"另一些被重复索引"，
     * 而且这种错不会报错、只会让 AI 搜不到货 —— 用主键这个唯一且单调递增的列排序，
     * 是把"稳定"变成可证明的事实，而不是靠运气。
     *
     * <p><b>minPrice / skuCount 为什么一次批量取回：</b>本页最多 100 个商品，
     * 若逐个商品查 SKU 就是 100 次往返（N+1），在外部服务高频拉取时会被放大成
     * 明显的尾延迟与连接占用。这里先拿到本页 id，再 {@code in} 一次取回全部在售 SKU，
     * 在内存里分组聚合：库往返从 N+1 降到 2。
     *
     * <p>只返回在售（status=1）商品；逻辑删除由 {@code @TableLogic} 自动补 {@code deleted=0}，
     * 这里刻意不再手写 deleted 条件 —— 手写一份就会有两份真相，改表结构时必有一份漏掉。
     *
     * @param keyword 可选，对 title 做 LIKE 模糊匹配
     * @param limit   分页大小，复用 {@link AgentQueryService#normalizeLimit(int)}（默认 20、上限 100）
     * @param offset  偏移量，负数按 0 处理
     */
    public List<AgentProductVO> products(String keyword, int limit, int offset) {
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        List<Product> rows = productMapper.selectList(Wrappers.<Product>lambdaQuery()
                .eq(Product::getStatus, PRODUCT_ON_SALE)
                .like(hasKeyword, Product::getTitle, hasKeyword ? keyword.trim() : null)
                .orderByAsc(Product::getId)
                .last("limit " + AgentQueryService.normalizeLimit(limit) + " offset " + normalizeOffset(offset)));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }

        // 一次 in 查询取回本页所有在售 SKU，再按 productId 分组 —— 不做逐商品回查
        List<Long> productIds = rows.stream().map(Product::getId).filter(Objects::nonNull).toList();
        Map<Long, List<ProductSku>> skusByProduct = groupSkusByProduct(productIds);

        return rows.stream().map(product -> {
            List<ProductSku> skus = skusByProduct.getOrDefault(product.getId(), List.of());
            return new AgentProductVO(
                    product.getId(),
                    product.getTitle(),
                    product.getDescription(),
                    product.getOriginPrice(),
                    product.getCoverColor(),
                    product.getStatus(),
                    time(product.getCreateTime()),
                    skus.size(),
                    minPrice(skus),
                    // 类目与评分是聚合列/外键列的直接透传，没有额外查询：
                    // 在目录同步这条路径上再 join 一次类目表，等于给下游的全量索引灌数据时
                    // 凭空多一次往返，而这三个数字在下游只用来做展示与筛选提示。
                    product.getCategoryId(),
                    product.getRatingAvg(),
                    product.getReviewCount());
        }).toList();
    }

    /**
     * 商品详情 + 在售 SKU。
     *
     * <p>不存在 / 已下架 / 已删除一律 {@code BizException("商品不存在")}，不区分原因：
     * 对外部服务而言"看不见"就等价于"不存在"，区分它反而泄露了下架与删除的运营动作。
     *
     * <p>SKU 只给在售的，并按 {@code price ASC, id ASC} 排序 —— 价格升序是导购场景的默认心智
     * （"从便宜到贵"），id 作次级键是为了同价时顺序也稳定，避免两次请求返回的列表顺序不同。
     */
    public AgentProductDetailVO productDetail(Long productId) {
        Product product = productId == null ? null : productMapper.selectOne(Wrappers.<Product>lambdaQuery()
                .eq(Product::getId, productId)
                .eq(Product::getStatus, PRODUCT_ON_SALE));
        if (product == null) {
            throw new BizException("商品不存在");
        }

        List<AgentSkuVO> skus = productSkuMapper.selectList(Wrappers.<ProductSku>lambdaQuery()
                        .eq(ProductSku::getProductId, product.getId())
                        .eq(ProductSku::getStatus, ProductSku.STATUS_ON)
                        .orderByAsc(ProductSku::getPrice)
                        .orderByAsc(ProductSku::getId))
                .stream()
                .map(sku -> new AgentSkuVO(sku.getId(), sku.getSkuCode(), sku.getSpecDesc(),
                        sku.getPrice(), sku.getStock()))
                .toList();

        return new AgentProductDetailVO(product.getId(), product.getTitle(), product.getDescription(),
                product.getOriginPrice(), product.getCoverColor(), product.getStatus(),
                time(product.getCreateTime()), skus);
    }

    /**
     * 普通订单（trade_order）查询，userId 与 orderNo 至少给一个，都给取交集。
     *
     * <p>取交集而不是二选一：「传了却没生效」的过滤条件比直接报错更难排查，
     * 与既有 {@link AgentQueryService#orders(Long, String)} 保持同一条规则和同一句错误文案。
     *
     * <p><b>为什么返回体里没有收货信息：</b>下游是外部服务，地址与手机号属于用户隐私，
     * 而 AI 客服要回答的问题（发货了吗 / 买了什么 / 多少钱 / 退款到哪了）一个都不需要它们。
     * 脱敏在这里是结构性的 —— {@code AgentTradeOrderVO} 根本没有这些组件，
     * 想加回去必须改 record 签名，会撞上 {@code AgentSensitiveFieldTest} 的反射断言。
     *
     * <p>明细用一次 {@code in orderNo} 批量查回后按订单号分组，避免逐单回查（N+1）。
     */
    public List<AgentTradeOrderVO> tradeOrders(Long userId, String orderNo) {
        boolean hasOrderNo = orderNo != null && !orderNo.isBlank();
        if (userId == null && !hasOrderNo) {
            throw new BizException("userId 与 orderNo 至少提供一个");
        }
        List<TradeOrder> rows = tradeOrderMapper.selectList(Wrappers.<TradeOrder>lambdaQuery()
                .eq(userId != null, TradeOrder::getUserId, userId)
                .eq(hasOrderNo, TradeOrder::getOrderNo, hasOrderNo ? orderNo.trim() : null)
                .orderByDesc(TradeOrder::getCreateTime)
                .orderByDesc(TradeOrder::getId)
                .last("limit " + AgentQueryService.MAX_LIMIT));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }

        List<String> orderNos = rows.stream().map(TradeOrder::getOrderNo)
                .filter(no -> no != null && !no.isBlank()).distinct().toList();
        List<TradeOrderItem> items = orderNos.isEmpty()
                ? List.of()
                : tradeOrderItemMapper.selectList(Wrappers.<TradeOrderItem>lambdaQuery()
                        .in(TradeOrderItem::getOrderNo, orderNos));

        Map<String, List<TradeOrderItem>> itemsByOrderNo = new LinkedHashMap<>();
        for (TradeOrderItem item : items) {
            itemsByOrderNo.computeIfAbsent(item.getOrderNo(), key -> new ArrayList<>()).add(item);
        }

        return rows.stream().map(order -> new AgentTradeOrderVO(
                        order.getOrderNo(),
                        order.getUserId(),
                        order.getMerchantId(),
                        order.getTotalAmount(),
                        order.getPayAmount(),
                        order.getStatus(),
                        time(order.getCreateTime()),
                        time(order.getPayTime()),
                        time(order.getShipTime()),
                        time(order.getFinishTime()),
                        toItemVOs(itemsByOrderNo.getOrDefault(order.getOrderNo(), List.of()))))
                .toList();
    }

    /**
     * 退款单（after_sale）查询：三个条件都可选，但至少给一个。
     *
     * <p>「至少给一个」不是为了省数据库，而是为了让外部服务不可能用一次调用把整张退款表拖走 ——
     * 与订单接口同一条理由。status 走白名单而不是直接拼进 SQL：非白名单值当场报业务错误，
     * 既能挡住拼写错误（"PAID" 是订单状态，不是退款状态），也顺带杜绝了把用户输入
     * 当查询值之外的东西使用。
     */
    public List<AgentAfterSaleVO> afterSales(Long userId, String orderNo, String status) {
        boolean hasOrderNo = orderNo != null && !orderNo.isBlank();
        boolean hasStatus = status != null && !status.isBlank();
        if (userId == null && !hasOrderNo && !hasStatus) {
            throw new BizException("userId、orderNo、status 至少提供一个");
        }
        String statusValue = null;
        if (hasStatus) {
            statusValue = status.trim();
            if (!AFTER_SALE_STATUSES.contains(statusValue)) {
                throw new BizException("status 只能是 APPLIED/APPROVED/REJECTED/REFUNDED");
            }
        }

        List<AfterSale> rows = afterSaleMapper.selectList(Wrappers.<AfterSale>lambdaQuery()
                .eq(userId != null, AfterSale::getUserId, userId)
                .eq(hasOrderNo, AfterSale::getOrderNo, hasOrderNo ? orderNo.trim() : null)
                .eq(statusValue != null, AfterSale::getStatus, statusValue)
                .orderByDesc(AfterSale::getCreateTime)
                .orderByDesc(AfterSale::getId)
                .last("limit " + AgentQueryService.MAX_LIMIT));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }

        return rows.stream().map(row -> new AgentAfterSaleVO(
                        row.getAfterSaleNo(),
                        row.getOrderNo(),
                        row.getUserId(),
                        row.getMerchantId(),
                        row.getAmount(),
                        row.getReason(),
                        row.getStatus(),
                        row.getRemark(),
                        time(row.getRefundTime()),
                        time(row.getCreateTime())))
                .toList();
    }

    /** offset 归一化：负数按 0，绝不把 "-1" 拼进 SQL */
    static int normalizeOffset(int offset) {
        return Math.max(offset, 0);
    }

    /** 一次 in 查询取回在售 SKU 并按 productId 分组；空 id 列表不发 SQL */
    private Map<Long, List<ProductSku>> groupSkusByProduct(List<Long> productIds) {
        if (productIds.isEmpty()) {
            return Map.of();
        }
        List<ProductSku> skus = productSkuMapper.selectList(Wrappers.<ProductSku>lambdaQuery()
                .in(ProductSku::getProductId, productIds)
                .eq(ProductSku::getStatus, ProductSku.STATUS_ON));
        if (skus == null || skus.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<ProductSku>> grouped = new LinkedHashMap<>();
        for (ProductSku sku : skus) {
            if (sku.getProductId() != null) {
                grouped.computeIfAbsent(sku.getProductId(), key -> new ArrayList<>()).add(sku);
            }
        }
        return grouped;
    }

    /** 在售 SKU 的最低价；一个都没有时返回 null（而不是 0，0 会被读成"免费"） */
    private Integer minPrice(List<ProductSku> skus) {
        return skus.stream()
                .map(ProductSku::getPrice)
                .filter(Objects::nonNull)
                .min(Comparator.naturalOrder())
                .orElse(null);
    }

    /** 明细按 id 升序，与下单时的写入顺序一致：同价同品的多行也能稳定复现 */
    private List<AgentTradeOrderItemVO> toItemVOs(List<TradeOrderItem> items) {
        return items.stream()
                .sorted(Comparator.comparing(TradeOrderItem::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(item -> new AgentTradeOrderItemVO(item.getSkuId(), item.getProductId(), item.getSkuCode(),
                        item.getSpecDesc(), item.getPrice(), item.getQuantity(), item.getItemAmount()))
                .toList();
    }

    /** 时间统一 ISO_LOCAL_DATE_TIME；未发生的时间输出空串，与 AgentOrderVO 一致，下游只写一套解析 */
    private static String time(LocalDateTime value) {
        return value == null ? "" : value.format(TIME_FORMAT);
    }
}
