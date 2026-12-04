package com.trademall.modules.merchant.service;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.merchant.mapper.MerchantReportMapper;
import com.trademall.modules.merchant.vo.MerchantReportVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商家统计报表。
 *
 * <p><b>口径全在 {@link MerchantReportMapper} 的注释里</b>（只算实付 / 不含未支付 / 退款单列 /
 * 按 {@code pay_time} 分组 / 服务器本地时区）。本类只做三件 SQL 不该做的事：
 * 参数校验、把聚合值换成定型 VO、把"没有成交的那天"补成 0。
 *
 * <p><b>为什么天数上限是 90</b>：这是<b>防误用</b>而不是防黑客 —— 报表按商家维度聚合，
 * 一次拉三年相当于让数据库在请求线程里扫整个 trade_order。90 天覆盖了"近一周/近一月/近一季"三个真实用途，
 * 超出就明确拒绝，而不是悄悄截断成 90：截断会让看报表的人以为"就这么多"，那比报错更危险。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MerchantReportService {

    /** 一次统计最多覆盖多少天（含今天）；上限见类注释 */
    public static final int MAX_DAYS = 90;

    /** 不传 days 时的默认窗口：30 天，与"近一个月"这个最常见的诉求对齐 */
    public static final int DEFAULT_DAYS = 30;

    /** Top N 的上限：再多的排行没有人看，只会在响应里堆无用数据 */
    public static final int MAX_TOP_LIMIT = 50;

    private static final int DEFAULT_TOP_LIMIT = 10;

    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final MerchantReportMapper reportMapper;

    /** 总览：营业额 / 退款额 / 订单数 / 客单价 */
    public MerchantReportVO.Overview overview(Integer days) {
        Range range = resolve(days);
        Map<String, Object> row = reportMapper.overview(requireUserId(), range.start(), range.end());
        long paid = asLong(row, "paidAmount");
        long refund = asLong(row, "refundAmount");
        long count = asLong(row, "orderCount");
        return new MerchantReportVO.Overview(paid, refund, paid - refund, count,
                average(paid, count), range.days());
    }

    /** 销量 Top N：按件数倒序，件数相同按商品 ID 升序（保证同一份数据每次返回的顺序都一样） */
    public List<MerchantReportVO.TopProduct> topProducts(Integer days, Integer limit) {
        Range range = resolve(days);
        int top = limit == null ? DEFAULT_TOP_LIMIT : limit;
        if (top <= 0) {
            throw new BizException("排行条数必须大于 0");
        }
        if (top > MAX_TOP_LIMIT) {
            throw new BizException("排行条数最多 " + MAX_TOP_LIMIT + " 条");
        }
        List<Map<String, Object>> rows = reportMapper.topProducts(requireUserId(),
                range.start(), range.end(), top);
        List<MerchantReportVO.TopProduct> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(new MerchantReportVO.TopProduct(
                    asLong(row, "productId"),
                    asTitle(row.get("title")),
                    asLong(row, "quantity"),
                    asLong(row, "amount")));
        }
        return result;
    }

    /** 按天的时间序列：区间内每一天都有点，没有成交的补 0 */
    public MerchantReportVO.Daily daily(Integer days) {
        Range range = resolve(days);
        Map<LocalDate, Map<String, Object>> byDay = new LinkedHashMap<>();
        for (Map<String, Object> row : reportMapper.daily(requireUserId(), range.start(), range.end())) {
            byDay.put(asDate(row.get("day")), row);
        }
        List<MerchantReportVO.DailyPoint> points = new ArrayList<>(range.days());
        LocalDate cursor = range.start().toLocalDate();
        LocalDate last = range.end().toLocalDate().minusDays(1);
        while (!cursor.isAfter(last)) {
            Map<String, Object> row = byDay.get(cursor);
            // 没有成交的那天补 0 而不是缺行：前端画折线时缺一天，会把两段不相邻的日期连成一条直线，
            // 于是"中间三天没生意"看起来像"这三天一直有生意"
            points.add(new MerchantReportVO.DailyPoint(
                    cursor.format(DAY_FORMAT),
                    row == null ? 0L : asLong(row, "paidAmount"),
                    row == null ? 0L : asLong(row, "refundAmount"),
                    row == null ? 0L : asLong(row, "orderCount")));
            cursor = cursor.plusDays(1);
        }
        return new MerchantReportVO.Daily(range.days(), points);
    }

    /**
     * 客单价（分）= 营业额 ÷ 订单数，四舍五入到分。
     *
     * <p><b>为什么不用 {@code double}</b>：{@code (double) paid / count} 在营业额很大时
     * 会先丢精度再取整，而且仓库明令金额不出现浮点。这里用整数加法做四舍五入：
     * {@code (paid + count / 2) / count} 等价于「除以 count 后四舍五入」，全程整数运算。
     *
     * <p>没有订单时返回 <b>0 而不是 null</b>：报表里"这个月没生意"是确定的事实（0），
     * null 会被前端当成"数据没取到"，两者在对账时的处理完全不同。
     */
    private static long average(long paid, long count) {
        if (count <= 0) {
            return 0L;
        }
        return (paid + count / 2) / count;
    }

    /**
     * 校验并算出统计窗口。
     *
     * <p>窗口是<b>左闭右开</b> {@code [今天−days+1 的 00:00, 明天 00:00)}：
     * SQL 用 {@code >= start AND < end} 而不是 {@code BETWEEN}，
     * 这样"今天"天然覆盖到 23:59:59.999，不会因为毫秒精度漏掉当天最后一单。
     *
     * <p>时区取 {@link LocalDate#now()}（服务器本地时区），与 {@code pay_time} 的写入方一致，见 mapper 类注释。
     */
    private static Range resolve(Integer days) {
        int span = days == null ? DEFAULT_DAYS : days;
        if (span < 1) {
            throw new BizException("统计天数必须大于 0");
        }
        if (span > MAX_DAYS) {
            throw new BizException("统计天数最多 " + MAX_DAYS + " 天");
        }
        LocalDate today = LocalDate.now();
        LocalDate startDay = today.minusDays(span - 1L);
        return new Range(startDay.atStartOfDay(), today.plusDays(1).atStartOfDay(), span);
    }

    /** 商家身份只从 UserContext 取：报表是"我的店铺"的报表，userId 永远不是请求参数 */
    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录或登录已过期");
        }
        return userId;
    }

    private static long asLong(Map<String, Object> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value == null) {
            return 0L;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            // 取不到就按 0 处理而不是抛错：报表少一个数字可以重查，整页 500 会让人以为接口挂了。
            // 这条分支正常永远走不到 —— COALESCE + COUNT 保证了聚合列不会是空串
            log.warn("报表聚合列解析失败 key={}, value={}", key, value);
            return 0L;
        }
    }

    /** 商品可能被删除，LEFT JOIN 之后标题是 null；输出空串而不是 null，前端不用再判一次 */
    private static String asTitle(Object value) {
        if (value == null) {
            return "(已下架)";
        }
        String title = String.valueOf(value);
        return title.isEmpty() ? "(已下架)" : title;
    }

    /**
     * 数据库里的 {@code DATE(pay_time)} 取回来可能是 {@link Date}、{@link LocalDate} 或字符串，
     * 取决于驱动版本与 {@code map-underscore-to-camel-case} 之外的 JDBC 参数。
     * 三种都接住：报表的日期对不上是最难被发现的一种错（数字都对，只是错了一天）。
     */
    private static LocalDate asDate(Object value) {
        if (value instanceof LocalDate date) {
            return date;
        }
        if (value instanceof Date date) {
            return date.toLocalDate();
        }
        if (value instanceof LocalDateTime dateTime) {
            return dateTime.toLocalDate();
        }
        return LocalDate.parse(String.valueOf(value).substring(0, 10));
    }

    /** 统计窗口：左闭右开，外加天数（回显给前端） */
    private record Range(LocalDateTime start, LocalDateTime end, int days) {
    }
}
