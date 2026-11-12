package com.trademall.modules.ai.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

/**
 * 内部票据签发器：Java -> Python Agent 的唯一信任凭据。
 *
 * <p>格式 {@code userId.ts.nonce.hexHmacSha256}，签名原文 {@code userId + "\n" + ts + "\n" + nonce}
 * （三段换行连接，末尾没有换行）。Python 侧 {@code app/security/ticket.py} 逐字实现同一算法，
 * 两边任何一处改动都必须同步，否则票据全部 401。
 *
 * <p>secret 为空时只拒绝签发（fail-closed）：绝不签一张空密钥的票，因为空密钥票等于"谁都能伪造"。
 */
@Component
public class InternalTicketSigner {

    /** 允许的时钟偏移（秒）：Python 侧 |now-ts| 超过这个值直接 401。 */
    public static final int MAX_CLOCK_SKEW_SECONDS = 300;

    public static final String HMAC_ALGORITHM = "HmacSHA256";

    public static final String FIELD_SEPARATOR = ".";

    private static final String FIELD_SEPARATOR_REGEX = "\\.";

    private static final int HEX_DIGEST_LENGTH = 64;

    private static final String FIELD_JOINER = "\n";

    private static final String EMPTY_SECRET_MESSAGE = "ai internal-secret 未配置，拒绝签发内部票据";

    private final String secret;

    public InternalTicketSigner(@Value("${trademall.ai.internal-secret:}") String secret) {
        this.secret = secret == null ? "" : secret.trim();
    }

    /** 用当前秒与一次性随机 nonce 签一张票。每次调用 nonce 都不同——nonce 在 Python 侧是一次性的。 */
    public String sign(Long userId) {
        return sign(userId, System.currentTimeMillis() / 1000L, UUID.randomUUID().toString().replace("-", ""));
    }

    /** 显式版本：测试与排查用，允许钉死时间戳与 nonce 复现同一张票。 */
    public String sign(Long userId, long epochSecond, String nonce) {
        if (userId == null) {
            throw new IllegalArgumentException("userId 不能为空，票据必须绑定一个真实用户");
        }
        if (secret.isEmpty()) {
            throw new IllegalStateException(EMPTY_SECRET_MESSAGE);
        }
        String payload = payload(String.valueOf(userId), epochSecond, nonce);
        return userId + FIELD_SEPARATOR + epochSecond + FIELD_SEPARATOR + nonce + FIELD_SEPARATOR + hmacHex(payload);
    }

    /**
     * 自证用校验：格式、userId、时钟窗口、签名长度与常数时间签名比较。
     *
     * <p>Python 侧另有一次 nonce 去重，这里没有状态，所以"同一张票验两次都通过"是预期行为。
     */
    public boolean verify(String ticket, long nowEpochSecond) {
        if (secret.isEmpty() || ticket == null) {
            return false;
        }
        String[] parts = ticket.split(FIELD_SEPARATOR_REGEX, -1);
        if (parts.length != 4) {
            return false;
        }
        String userIdText = parts[0];
        String nonce = parts[2];
        String signature = parts[3];
        if (userIdText.isEmpty() || !userIdText.chars().allMatch(Character::isDigit)) {
            return false;
        }
        long epochSecond;
        try {
            epochSecond = Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            return false;
        }
        if (Math.abs(nowEpochSecond - epochSecond) > MAX_CLOCK_SKEW_SECONDS) {
            return false;
        }
        if (signature.length() != HEX_DIGEST_LENGTH) {
            return false;
        }
        String expected = hmacHex(payload(userIdText, epochSecond, nonce));
        // 常数时间比较：逐字符提前返回会泄露签名前缀，等价于给人一个逐字节爆破的旁路
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8));
    }

    private static String payload(String userIdText, long epochSecond, String nonce) {
        return userIdText + FIELD_JOINER + epochSecond + FIELD_JOINER + nonce;
    }

    private String hmacHex(String payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("内部票据签名失败: " + e.getMessage(), e);
        }
    }
}
