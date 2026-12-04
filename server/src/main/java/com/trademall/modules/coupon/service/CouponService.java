package com.trademall.modules.coupon.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.coupon.entity.CouponTemplate;
import com.trademall.modules.coupon.entity.UserCoupon;
import com.trademall.modules.coupon.mapper.CouponTemplateMapper;
import com.trademall.modules.coupon.mapper.UserCouponMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 优惠券的发放、查询与状态流转。
 *
 * <p><b>并发安全靠数据库，不靠锁</b>（项目里只有缓存重建用 SETNX，不为领券扩大锁的使用面）：
 * <ol>
 *   <li>总量不超发：{@link CouponTemplateMapper#tryIncreaseIssuedCount} 是一条条件 UPDATE，
 *       {@code issued_count < total_count} 写进 WHERE 里，并发下只有一个请求能让它返回 1；</li>
 *   <li>每人限领不超领：领到的券是 {@code user_coupon} 的一行，{@code uk_template_seq} 唯一索引
 *       保证「同一模板的同一个序号只能属于一个人」。先占额度、再插券、插入失败就把额度还回去 ——
 *       顺序反过来（先插券再占额度）会在占额度失败时留下一条无主券；</li>
 *   <li>状态流转：每一次都用带 status 的条件 UPDATE，靠影响行数判断胜负。</li>
 * </ol>
 *
 * <p>为什么「每人限领」不用条件 UPDATE 实现：它是一个<b>聚合计数</b>（我名下该模板有几张），
 * SQL 里写 {@code WHERE (SELECT COUNT(*) ...) < limit_per_user} 既慢又和自增竞争同一把行锁，
 * 而唯一索引把这件事变成了插入冲突 —— 一行代码拿到同样的保证。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CouponService {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final CouponTemplateMapper templateMapper;
    private final UserCouponMapper userCouponMapper;

    /**
     * 领券。整个过程不加 {@code @Transactional} 是刻意的：
     * 领券要「先占额度、再插券」，两个写操作如果包在同一个事务里，唯一索引冲突会让事务进入
     * rollback-only 状态，那条「把额度还回去」的补偿 UPDATE 反而执行不了 —— 额度会永久少一张。
     * 拆开之后，每一步都能被单独补偿，最坏情况也只是「额度短暂少一张」，不会超发也不会丢券。
     */
    public Map<String, Object> claim(Long templateId) {
        Long userId = requireUserId();
        if (templateId == null) {
            throw new BizException("请选择要领取的优惠券");
        }
        CouponTemplate template = templateMapper.selectById(templateId);
        if (template == null) {
            throw new BizException(404, "优惠券不存在");
        }
        if (!CouponTemplate.STATUS_AVAILABLE.equals(template.getStatus())) {
            throw new BizException("该优惠券已停止发放");
        }
        LocalDateTime now = LocalDateTime.now();
        if (now.isBefore(template.getStartTime()) || now.isAfter(template.getEndTime())) {
            throw new BizException("该优惠券不在可领取时间内");
        }
        // 先给人话：绝大多数「领不到」是每人限领，让他知道是哪种失败，而不是一条 SQL 异常
        if (countMine(templateId, userId) >= template.getLimitPerUser()) {
            throw new BizException("该优惠券每人限领 " + template.getLimitPerUser() + " 张");
        }

        // 1) 原子占额度。0 行 = 这一瞬间已经发完，仍然把它当「手慢了」而不是系统错误
        if (templateMapper.tryIncreaseIssuedCount(templateId) == 0) {
            throw new BizException("优惠券已被领完");
        }

        // 2) 插入券实例。失败必须把刚占的额度还回去，否则每失败一次就永久少发一张
        UserCoupon coupon = new UserCoupon();
        coupon.setTemplateId(templateId);
        coupon.setUserId(userId);
        coupon.setSeq(nextSeq(templateId));
        coupon.setStatus(UserCoupon.STATUS_UNUSED);
        coupon.setExpireTime(template.getEndTime());
        coupon.setVersion(0);
        coupon.setCreateTime(now);
        coupon.setUpdateTime(now);
        try {
            userCouponMapper.insert(coupon);
        } catch (DuplicateKeyException e) {
            // 并发下两个请求算出同一个 seq：唯一索引拦下第二个，这里翻译成同一句人话
            templateMapper.releaseIssuedCount(templateId);
            log.warn("领券并发冲突，已归还额度 templateId={}, userId={}, seq={}", templateId, userId, coupon.getSeq());
            throw new BizException("该优惠券每人限领 " + template.getLimitPerUser() + " 张");
        } catch (RuntimeException e) {
            templateMapper.releaseIssuedCount(templateId);
            throw e;
        }

        log.info("领券成功 templateId={}, userId={}, seq={}", templateId, userId, coupon.getSeq());
        Map<String, Object> vo = toVO(coupon, template);
        vo.put("couponId", coupon.getId());
        return vo;
    }

    /** 我名下的券：可按状态过滤（UNUSED 查「我的可用券」，下单页据此渲染选择列表） */
    public List<Map<String, Object>> myCoupons(String status) {
        Long userId = requireUserId();
        List<UserCoupon> coupons = userCouponMapper.selectList(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getUserId, userId)
                .eq(status != null && !status.isBlank(), UserCoupon::getStatus, status)
                .orderByDesc(UserCoupon::getId)
                .last("limit 100"));
        if (coupons.isEmpty()) {
            return List.of();
        }
        // 一次 in 取回模板，避免逐张券回查（N+1）：券列表是最常刷的页面之一
        Map<Long, CouponTemplate> templates = templatesOf(coupons);
        return coupons.stream().map(coupon -> {
            Map<String, Object> vo = toVO(coupon, templates.get(coupon.getTemplateId()));
            vo.put("couponId", coupon.getId());
            return vo;
        }).toList();
    }

    /** 领券中心：可领的券（在发放中且在有效期内），按面额倒序 */
    public List<Map<String, Object>> availableTemplates() {
        LocalDateTime now = LocalDateTime.now();
        return templateMapper.selectList(Wrappers.<CouponTemplate>lambdaQuery()
                        .eq(CouponTemplate::getStatus, CouponTemplate.STATUS_AVAILABLE)
                        .le(CouponTemplate::getStartTime, now)
                        .ge(CouponTemplate::getEndTime, now)
                        .orderByDesc(CouponTemplate::getDiscountAmount)
                        .last("limit 30"))
                .stream().map(this::templateToVO).toList();
    }

    /** 商家发券：一单店铺券，merchantId 取自当前登录商家；平台券不走这个入口 */
    public Long createTemplate(String title, Integer discountAmount, Integer thresholdAmount,
                               Integer totalCount, Integer limitPerUser,
                               LocalDateTime startTime, LocalDateTime endTime) {
        Long merchantId = requireUserId();
        String trimmed = title == null ? "" : title.trim();
        if (trimmed.isEmpty()) {
            throw new BizException("请填写优惠券名称");
        }
        if (trimmed.length() > CouponTemplate.TITLE_MAX_LENGTH) {
            throw new BizException("优惠券名称不能超过 " + CouponTemplate.TITLE_MAX_LENGTH + " 字");
        }
        // 面额必须 > 0：0 元券没有业务意义，负数券会让实付大于商品总额
        if (discountAmount == null || discountAmount <= 0) {
            throw new BizException("优惠面额必须大于 0");
        }
        if (thresholdAmount == null || thresholdAmount < 0) {
            throw new BizException("使用门槛不能为负");
        }
        // 门槛低于面额意味着「满 10 减 20」：这种券一定能被用到 0 元以下，等于套现，直接拒绝
        if (thresholdAmount < discountAmount) {
            throw new BizException("使用门槛不能低于优惠面额");
        }
        if (totalCount == null || totalCount <= 0) {
            throw new BizException("发放总量必须大于 0");
        }
        if (limitPerUser == null || limitPerUser <= 0) {
            throw new BizException("每人限领张数必须大于 0");
        }
        if (limitPerUser > totalCount) {
            throw new BizException("每人限领张数不能超过发放总量");
        }
        if (startTime == null || endTime == null || endTime.isBefore(startTime)) {
            throw new BizException("失效时间必须晚于生效时间");
        }

        CouponTemplate template = new CouponTemplate();
        template.setTitle(trimmed);
        template.setMerchantId(merchantId);
        template.setDiscountAmount(discountAmount);
        template.setThresholdAmount(thresholdAmount);
        template.setTotalCount(totalCount);
        template.setIssuedCount(0);
        template.setLimitPerUser(limitPerUser);
        template.setStartTime(startTime);
        template.setEndTime(endTime);
        template.setStatus(CouponTemplate.STATUS_AVAILABLE);
        template.setCreateTime(LocalDateTime.now());
        template.setUpdateTime(LocalDateTime.now());
        templateMapper.insert(template);
        log.info("商家创建优惠券 templateId={}, merchantId={}, 面额={}, 总量={}",
                template.getId(), merchantId, discountAmount, totalCount);
        return template.getId();
    }

    /**
     * 下单时校验券可用并返回模板（不可用直接抛错，绝不放行一张用不了的券）。
     *
     * <p>顺序是有意的：先判「是不是你的」，再判状态、有效期、门槛 ——
     * 越权与业务规则分开报错，前者的文案里不带任何券的信息。
     *
     * <p>这里的每一项校验在 {@link com.trademall.modules.coupon.mapper.UserCouponMapper#lockIfUnused}
     * 的 WHERE 里还会再出现一次：读校验负责给出人话，条件 UPDATE 负责并发下的正确性。
     * 只做前者会超用，只做后者用户看到的是一句莫名其妙的「优惠券不可用」。
     */
    public CouponTemplate requireUsable(Long couponId, Long userId, long orderAmount) {
        UserCoupon coupon = userCouponMapper.selectOne(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getId, couponId).last("limit 1"));
        if (coupon == null || !userId.equals(coupon.getUserId())) {
            throw new BizException(403, "优惠券不存在或不属于当前用户");
        }
        if (!UserCoupon.STATUS_UNUSED.equals(coupon.getStatus())) {
            throw new BizException("该优惠券已使用或已被其他订单占用");
        }
        if (coupon.getExpireTime() == null || !coupon.getExpireTime().isAfter(LocalDateTime.now())) {
            throw new BizException("该优惠券已过期");
        }
        CouponTemplate template = templateMapper.selectById(coupon.getTemplateId());
        if (template == null) {
            throw new BizException("优惠券模板不存在");
        }
        int threshold = template.getThresholdAmount() == null ? 0 : template.getThresholdAmount();
        if (orderAmount < threshold) {
            throw new BizException("订单金额未达到使用门槛（满 " + threshold + " 分可用）");
        }
        return template;
    }

    /** 下单锁定：UNUSED → LOCKED。0 行 = 被别的订单抢先锁走 / 刚过期，抛错让整单回滚 */
    public void lock(Long couponId, Long userId, String orderNo) {
        if (userCouponMapper.lockIfUnused(couponId, userId, orderNo) == 0) {
            throw new BizException("优惠券不可用，请重新选择");
        }
    }

    /** 支付核销：LOCKED → USED。0 行说明券已不在「这一单锁着」的状态，抛错让支付整体回滚 */
    public void consume(Long couponId, Long userId, String orderNo) {
        if (userCouponMapper.markUsedIfLocked(couponId, userId, orderNo) == 0) {
            throw new BizException("优惠券状态已变化，支付未完成");
        }
        log.info("优惠券核销 orderNo={}, couponId={}, userId={}", orderNo, couponId, userId);
    }

    /**
     * 取消 / 超时关单退券：LOCKED → UNUSED。
     *
     * <p>命中 0 行不是错误：订单本来就没用券（user_coupon_id 为 null 时压根不会走到这里），
     * 或者券已经因为别的原因不在 LOCKED 状态 —— 退券是<b>补偿动作</b>，
     * 让补偿动作因为「没什么可补偿」而抛错，只会把一次成功的关单变成一次失败的关单。
     */
    public void release(Long couponId, Long userId, String orderNo) {
        if (userCouponMapper.releaseIfLocked(couponId, userId, orderNo) == 0) {
            log.info("退券未命中（券已不是该订单锁定状态，无需退回） orderNo={}, couponId={}", orderNo, couponId);
            return;
        }
        log.info("订单关闭，优惠券已退回 orderNo={}, couponId={}, userId={}", orderNo, couponId, userId);
    }

    private long countMine(Long templateId, Long userId) {
        Long count = userCouponMapper.selectCount(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getTemplateId, templateId)
                .eq(UserCoupon::getUserId, userId));
        return count == null ? 0L : count;
    }

    /**
     * 下一个 seq：本模板下已发出的最大序号 + 1。
     *
     * <p>它不是并发安全的（两个请求可能算出同一个值），但这是<b>故意的</b>：
     * 唯一索引 {@code uk_template_seq} 会把第二个挡下来，调用方据此归还额度并提示「超过每人限领」。
     * 想在这里就做到并发安全，只能靠 SELECT ... FOR UPDATE 或分布式锁，
     * 而那正是本项目刻意不引入的东西 —— 让唯一索引兜底，代码少一层，语义还更强。
     */
    private int nextSeq(Long templateId) {
        List<UserCoupon> latest = userCouponMapper.selectList(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getTemplateId, templateId)
                .orderByDesc(UserCoupon::getSeq)
                .last("limit 1"));
        if (latest.isEmpty() || latest.get(0).getSeq() == null) {
            return 0;
        }
        return latest.get(0).getSeq() + 1;
    }

    private Map<Long, CouponTemplate> templatesOf(List<UserCoupon> coupons) {
        List<Long> ids = coupons.stream().map(UserCoupon::getTemplateId).distinct().toList();
        Map<Long, CouponTemplate> map = new LinkedHashMap<>();
        for (CouponTemplate template : templateMapper.selectByIds(ids)) {
            map.put(template.getId(), template);
        }
        return map;
    }

    private Map<String, Object> toVO(UserCoupon coupon, CouponTemplate template) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", coupon.getId());
        vo.put("templateId", coupon.getTemplateId());
        vo.put("status", coupon.getStatus());
        vo.put("orderNo", coupon.getOrderNo() == null ? "" : coupon.getOrderNo());
        vo.put("expireTime", coupon.getExpireTime() == null ? "" : coupon.getExpireTime().format(TIME_FORMAT));
        if (template != null) {
            vo.put("title", template.getTitle());
            vo.put("discountAmount", template.getDiscountAmount());
            vo.put("thresholdAmount", template.getThresholdAmount());
        }
        return vo;
    }

    private Map<String, Object> templateToVO(CouponTemplate template) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("templateId", template.getId());
        vo.put("title", template.getTitle());
        vo.put("merchantId", template.getMerchantId());
        vo.put("discountAmount", template.getDiscountAmount());
        vo.put("thresholdAmount", template.getThresholdAmount());
        vo.put("limitPerUser", template.getLimitPerUser());
        vo.put("startTime", template.getStartTime().format(TIME_FORMAT));
        vo.put("endTime", template.getEndTime().format(TIME_FORMAT));
        // 剩余张数：只用于展示。真正能不能领到,由 tryIncreaseIssuedCount 的条件 UPDATE 说了算
        int total = template.getTotalCount() == null ? 0 : template.getTotalCount();
        int issued = template.getIssuedCount() == null ? 0 : template.getIssuedCount();
        vo.put("remainingCount", Math.max(0, total - issued));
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
