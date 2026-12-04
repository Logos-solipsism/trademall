package com.trademall.modules.coupon.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.coupon.entity.CouponTemplate;
import com.trademall.modules.coupon.entity.UserCoupon;
import com.trademall.modules.coupon.mapper.CouponTemplateMapper;
import com.trademall.modules.coupon.mapper.UserCouponMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 领券与券状态机：超发、超领、以及「状态只能按条件 UPDATE 走」这三件事。
 *
 * <p>这里的断言都盯着<b>哪一条 SQL 是唯一的裁决者</b>：
 * <ul>
 *   <li>超发：{@code tryIncreaseIssuedCount} 返回 0 就必须放弃，绝不能"查到还剩 1 张"就发出去；</li>
 *   <li>超领：插入券实例撞上唯一索引时要归还刚占的额度 —— 否则每撞一次就永久少发一张；</li>
 *   <li>状态：核销、退回都带 status 与 order_no 条件，0 行就是失败，不许"改成别的值也算成功"。</li>
 * </ul>
 * 真正的并发语义由数据库行锁与唯一索引保证，单测能钉住的是<b>代码有没有走那条唯一的正确路径</b>。
 */
class CouponServiceTest {

    private static final Long USER_ID = 1001L;
    private static final Long TEMPLATE_ID = 9001L;
    private static final Long COUPON_ID = 7001L;
    private static final Long MERCHANT_ID = 2001L;

    private final CouponTemplateMapper templateMapper = mock(CouponTemplateMapper.class);
    private final UserCouponMapper userCouponMapper = mock(UserCouponMapper.class);

