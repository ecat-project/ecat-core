package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

/** BackoffSchedule 退避表测试：第 n 次失败取表[n-1]；越界显式抛异常（不猜测兜底）。 */
public class BackoffScheduleTest {

    @Test
    public void delaysFollowDefaultTable() {
        BackoffSchedule schedule = new BackoffSchedule(new long[] {1000L, 5000L, 15000L});
        assertEquals(1000L, schedule.delayMs(1));
        assertEquals(5000L, schedule.delayMs(2));
        assertEquals(15000L, schedule.delayMs(3));
    }

    @Test
    public void customTable() {
        BackoffSchedule schedule = new BackoffSchedule(new long[] {50L, 80L});
        assertEquals(50L, schedule.delayMs(1));
        assertEquals(80L, schedule.delayMs(2));
    }

    @Test
    public void failureCountBelowOneRejected() {
        BackoffSchedule schedule = new BackoffSchedule(new long[] {1000L});
        try {
            schedule.delayMs(0);
            fail("failureCount=0 必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确：失败数从 1 计
        }
        try {
            schedule.delayMs(-1);
            fail("负失败数必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
    }

    @Test
    public void failureCountBeyondTableRejected() {
        BackoffSchedule schedule = new BackoffSchedule(new long[] {1000L, 5000L, 15000L});
        try {
            schedule.delayMs(4);
            fail("超过退避表长度必须显式抛异常——策略层三振在先，走到这里说明上游错了");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
    }

    @Test
    public void emptyTableRejected() {
        try {
            new BackoffSchedule(new long[0]);
            fail("空退避表必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
        try {
            new BackoffSchedule(null);
            fail("null 退避表必须抛 IllegalArgumentException");
        } catch (NullPointerException | IllegalArgumentException expected) {
            // 契约明确
        }
    }
}
