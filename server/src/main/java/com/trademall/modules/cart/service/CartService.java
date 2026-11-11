package com.trademall.modules.cart.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.cart.entity.CartItem;
import com.trademall.modules.cart.mapper.CartItemMapper;
import com.trademall.modules.cart.vo.CartLineView;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 购物车。
 *
 * <p>三条不可让的约束：
 * <ol>
 *   <li>所有写操作都带 user_id —— 购物车是用户私有数据，只凭 sku_id 就能改别人的车是严重越权；</li>
 *   <li>列表里的价格与库存读数据库实时值，不缓存 —— 购物车要回答的是「现在下单多少钱、还买得到吗」；</li>
 *   <li>不做真实库存预占 —— 预占是下单的事，购物车只提示。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class CartService {

    private final CartItemMapper cartMapper;
    private final ProductSkuMapper skuMapper;

    /**
     * 加入购物车。同 SKU 已存在则累加。
     *
     * <p>累加超过上限时<b>抛错而不是静默截断到 99</b>：截断会让用户以为「加了 20 件」，
     * 实际只有 99 件里的最后一部分生效，结算时才发现数量和预期不符 —— 静默改用户意图比报错更难查。
     */
    public void add(Long skuId, int quantity) {
        Long userId = requireUserId();
        if (quantity < 1 || quantity > CartItem.MAX_QUANTITY) {
            throw new BizException("购买数量需在 1~99 之间");
        }
        ProductSku sku = skuMapper.selectById(skuId);
        if (sku == null || !ProductSku.STATUS_ON.equals(sku.getStatus())) {
            throw new BizException("商品已下架");
        }
        CartItem exist = cartMapper.selectOne(Wrappers.<CartItem>lambdaQuery()
                .eq(CartItem::getUserId, userId)
                .eq(CartItem::getSkuId, skuId));
        int target = quantity;
        if (exist != null) {
            target = exist.getQuantity() + quantity;
            if (target > CartItem.MAX_QUANTITY) {
                throw new BizException("购物车数量已达上限");
            }
        }
        // 不做预占，但库存不够就当场说清楚，别让用户到结算页才被拒
        int stock = sku.getStock() == null ? 0 : sku.getStock();
        if (stock < target) {
            throw new BizException("库存不足");
        }
        if (exist == null) {
            CartItem item = new CartItem();
            item.setUserId(userId);
            item.setSkuId(skuId);
            item.setQuantity(quantity);
            item.setSelected(1);
            item.setCreateTime(LocalDateTime.now());
            item.setUpdateTime(LocalDateTime.now());
            cartMapper.insert(item);
        } else {
            CartItem patch = new CartItem();
            patch.setId(exist.getId());
            patch.setQuantity(target);
            patch.setUpdateTime(LocalDateTime.now());
            cartMapper.updateById(patch);
        }
    }

    /** 当前用户购物车：联查 SKU 与 SPU，价格库存实时；skuAvailable=false 让前端灰化 */
    public List<Map<String, Object>> list() {
        Long userId = requireUserId();
        return cartMapper.selectCartLines(userId).stream().map(this::toVO).toList();
    }

    /** 改数量。WHERE user_id + sku_id，命中 0 行说明这行不在当前用户车里 */
    public void updateQuantity(Long skuId, int quantity) {
        Long userId = requireUserId();
        if (quantity < 1 || quantity > CartItem.MAX_QUANTITY) {
            throw new BizException("购买数量需在 1~99 之间");
        }
        int affected = cartMapper.update(null, Wrappers.<CartItem>lambdaUpdate()
                .eq(CartItem::getUserId, userId)
                .eq(CartItem::getSkuId, skuId)
                .set(CartItem::getQuantity, quantity)
                .set(CartItem::getUpdateTime, LocalDateTime.now()));
        if (affected == 0) {
            throw new BizException("购物车中没有该商品");
        }
    }

    /** 勾选 / 取消勾选。同样带 user_id */
    public void updateSelected(Long skuId, boolean selected) {
        Long userId = requireUserId();
        int affected = cartMapper.update(null, Wrappers.<CartItem>lambdaUpdate()
                .eq(CartItem::getUserId, userId)
                .eq(CartItem::getSkuId, skuId)
                .set(CartItem::getSelected, selected ? 1 : 0)
                .set(CartItem::getUpdateTime, LocalDateTime.now()));
        if (affected == 0) {
            throw new BizException("购物车中没有该商品");
        }
    }

    /** 删除一行（物理删除）。幂等：本来就没有也算成功，不报错 */
    public void remove(Long skuId) {
        Long userId = requireUserId();
        cartMapper.delete(Wrappers.<CartItem>lambdaQuery()
                .eq(CartItem::getUserId, userId)
                .eq(CartItem::getSkuId, skuId));
    }

    /** 清空当前用户的购物车 —— 注意只清自己，不能一条 delete 清全表 */
    public void clear() {
        Long userId = requireUserId();
        cartMapper.delete(Wrappers.<CartItem>lambdaQuery()
                .eq(CartItem::getUserId, userId));
    }

    private Map<String, Object> toVO(CartLineView line) {
        boolean onSale = ProductSku.STATUS_ON.equals(line.getSkuStatus())
                && (line.getProductStatus() == null || line.getProductStatus() == 1);
        int stock = line.getStock() == null ? 0 : line.getStock();
        int quantity = line.getQuantity() == null ? 0 : line.getQuantity();
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("skuId", line.getSkuId());
        vo.put("quantity", line.getQuantity());
        vo.put("selected", line.getSelected());
        vo.put("skuCode", line.getSkuCode());
        vo.put("specDesc", line.getSpecDesc());
        vo.put("specJson", line.getSpecJson());
        // 实时价格与库存：直接取联查结果，没有任何缓存层
        vo.put("price", line.getPrice());
        vo.put("stock", stock);
        vo.put("productId", line.getProductId());
        vo.put("productTitle", line.getProductTitle());
        vo.put("coverColor", line.getCoverColor());
        vo.put("skuAvailable", onSale && stock >= quantity);
        return vo;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
