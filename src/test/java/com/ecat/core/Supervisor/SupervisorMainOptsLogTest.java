package com.ecat.core.Supervisor;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * SupervisorMain 选项来源日志契约测试：三档文案与级别（FILE N>0=INFO、FILE N=0 与
 * DEFAULT=WARN、DIRECT=装配错误即抛）与打码规则（-X 开头且不含空白的原样、其余含 = 遮值）。
 * 规格经包级六参 {@code of(…)} 构造——它是工厂与日志单测共用的唯一装配点；日志经
 * {@link SupervisorLog#setOutput} 捕获，不起真进程。
 */
public class SupervisorMainOptsLogTest {

    private final ByteArrayOutputStream logCapture = new ByteArrayOutputStream();

    @Before
    public void injectLogOutput() throws UnsupportedEncodingException {
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));
    }

    @After
    public void restoreLogOutput() {
        SupervisorLog.setOutput(null);
    }

    @Test
    public void fileSourceWithItemsAnnouncesInfoWithMaskedList() throws UnsupportedEncodingException {
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Arrays.asList("-Xmx768m", "-Dk=secret"), Collections.<String>emptyList(),
                CoreLaunchSpec.OptsSource.FILE, "/deploy/core-java.opts");
        SupervisorMain.announceJvmOptions(spec);
        String line = logs();
        assertTrue("来源行必须是 INFO 级别: " + line, line.contains("INFO"));
        assertTrue("必须写明来源路径: " + line,
                line.contains("core JVM 选项来源=文件 /deploy/core-java.opts"));
        assertTrue("必须写明项数: " + line, line.contains("共 2 项"));
        assertTrue("-X 项必须原样可见（排障最常看的内存参数）: " + line, line.contains("-Xmx768m"));
        assertTrue("含 = 的项必须遮值: " + line, line.contains("-Dk=***"));
        assertFalse("值不得进日志: " + line, line.contains("secret"));
    }

    @Test
    public void fileSourceEmptyAnnouncesWarnAboutEmptyFile() throws UnsupportedEncodingException {
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Collections.<String>emptyList(), Collections.<String>emptyList(),
                CoreLaunchSpec.OptsSource.FILE, "/deploy/core-java.opts");
        SupervisorMain.announceJvmOptions(spec);
        String line = logs();
        assertTrue("文件为空必须是 WARN（更像手误而非有意）: " + line, line.contains("WARN"));
        assertTrue(line, line.contains("core JVM 选项文件为空: /deploy/core-java.opts"));
        assertTrue("必须提示以 JVM 默认参数启动: " + line, line.contains("JVM 默认参数"));
    }

    @Test
    public void defaultSourceAnnouncesWarnWithGuidance() throws UnsupportedEncodingException {
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Collections.<String>emptyList(), Collections.<String>emptyList(),
                CoreLaunchSpec.OptsSource.DEFAULT, "/deploy/core-java.opts");
        SupervisorMain.announceJvmOptions(spec);
        String line = logs();
        assertTrue("缺省无文件必须是 WARN 提醒: " + line, line.contains("WARN"));
        assertTrue("必须写明去哪建文件: " + line,
                line.contains("未找到 core JVM 选项文件 /deploy/core-java.opts"));
        assertTrue("必须提醒 -jar 之前的参数只作用于 supervisor: " + line,
                line.contains("不会传给 core"));
    }

    @Test
    public void directSourceIsAssemblyError() {
        // DIRECT 是测试缝形态，生产装配（经工厂打上 FILE/DEFAULT）不可达：
        // 遇到即抛——装配错误显式暴露，不静默跳过
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Arrays.asList("-Xmx16m"), Collections.<String>emptyList());
        try {
            SupervisorMain.announceJvmOptions(spec);
            fail("DIRECT 规格进入起核装配必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("异常必须说明是装配错误: " + expected.getMessage(),
                    expected.getMessage().contains("DIRECT"));
        }
    }

    @Test
    public void maskedViewKeepsMemoryFlagsAndHidesValues() throws UnsupportedEncodingException {
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Arrays.asList(
                        "-Xmx768m",
                        "-XX:MaxMetaspaceSize=96m",
                        "-Dk=v",
                        "-Dflag",
                        "-javaagent:/a.jar=tok",
                        "-XX:OnError=kill -9 %p",
                        "-Xmx512m -Dp=x"),
                Collections.<String>emptyList(),
                CoreLaunchSpec.OptsSource.FILE, "/deploy/core-java.opts");
        SupervisorMain.announceJvmOptions(spec);
        String line = logs();
        assertTrue(line, line.contains("-Xmx768m"));
        assertTrue("-XX: 内存参数（不含空白）必须原样: " + line, line.contains("-XX:MaxMetaspaceSize=96m"));
        assertTrue(line, line.contains("-Dk=***"));
        assertTrue("不含 = 的旗标项必须原样: " + line, line.contains("-Dflag"));
        assertTrue("agentlib 类的口令面必须遮值: " + line, line.contains("-javaagent:/a.jar=***"));
        assertFalse(line, line.contains("tok"));
        assertTrue("带空格命令串必须遮值: " + line, line.contains("-XX:OnError=***"));
        assertFalse(line, line.contains("kill -9"));
        assertTrue("一行多选项只遮值不整行原样: " + line, line.contains("-Xmx512m -Dp=***"));
    }

    @Test
    public void specToStringHidesOptionValues() {
        // toString 也可能进日志（异常消息 / 摘要行）：打码覆盖范围与事件行一致
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Arrays.asList("-Xmx16m", "-Ddb.password=hunter2"), Collections.<String>emptyList(),
                CoreLaunchSpec.OptsSource.FILE, "/deploy/core-java.opts");
        String text = spec.toString();
        assertTrue(text, text.contains("-Ddb.password=***"));
        assertFalse("口令不得出现在 toString: " + text, text.contains("hunter2"));
    }

    private String logs() throws UnsupportedEncodingException {
        return logCapture.toString(StandardCharsets.UTF_8.name());
    }
}