    private CouponService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, CouponTemplate.class);
        TableInfoHelper.initTableInfo(assistant, UserCoupon.class);
    }

    @BeforeEach
    void setUp() {
        service = new CouponService(templateMapper, userCouponMapper);
        UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    // ==================== 领券：超发与超领 ====================

    @Test
    @DisplayName("领券超发（并发 20 次领 10 张只能成功 10）：额度由条件 UPDATE 裁决，抢不到的一律拒绝")
    void claimNeverExceedsTotalCountUnderConcurrency() {
        when(templateMapper.selectById(TEMPLATE_ID)).thenReturn(template(10, 1));
        when(userCouponMapper.selectCount(any())).thenReturn(0L);

        // 用一张"库存 10"的假表模拟数据库：条件 UPDATE 只有在还剩额度时才返回 1 行，
        // 这正是 CouponTemplateMapper#tryIncreaseIssuedCount 的 SQL 语义（WHERE issued_count < total_count）
        final int[] remaining = {10};
        when(templateMapper.tryIncreaseIssuedCount(TEMPLATE_ID)).thenAnswer(invocation -> {
            synchronized (remaining) {
                if (remaining[0] <= 0) {
                    return 0;
                }
                remaining[0]--;
                return 1;
            }
        });
        when(userCouponMapper.insert(any(UserCoupon.class))).thenReturn(1);

        List<String> results = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            final int index = i;
            Thread thread = new Thread(() -> {
                // UserContext 是 ThreadLocal，不会继承到新线程：每个线程自己登录一次，
                // 否则这里测的就不是「并发领券」而是「二十个未登录请求」
                UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
                try {
                    service.claim(TEMPLATE_ID);
                    synchronized (results) {
                        results.add("OK-" + index);
                    }
                } catch (BizException e) {
                    synchronized (results) {
                        results.add("REJECT:" + e.getMessage());
                    }
                } finally {
                    UserContext.clear();
                }
            });
            threads.add(thread);
        }
        threads.forEach(Thread::start);
        threads.forEach(thread -> {
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        long succeeded = results.stream().filter(r -> r.startsWith("OK-")).count();
        long rejected = results.stream().filter(r -> r.startsWith("REJECT:优惠券已被领完")).count();
        assertEquals(10, succeeded, "20 个请求领 10 张券，只能成功 10 次，实际成功 " + succeeded);
        assertEquals(10, rejected, "剩下的 10 次必须都收到「已被领完」");
        assertEquals(0, remaining[0], "额度必须刚好发完，不能超发也不能少发");
        // 20 个请求都会去抢额度（条件 UPDATE 被调用 20 次），但只有 10 次能命中 —— 这正是
        // 「靠影响行数判断胜负」的样子：数据库是唯一的裁决者，应用层不预先假设还剩几张
        verify(templateMapper, times(20)).tryIncreaseIssuedCount(TEMPLATE_ID);
        verify(templateMapper, never()).releaseIssuedCount(anyLong());
    }

    @Test
    @DisplayName("领券：额度没抢到（条件 UPDATE 返回 0）时直接拒绝，绝不插入券实例")
    void claimStopsWhenQuotaUpdateHitsZeroRows() {
        when(templateMapper.selectById(TEMPLATE_ID)).thenReturn(template(10, 1));
        when(userCouponMapper.selectCount(any())).thenReturn(0L);
        when(templateMapper.tryIncreaseIssuedCount(TEMPLATE_ID)).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.claim(TEMPLATE_ID));

        assertEquals("优惠券已被领完", error.getMessage());
        verify(userCouponMapper, never()).insert(any(UserCoupon.class));
    }

    @Test
    @DisplayName("领券：每人限领在插入前就拦住，既不占额度也不落库")
    void claimRejectsWhenPerUserLimitReached() {
        when(templateMapper.selectById(TEMPLATE_ID)).thenReturn(template(100, 2));
        when(userCouponMapper.selectCount(any())).thenReturn(2L);

        BizException error = assertThrows(BizException.class, () -> service.claim(TEMPLATE_ID));

        assertEquals("该优惠券每人限领 2 张", error.getMessage());
        verify(templateMapper, never()).tryIncreaseIssuedCount(anyLong());
        verify(userCouponMapper, never()).insert(any(UserCoupon.class));
    }

    @Test
    @DisplayName("领券：并发插券撞唯一索引（超领）时，把刚占的额度还回去 —— 不能永久少发一张")
    void claimReturnsQuotaWhenDuplicateKeyBlocksOverClaim() {
        when(templateMapper.selectById(TEMPLATE_ID)).thenReturn(template(100, 5));
        when(userCouponMapper.selectCount(any())).thenReturn(0L);
        when(templateMapper.tryIncreaseIssuedCount(TEMPLATE_ID)).thenReturn(1);
        // 两个并发请求算出同一个 seq：唯一索引 uk_template_seq 拦下第二个
        when(userCouponMapper.insert(any(UserCoupon.class))).thenThrow(new DuplicateKeyException("uk_template_seq"));

        BizException error = assertThrows(BizException.class, () -> service.claim(TEMPLATE_ID));

        assertEquals("该优惠券每人限领 5 张", error.getMessage());
        verify(templateMapper, times(1)).releaseIssuedCount(TEMPLATE_ID);
    }

    @Test
    @DisplayName("领券：停发 / 不在有效期 / 不存在的券都在占额度之前拒绝")
    void claimRejectsUnavailableTemplates() {
        CouponTemplate stopped = template(10, 1);
        stopped.setStatus(CouponTemplate.STATUS_STOPPED);
        when(templateMapper.selectById(TEMPLATE_ID)).thenReturn(stopped);
        assertEquals("该优惠券已停止发放",
                assertThrows(BizException.class, () -> service.claim(TEMPLATE_ID)).getMessage());

        CouponTemplate expired = template(10, 1);
        expired.setEndTime(LocalDateTime.now().minusMinutes(1));
        when(templateMapper.selectById(TEMPLATE_ID)).thenReturn(expired);
        assertEquals("该优惠券不在可领取时间内",
                assertThrows(BizException.class, () -> service.claim(TEMPLATE_ID)).getMessage());

        when(templateMapper.selectById(TEMPLATE_ID)).thenReturn(null);
        assertEquals(404, assertThrows(BizException.class, () -> service.claim(TEMPLATE_ID)).getCode());

        verify(templateMapper, never()).tryIncreaseIssuedCount(anyLong());
    }

    @Test
    @DisplayName("领券：未登录 401，不查模板也不占额度")
    void claimRejectsAnonymous() {
        UserContext.clear();

        BizException error = assertThrows(BizException.class, () -> service.claim(TEMPLATE_ID));

        assertEquals(401, error.getCode());
        verify(templateMapper, never()).selectById(anyLong());
    }

    @Test
    @DisplayName("领券成功：券的失效时间抄自模板（模板之后改有效期不影响已发出的券）")
    void claimCopiesExpireTimeFromTemplate() {
        CouponTemplate template = template(50, 1);
        LocalDateTime expireAt = LocalDateTime.now().plusDays(30);
        template.setEndTime(expireAt);
        when(templateMapper.selectById(TEMPLATE_ID)).thenReturn(template);
        when(userCouponMapper.selectCount(any())).thenReturn(0L);
        when(templateMapper.tryIncreaseIssuedCount(TEMPLATE_ID)).thenReturn(1);
        when(userCouponMapper.selectList(any())).thenReturn(List.of());
        when(userCouponMapper.insert(any(UserCoupon.class))).thenReturn(1);

        service.claim(TEMPLATE_ID);

        ArgumentCaptor<UserCoupon> captor = ArgumentCaptor.forClass(UserCoupon.class);
        verify(userCouponMapper, times(1)).insert(captor.capture());
        UserCoupon saved = captor.getValue();
        assertEquals(UserCoupon.STATUS_UNUSED, saved.getStatus());
        assertEquals(expireAt, saved.getExpireTime(),
                "券的有效期是领取时的快照，不跟着模板改");
        assertEquals(USER_ID, saved.getUserId());
        assertEquals(0, saved.getSeq(), "本模板的第一张券 seq 从 0 开始");
    }

    // ==================== 下单校验 ====================

    @Test
    @DisplayName("券可用性：别人的券 → 403；已使用 / 已过期 / 不满足门槛 → 各自的拒绝")
    void requireUsableRejectsEveryUnavailableCase() {
        UserCoupon other = coupon(UserCoupon.STATUS_UNUSED);
        other.setUserId(9999L);
        when(userCouponMapper.selectOne(any())).thenReturn(other);
        assertEquals(403, assertThrows(BizException.class,
                () -> service.requireUsable(COUPON_ID, USER_ID, 10000L)).getCode());

        UserCoupon used = coupon(UserCoupon.STATUS_USED);
        when(userCouponMapper.selectOne(any())).thenReturn(used);
        assertTrue(assertThrows(BizException.class,
                () -> service.requireUsable(COUPON_ID, USER_ID, 10000L))
                .getMessage().startsWith("该优惠券已使用或已被其他订单占用"));

        UserCoupon expired = coupon(UserCoupon.STATUS_UNUSED);
        expired.setExpireTime(LocalDateTime.now().minusSeconds(1));
        when(userCouponMapper.selectOne(any())).thenReturn(expired);
        assertEquals("该优惠券已过期", assertThrows(BizException.class,
                () -> service.requireUsable(COUPON_ID, USER_ID, 10000L)).getMessage());

        when(userCouponMapper.selectOne(any())).thenReturn(coupon(UserCoupon.STATUS_UNUSED));
        when(templateMapper.selectById(anyLong())).thenReturn(template(1000, 5000));
        BizException threshold = assertThrows(BizException.class,
                () -> service.requireUsable(COUPON_ID, USER_ID, 4999L));
        assertTrue(threshold.getMessage().startsWith("订单金额未达到使用门槛"), threshold.getMessage());
    }

    @Test
    @DisplayName("券可用性：门槛按「≥」判定，刚好等于门槛时可用")
    void requireUsableAcceptsExactThreshold() {
        when(userCouponMapper.selectOne(any())).thenReturn(coupon(UserCoupon.STATUS_UNUSED));
        CouponTemplate exact = template(10, 1);
        exact.setDiscountAmount(1000);
        exact.setThresholdAmount(5000);
        when(templateMapper.selectById(anyLong())).thenReturn(exact);

        CouponTemplate template = service.requireUsable(COUPON_ID, USER_ID, 5000L);

        assertEquals(1000, template.getDiscountAmount());
    }

    // ==================== 券状态机 ====================

    @Test
    @DisplayName("状态机：锁定命中 0 行（被别的订单抢先）必须抛错，让下单整体回滚")
    void lockFailsWhenConditionalUpdateHitsZeroRows() {
        when(userCouponMapper.lockIfUnused(COUPON_ID, USER_ID, "TR-1")).thenReturn(0);

        BizException error = assertThrows(BizException.class,
                () -> service.lock(COUPON_ID, USER_ID, "TR-1"));

        assertEquals("优惠券不可用，请重新选择", error.getMessage());
    }

    @Test
    @DisplayName("状态机：核销（LOCKED → USED）命中 0 行必须抛错，支付随事务回滚")
    void consumeFailsWhenCouponIsNotLockedByThisOrder() {
        when(userCouponMapper.markUsedIfLocked(COUPON_ID, USER_ID, "TR-1")).thenReturn(0);

        BizException error = assertThrows(BizException.class,
                () -> service.consume(COUPON_ID, USER_ID, "TR-1"));

        assertEquals("优惠券状态已变化，支付未完成", error.getMessage());
    }

    @Test
    @DisplayName("状态机：退券命中 0 行不是错误 —— 补偿动作不能把一次成功的关单变成失败的关单")
    void releaseToleratesZeroRows() {
        when(userCouponMapper.releaseIfLocked(COUPON_ID, USER_ID, "TR-1")).thenReturn(0);

        // 不抛异常即为通过：订单本来就没用券，或者券已经不在 LOCKED
        service.release(COUPON_ID, USER_ID, "TR-1");

        verify(userCouponMapper, times(1)).releaseIfLocked(COUPON_ID, USER_ID, "TR-1");
    }

    @Test
    @DisplayName("状态机：退券成功时，条件 UPDATE 里带着 user_id 与订单号（防止退掉别人的券或别单的券）")
    void releasePassesUserAndOrderIntoCondition() {
        when(userCouponMapper.releaseIfLocked(COUPON_ID, USER_ID, "TR-1")).thenReturn(1);

        service.release(COUPON_ID, USER_ID, "TR-1");

        verify(userCouponMapper, times(1)).releaseIfLocked(COUPON_ID, USER_ID, "TR-1");
        verify(userCouponMapper, never()).releaseIfLocked(eq(COUPON_ID), anyLong(), eq("TR-OTHER"));
    }

    // ==================== 我的券 ====================

    @Test
    @DisplayName("我的券：只按当前用户过滤，状态可选；空列表不发第二次查询（不做 N+1）")
    void myCouponsFiltersByUser() {
        when(userCouponMapper.selectList(any())).thenReturn(List.of(coupon(UserCoupon.STATUS_UNUSED)));

        List<Map<String, Object>> list = service.myCoupons(UserCoupon.STATUS_UNUSED);

        assertEquals(1, list.size());
        ArgumentCaptor<Wrapper<UserCoupon>> captor = wrapperCaptor();
        verify(userCouponMapper, times(1)).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("user_id"), "我的券必须按 user_id 过滤：" + sql);
        assertTrue(sql.contains("status"), "传了 status 就要按状态过滤：" + sql);
        assertTrue(paramsOf(captor.getValue()).containsValue(USER_ID));
    }

    @Test
    @DisplayName("我的券：空列表时不去查模板（避免一次无意义的 in 查询）")
    void myCouponsSkipsTemplateLookupWhenEmpty() {
        when(userCouponMapper.selectList(any())).thenReturn(List.of());

        assertTrue(service.myCoupons(null).isEmpty());
        verify(templateMapper, never()).selectByIds(any());
    }

    // ==================== 商家发券 ====================

    @Test
    @DisplayName("发券校验：面额/门槛/总量/限领/时间任一不合法都拒绝，且不落库")
    void createTemplateValidatesEveryField() {
        LocalDateTime start = LocalDateTime.now();
        LocalDateTime end = start.plusDays(1);

        assertThrows(BizException.class, () -> service.createTemplate("  ", 100, 200, 10, 1, start, end));
        assertThrows(BizException.class, () -> service.createTemplate("券", 0, 200, 10, 1, start, end));
        assertThrows(BizException.class, () -> service.createTemplate("券", 100, -1, 10, 1, start, end));
        // 门槛低于面额 = 「满 10 减 20」，必然导致负实付
        assertEquals("使用门槛不能低于优惠面额",
                assertThrows(BizException.class,
                        () -> service.createTemplate("券", 200, 100, 10, 1, start, end)).getMessage());
        assertThrows(BizException.class, () -> service.createTemplate("券", 100, 200, 0, 1, start, end));
        assertThrows(BizException.class, () -> service.createTemplate("券", 100, 200, 10, 0, start, end));
        assertThrows(BizException.class, () -> service.createTemplate("券", 100, 200, 10, 11, start, end));
        assertEquals("失效时间必须晚于生效时间",
                assertThrows(BizException.class,
                        () -> service.createTemplate("券", 100, 200, 10, 1, end, start)).getMessage());

        verify(templateMapper, never()).insert(any(CouponTemplate.class));
    }

    @Test
    @DisplayName("发券：issued_count 从 0 起，商家取自当前登录账号（不是请求体）")
    void createTemplateStartsFromZeroIssued() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        service.createTemplate("满 100 减 10", 1000, 10000, 100, 2,
                LocalDateTime.now(), LocalDateTime.now().plusDays(7));

        ArgumentCaptor<CouponTemplate> captor = ArgumentCaptor.forClass(CouponTemplate.class);
        verify(templateMapper, times(1)).insert(captor.capture());
        CouponTemplate saved = captor.getValue();
        assertEquals(0, saved.getIssuedCount());
        assertEquals(100, saved.getTotalCount());
        assertEquals(2, saved.getLimitPerUser());
        assertEquals(MERCHANT_ID, saved.getMerchantId());
        assertEquals(CouponTemplate.STATUS_AVAILABLE, saved.getStatus());
    }

    private CouponTemplate template(int totalCount, int limitPerUser) {
        CouponTemplate template = new CouponTemplate();
        template.setId(TEMPLATE_ID);
        template.setTitle("满 100 减 10");
        template.setMerchantId(MERCHANT_ID);
        template.setDiscountAmount(1000);
        template.setThresholdAmount(10000);
        template.setTotalCount(totalCount);
        template.setIssuedCount(0);
        template.setLimitPerUser(limitPerUser);
        template.setStartTime(LocalDateTime.now().minusMinutes(1));
        template.setEndTime(LocalDateTime.now().plusDays(1));
        template.setStatus(CouponTemplate.STATUS_AVAILABLE);
        return template;
    }

    private UserCoupon coupon(String status) {
        UserCoupon coupon = new UserCoupon();
        coupon.setId(COUPON_ID);
        coupon.setTemplateId(TEMPLATE_ID);
        coupon.setUserId(USER_ID);
        coupon.setSeq(0);
        coupon.setStatus(status);
        coupon.setExpireTime(LocalDateTime.now().plusDays(1));
        return coupon;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<UserCoupon>> wrapperCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    private String sqlOf(Wrapper<?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getSqlSegment();
    }

    private Map<String, Object> paramsOf(Wrapper<?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs();
    }
}
