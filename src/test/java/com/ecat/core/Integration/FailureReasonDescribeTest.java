package com.ecat.core.Integration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 失败账里「异常自身」描述的契约（2026-11-29 全新安装实测缺陷：依赖宿主缺席的集成落账
 * 「exception=java.lang.NullPointerException, reason=null」，读账的人无从下手）：
 * 有消息时格式与既有逐字一致；消息为空写 (无消息) 并带抛出点（异常自身栈顶帧）；
 * 超长消息先封顶给根因链留预算。根因链的空消息层不在此单测——走
 * {@link RegisteredStartupFailureMigrationTest} 的真实 boot 路径取证。
 */
public class FailureReasonDescribeTest {

    @Test
    public void nullMessage_namesMissingMessageAndThrowOrigin() {
        String text = IntegrationManager.describeException(thrownNpe());

        assertTrue(text, text.startsWith("exception=java.lang.NullPointerException, reason=(无消息), at "));
        assertTrue("抛出点须指向真正构造异常的方法与源文件: " + text,
                text.contains(".thrownNpe(FailureReasonDescribeTest.java:"));
    }

    /** 有消息：与既有格式逐字一致，不多出抛出点（onStart 路径外层异常的抛出点永远是框架包装行，纯噪音）。 */
    @Test
    public void messagePresent_keepsExactLegacyFormat() {
        assertEquals("exception=java.lang.IllegalStateException, reason=嵌套应用启动失败",
                IntegrationManager.describeException(new IllegalStateException("嵌套应用启动失败")));
    }

    @Test
    public void noStackTrace_saysUnknownOrigin() {
        NullPointerException noStack = new NullPointerException();
        noStack.setStackTrace(new StackTraceElement[0]);

        assertEquals("exception=java.lang.NullPointerException, reason=(无消息), at unknown",
                IntegrationManager.describeException(noStack));
    }

    /** 动态生成类（代理等）的帧没有源文件名：不得拼出 (null:-1)。 */
    @Test
    public void frameWithoutSourceFile_namesUnknownSource() {
        NullPointerException proxyFrame = new NullPointerException();
        proxyFrame.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("com.ecat.proxy.Generated", "onInit", null, -1) });

        assertEquals("exception=java.lang.NullPointerException, reason=(无消息), "
                        + "at com.ecat.proxy.Generated.onInit(未知源文件)",
                IntegrationManager.describeException(proxyFrame));
    }

    /** HTTP 库常把整页响应塞进 message：消息先封顶并带既有标记，其后的根因链才有预算留下。 */
    @Test
    public void longMessage_isCappedWithMarker() {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            huge.append("<html><body>server error</body></html>");
        }
        String text = IntegrationManager.describeException(new IllegalStateException(huge.toString()));

        int reasonAt = text.indexOf(", reason=");
        assertTrue(text, text.endsWith("…(已截断)"));
        assertTrue("消息须封顶在 300 字内，实际=" + (text.length() - reasonAt - ", reason=".length()),
                text.length() - reasonAt - ", reason=".length() <= 300);
    }

    private static NullPointerException thrownNpe() {
        return new NullPointerException();
    }
}
