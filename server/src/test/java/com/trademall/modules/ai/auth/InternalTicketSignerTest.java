package com.trademall.modules.ai.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 票据签名器：与 Python 侧 {@code app/security/ticket.py} 必须逐字一致。
 *
 * <p>下面那条固定向量是这套协议的"锁"——它不是 Java 自己算完再自己抄回来的，
 * 而是 Python 侧 {@code hmac.new(b"test-secret", b"7\n1794458000\nabc", sha256).hexdigest()}
 * 独立算出的结果。谁改了签名字符串的拼法，这条测试第一个红。
 */
class InternalTicketSignerTest {

    /** Python 侧算出的跨语言固定向量，改了签名字符串拼法这条就会失败。 */
    private static final String PYTHON_EXPECTED = "1d8af6e0377cadba96db8078ee291c3721d5185f11b114083efde6a4280c295f";

    private static final long FIXED_TS = 1794458000L;

    private final InternalTicketSigner signer = new InternalTicketSigner("test-secret");

    @Test
    @DisplayName("跨语言固定向量：secret=test-secret, userId=7, ts=1794458000, nonce=abc -> Python 同一结果")
    void matchesPythonFixedVector() {
        String ticket = signer.sign(7L, FIXED_TS, "abc");
        assertEquals("7." + FIXED_TS + ".abc." + PYTHON_EXPECTED, ticket,
                "签名字符串必须与 Python 一致：userId、ts、nonce 三段换行连接，末尾没有换行");
        assertEquals(PYTHON_EXPECTED, ticket.substring(ticket.lastIndexOf('.') + 1),
                "签名段必须逐字等于 Python 算出的 hex");
    }

    @Test
    @DisplayName("同输入同输出：签名是确定性的，不含随机量")
    void sameInputSameOutput() {
        assertEquals(signer.sign(7L, FIXED_TS, "abc"), signer.sign(7L, FIXED_TS, "abc"));
    }

    @Test
    @DisplayName("自签自验：签出的票能被 verify 通过")
    void signedTicketVerifies() {
        String ticket = signer.sign(7L, FIXED_TS, "abc");
        assertTrue(signer.verify(ticket, FIXED_TS));
    }

    @Test
    @DisplayName("时钟窗口：+300 秒仍通过，+301 秒拒绝")
    void clockSkewBoundary() {
        String ticket = signer.sign(7L, FIXED_TS, "abc");
        assertTrue(signer.verify(ticket, FIXED_TS + InternalTicketSigner.MAX_CLOCK_SKEW_SECONDS),
                "+300 秒是允许边界，必须通过");
        assertFalse(signer.verify(ticket, FIXED_TS + InternalTicketSigner.MAX_CLOCK_SKEW_SECONDS + 1),
                "+301 秒必须拒绝，否则等于把票据有效期无限延长");
    }

    @Test
    @DisplayName("改一位签名即失败：验签不是前缀比较")
    void tamperedSignatureRejected() {
        String ticket = signer.sign(7L, FIXED_TS, "abc");
        char last = ticket.charAt(ticket.length() - 1);
        String tampered = ticket.substring(0, ticket.length() - 1) + (last == 'f' ? '0' : 'f');
        assertFalse(signer.verify(tampered, FIXED_TS));
    }

    @Test
    @DisplayName("改 userId 即失败：身份与签名绑定，不能只换第一段")
    void tamperedUserIdRejected() {
        String ticket = signer.sign(7L, FIXED_TS, "abc");
        String forged = "8" + ticket.substring(1);
        assertFalse(signer.verify(forged, FIXED_TS));
    }

    @Test
    @DisplayName("secret 为空：sign 抛 IllegalStateException，绝不签空密钥票")
    void emptySecretRefusesToSign() {
        InternalTicketSigner blank = new InternalTicketSigner("   ");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> blank.sign(7L));
        assertTrue(e.getMessage().contains("internal-secret"), "错误信息要点出缺的是哪个配置项");
    }

    @Test
    @DisplayName("secret 为空：verify 一律 false（fail-closed，不是放行）")
    void emptySecretRefusesToVerify() {
        assertFalse(new InternalTicketSigner("").verify(signer.sign(7L, FIXED_TS, "abc"), FIXED_TS));
    }

    @Test
    @DisplayName("格式非法（段数不对/签名长度不对）一律 false，不抛异常")
    void malformedTicketsRejected() {
        assertFalse(signer.verify("7.1794458000.abc", FIXED_TS));
        assertFalse(signer.verify("7.1794458000.abc.deadbeef", FIXED_TS));
        assertFalse(signer.verify(null, FIXED_TS));
        assertFalse(signer.verify("x.1794458000.abc." + PYTHON_EXPECTED, FIXED_TS));
    }

    @Test
    @DisplayName("sign(userId) 每次生成新 nonce：Python 侧 nonce 一次性，复用就 401")
    void signGeneratesFreshNonceEachCall() {
        String first = signer.sign(7L);
        String second = signer.sign(7L);
        assertFalse(first.equals(second), "两次签发必须是两张不同的票");
        assertTrue(signer.verify(first, Long.parseLong(first.split("\\.")[1])));
        assertTrue(signer.verify(second, Long.parseLong(second.split("\\.")[1])));
    }
}
