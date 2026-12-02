package com.ecat.core.Startup;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 编排纪律：全部检查都跑到、所有不合格一次性汇总（运维一轮修完）、顺序保持、
 * 报告首行英文纯 ASCII、全过才静默返回。用假检查注入，不碰真实环境。
 */
public class StartupPreflightTest {

    /** 可编程的假检查：按名记录是否被调用，按需抛消息。 */
    private static final class FakeCheck implements StartupCheck {
        private final String name;
        private final String failureMessage;
        final List<String> calls;

        FakeCheck(String name, String failureMessage, List<String> calls) {
            this.name = name;
            this.failureMessage = failureMessage;
            this.calls = calls;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void verify() throws StartupEnvironmentException {
            calls.add(name);
            if (failureMessage != null) {
                throw new StartupEnvironmentException(failureMessage);
            }
        }
    }

    @Test
    public void all_pass_returns_silently_in_order() throws StartupEnvironmentException {
        List<String> calls = new ArrayList<>();
        StartupPreflight.run(Arrays.asList(
                new FakeCheck("a", null, calls), new FakeCheck("b", null, calls)));
        assertEquals(Arrays.asList("a", "b"), calls);
    }

    @Test
    public void one_failure_is_reported_with_its_check_name() {
        List<String> calls = new ArrayList<>();
        try {
            StartupPreflight.run(Arrays.asList(
                    new FakeCheck("ok", null, calls), new FakeCheck("bad", "EN fix line\n中文修法", calls)));
            fail("有不合格必须抛");
        } catch (StartupEnvironmentException e) {
            String msg = e.getMessage();
            assertTrue("报告须点出检查名: " + msg, msg.contains("[bad]"));
            assertTrue("报告须带该项消息: " + msg, msg.contains("EN fix line") && msg.contains("中文修法"));
            assertTrue("报告须含不合格项数: " + msg, msg.contains("1 startup environment check(s) failed"));
            assertTrue("首行须为纯 ASCII: " + msg, msg.substring(0, msg.indexOf('\n')).matches("[\\x00-\\x7F]+"));
        }
    }

    @Test
    public void all_failures_are_collected_not_stopped_at_first() {
        List<String> calls = new ArrayList<>();
        try {
            StartupPreflight.run(Arrays.asList(
                    new FakeCheck("first", "fix 1", calls),
                    new FakeCheck("second", "fix 2", calls),
                    new FakeCheck("third", null, calls)));
            fail("两条不合格必须抛");
        } catch (StartupEnvironmentException e) {
            assertEquals("遇到失败不能停，后面的检查照跑", Arrays.asList("first", "second", "third"), calls);
            String msg = e.getMessage();
            assertTrue("两条都要报出: " + msg, msg.contains("[first] fix 1") && msg.contains("[second] fix 2"));
            assertTrue("计数须为 2: " + msg, msg.contains("2 startup environment check(s) failed"));
            assertTrue("顺序须保持: " + msg, msg.indexOf("[first]") < msg.indexOf("[second]"));
        }
    }

    @Test
    public void registered_checks_are_the_real_ones() {
        assertTrue("登记表非空且含路径编码检查", StartupPreflight.checks().stream()
                .anyMatch(c -> c instanceof JvmPathEncodingCheck));
    }
}
