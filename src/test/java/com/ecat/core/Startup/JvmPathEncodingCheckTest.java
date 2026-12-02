package com.ecat.core.Startup;

import org.junit.Test;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 路径编码检查：决策逻辑用注入值测（不依赖本机 locale）；拒绝消息要报出实际编码、给出修法，
 * 且英文行是纯 ASCII（ASCII 控制台上也读得到）。
 */
public class JvmPathEncodingCheckTest {

    @Test
    public void utf8_variants_pass() {
        JvmPathEncodingCheck.verify("UTF-8");
        JvmPathEncodingCheck.verify("utf8");
        JvmPathEncodingCheck.verify("UTF_8");
    }

    @Test
    public void posix_ascii_is_rejected_with_fix_instructions() {
        try {
            JvmPathEncodingCheck.verify("ANSI_X3.4-1968");
            fail("POSIX locale 的 ASCII 路径编码必须拒绝启动");
        } catch (StartupEnvironmentException e) {
            String msg = e.getMessage();
            assertTrue("消息要报出实际编码: " + msg, msg.contains("ANSI_X3.4-1968"));
            assertTrue("消息要给出修法 LANG=C.UTF-8: " + msg, msg.contains("LANG=C.UTF-8"));
            assertTrue("英文行须为纯 ASCII: " + msg,
                    msg.substring(0, msg.indexOf('\n')).matches("[\\x00-\\x7F]+"));
        }
    }

    @Test
    public void legacy_chinese_and_ansi_encodings_are_rejected_too() {
        // GBK/GB18030 能表示中文但表示不了全部 Unicode，Cp1252/Big5 同理——都不合格
        for (String enc : new String[] {"GBK", "GB18030", "Cp1252", "Big5"}) {
            try {
                JvmPathEncodingCheck.verify(enc);
                fail(enc + " 必须拒绝");
            } catch (StartupEnvironmentException expected) {
                // 拒绝即正确
            }
        }
    }

    @Test
    public void missing_property_is_rejected_not_guessed() {
        try {
            JvmPathEncodingCheck.verify(null);
            fail("属性缺失必须拒绝，不能猜成 UTF-8");
        } catch (StartupEnvironmentException expected) {
            // 拒绝即正确
        }
    }

    @Test
    public void check_is_registered_and_named() {
        JvmPathEncodingCheck check = new JvmPathEncodingCheck();
        assertTrue("检查名用于报告定位", check.name().contains("路径编码"));
        assertTrue("须登记进 StartupPreflight", StartupPreflight.checks().stream()
                .anyMatch(c -> c instanceof JvmPathEncodingCheck));
    }

    @Test
    public void live_jvm_passes_the_check() {
        // 本用例在 UTF-8 主机绿；在非 UTF-8 主机上红就是检查要表达的"这台机器不能跑 core"，不是测试缺陷
        new JvmPathEncodingCheck().verify();
        assertTrue(JvmPathEncodingCheck.isPathEncodingUtf8());
    }
}
