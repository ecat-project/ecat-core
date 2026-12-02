package com.ecat.core.Startup;

import org.junit.Test;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 路径编码检查：决策逻辑用注入值测（不依赖本机 locale），且按 OS 分矩阵——Windows 文件 API
 * 全程 UTF-16，路径不经任何字符集，sun.jnu.encoding 是什么都不影响；其他平台才要求 UTF-8。
 * 拒绝消息要报出实际编码、给出修法，且英文行是纯 ASCII（ASCII 控制台上也读得到）。
 */
public class JvmPathEncodingCheckTest {

    private static final String[] NON_UTF8_ENCODINGS = {"GBK", "GB18030", "Cp1252", "Big5", "windows-31j"};

    @Test
    public void utf8_variants_pass_on_every_os() throws StartupEnvironmentException {
        for (String enc : new String[] {"UTF-8", "utf8", "UTF_8"}) {
            JvmPathEncodingCheck.verify(enc, false);
            JvmPathEncodingCheck.verify(enc, true);
        }
    }

    /** Windows：java.io/java.nio 的路径提取走 GetStringChars/UTF-16 直拷，系统调用全是 W 系 API——与系统代码页无关，任何 jnu 值都不能拒绝。 */
    @Test
    public void windows_passes_regardless_of_jnu_encoding() throws StartupEnvironmentException {
        for (String enc : NON_UTF8_ENCODINGS) {
            JvmPathEncodingCheck.verify(enc, true);
        }
        JvmPathEncodingCheck.verify("ANSI_X3.4-1968", true);
        JvmPathEncodingCheck.verify(null, true);
    }

    /** 非 Windows：路径按 sun.jnu.encoding 转字节，非 UTF-8 时非 ASCII 路径会在运行期失败，必须拒绝。 */
    @Test
    public void non_windows_rejects_every_non_utf8_encoding() {
        for (String enc : NON_UTF8_ENCODINGS) {
            // GBK/GB18030 能表示中文但表示不了全部 Unicode，Cp1252/Big5/windows-31j 同理——都不合格
            try {
                JvmPathEncodingCheck.verify(enc, false);
                fail(enc + " 在非 Windows 平台必须拒绝");
            } catch (StartupEnvironmentException expected) {
                // 拒绝即正确
            }
        }
    }

    @Test
    public void posix_ascii_is_rejected_with_fix_instructions() {
        try {
            JvmPathEncodingCheck.verify("ANSI_X3.4-1968", false);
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
    public void missing_property_is_rejected_on_non_windows_not_guessed() {
        try {
            JvmPathEncodingCheck.verify(null, false);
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
    public void live_jvm_passes_the_check_and_can_handle_non_ascii_paths() throws StartupEnvironmentException {
        // 本用例在任何 Windows 主机与非 Windows 的 UTF-8 主机上绿；在非 Windows 的非 UTF-8 主机上红
        // 就是检查要表达的"这台机器不能跑 core"，不是测试缺陷
        new JvmPathEncodingCheck().verify();
        assertTrue(JvmPathEncodingCheck.canHandleNonAsciiPaths());
    }
}
