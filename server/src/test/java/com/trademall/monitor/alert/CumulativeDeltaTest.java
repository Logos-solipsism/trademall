package com.trademall.monitor.alert;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CumulativeDeltaTest {

    @Test
    @DisplayName("首次只建基线，返回 empty（调用方据此跳过本轮判定）")
    void firstCallIsBaseline() {
        CumulativeDelta delta = new CumulativeDelta();
        OptionalDouble first = delta.record("r1|count", 100d);
        assertTrue(first.isEmpty(), "首次读到的累计值是基线，不能当窗口增量");
    }

    @Test
    @DisplayName("第二次返回与上一次的差值")
    void secondCallReturnsDelta() {
        CumulativeDelta delta = new CumulativeDelta();
        delta.record("r1|count", 100d);
        OptionalDouble second = delta.record("r1|count", 137d);
        assertTrue(second.isPresent());
        assertEquals(37d, second.getAsDouble(), 1e-9);
    }

    @Test
    @DisplayName("相邻两次相同累计值，增量为 0 而不是 empty")
    void unchangedCumulative() {
        CumulativeDelta delta = new CumulativeDelta();
        delta.record("r1|count", 5d);
        OptionalDouble second = delta.record("r1|count", 5d);
        assertTrue(second.isPresent());
        assertEquals(0d, second.getAsDouble(), 1e-9);
    }

    @Test
    @DisplayName("回绕（后值小于前值）不产出负增量，按 0 处理并重建基线")
    void wraparoundIsNotNegative() {
        CumulativeDelta delta = new CumulativeDelta();
        delta.record("r1|count", 100d);

        OptionalDouble afterReset = delta.record("r1|count", 7d);
        assertTrue(afterReset.isPresent());
        assertEquals(0d, afterReset.getAsDouble(), 1e-9);

        // 基线已重置为 7，下一次从 7 起算
        assertEquals(3d, delta.record("r1|count", 10d).getAsDouble(), 1e-9);
    }

    @Test
    @DisplayName("不同 key 的基线互不干扰")
    void independentKeys() {
        CumulativeDelta delta = new CumulativeDelta();
        delta.record("a", 10d);
        delta.record("b", 500d);

        assertEquals(5d, delta.record("a", 15d).getAsDouble(), 1e-9);
        assertEquals(100d, delta.record("b", 600d).getAsDouble(), 1e-9);
    }

    @Test
    @DisplayName("reset 后重新当作首轮")
    void resetClearsBaselines() {
        CumulativeDelta delta = new CumulativeDelta();
        delta.record("a", 10d);
        delta.reset();
        assertFalse(delta.record("a", 20d).isPresent());
    }

    @Test
    @DisplayName("key 为 null 时返回 empty，不写任何状态")
    void nullKeyIgnored() {
        CumulativeDelta delta = new CumulativeDelta();
        assertTrue(delta.record(null, 10d).isEmpty());
    }
}
