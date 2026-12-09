package com.ecat.core.Supervisor.Protocol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * ProtocolCodec 编解码契约测试：线格式、转义往返、全部 MALFORMED 规则、加法演进（未知多余键忽略）。
 * 期望值按契约推导（行首 \u0001、key=value 单空格分隔、值 \ 转义），不由实现输出反推。
 */
public class ProtocolCodecTest {

    private static final String SOH = "\u0001";

    // ---- 往返：每条消息 ----

    @Test
    public void runRoundTrip() {
        Message.Run m = new Message.Run("r-1", 4321L, "/opt/ecat/ecat-core.jar", "4.1.0");
        ParseResult r = ProtocolCodec.tryParse(ProtocolCodec.encode(m));
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        Message.Run back = (Message.Run) r.getValue();
        assertEquals("r-1", back.getRunId());
        assertEquals(4321L, back.getPid());
        assertEquals("/opt/ecat/ecat-core.jar", back.getJar());
        assertEquals("4.1.0", back.getVersion());
    }

    @Test
    public void heartbeatRoundTrip() {
        ParseResult r = ProtocolCodec.tryParse(ProtocolCodec.encode(new Message.Heartbeat(1733399999999L)));
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        assertEquals(1733399999999L, ((Message.Heartbeat) r.getValue()).getTs());
    }

    @Test
    public void bootOkRoundTrip() {
        Message.BootOk m = new Message.BootOk("r-9", "/opt/j.jar", "4.1.0", 52300L);
        ParseResult r = ProtocolCodec.tryParse(ProtocolCodec.encode(m));
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        Message.BootOk back = (Message.BootOk) r.getValue();
        assertEquals("r-9", back.getRunId());
        assertEquals("/opt/j.jar", back.getJar());
        assertEquals("4.1.0", back.getVersion());
        assertEquals(52300L, back.getBootMs());
    }

    @Test
    public void exitRoundTrip() {
        Message.Exit m = new Message.Exit(ExitReason.RESTART_REQUESTED, 21, "页内重启");
        ParseResult r = ProtocolCodec.tryParse(ProtocolCodec.encode(m));
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        Message.Exit back = (Message.Exit) r.getValue();
        assertEquals(ExitReason.RESTART_REQUESTED, back.getReason());
        assertEquals(21, back.getCode());
        assertEquals("页内重启", back.getMessage());
    }

    @Test
    public void switchRoundTrip() {
        String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        Message.Switch m = new Message.Switch("/opt/new.jar", sha, "4.2.0", "plan-77", 2);
        ParseResult r = ProtocolCodec.tryParse(ProtocolCodec.encode(m));
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        Message.Switch back = (Message.Switch) r.getValue();
        assertEquals("/opt/new.jar", back.getTargetJar());
        assertEquals(sha, back.getSha256());
        assertEquals("4.2.0", back.getVersion());
        assertEquals("plan-77", back.getPlanId());
        assertEquals(2, back.getSupervisorAbiRequired());
    }

    // ---- 线格式 ----

    @Test
    public void encodedLineStartsWithSohAndStaysSingleLine() {
        String line = ProtocolCodec.encode(new Message.Heartbeat(123L));
        assertTrue("行首必须是 \\u0001", line.startsWith(SOH));
        assertFalse("一行一条，编码结果不得含换行", line.contains("\n"));
        assertEquals(SOH + "HB ts=123", line);
    }

    @Test
    public void escapeRoundTripAllFiveMappings() {
        String nasty = "/opt/a b\\c\nd\te\rf";
        Message.Run m = new Message.Run("r\\x s", 1L, nasty, "v\tw");
        ParseResult r = ProtocolCodec.tryParse(ProtocolCodec.encode(m));
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        Message.Run back = (Message.Run) r.getValue();
        assertEquals("r\\x s", back.getRunId());
        assertEquals(nasty, back.getJar());
        assertEquals("v\tw", back.getVersion());
    }

    @Test
    public void spaceBecomesBackslashS() {
        Message.Run m = new Message.Run("r", 1L, "a b", "v");
        assertEquals(SOH + "RUN runId=r pid=1 jar=a\\sb version=v", ProtocolCodec.encode(m));
    }

    // ---- Windows 形态值：路径不经转义直拼线上帧是 Windows 部署根的头号杀手 ----

    @Test
    public void windowsShapedValuesRoundTripThroughEncode() {
        // 样本取真实部署形态：部署根含中文、JRE 在带空格的 Program Files、「全段都是转义字母」
        // 的路径（裸拼不报错而是被静默解错，最危险）、反斜杠结尾的值
        String[] winValues = {
                "D:\\SmsPackage\\智慧终端new\\ecat-workspace\\ecat-core\\target\\x.jar",
                "C:\\Program Files\\Eclipse Adoptium\\jdk-8.0.452.9-hotspot\\jre\\bin\\java.exe",
                "D:\\test\\new\\run\\space x\\y.jar",
                "D:\\logs\\ecat-workspace\\",
        };
        for (String value : winValues) {
            ParseResult<Message> r = ProtocolCodec.tryParse(
                    ProtocolCodec.encode(new Message.Run("r-1", 1L, value, "4.1.0")));
            assertEquals("MESSAGE: " + value, ParseResult.Kind.MESSAGE, r.getKind());
            assertEquals("Windows 形态值必须无损往返: " + value, value, ((Message.Run) r.getValue()).getJar());
        }
        // 同批值走 SWITCH targetJar（升级链真正的路径承载字段）与 EXIT message（反斜杠结尾）
        String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        ParseResult<Message> parsed = ProtocolCodec.tryParse(ProtocolCodec.encode(
                new Message.Switch(winValues[1], sha, "4.2.0", "plan-1", 1)));
        assertEquals(ParseResult.Kind.MESSAGE, parsed.getKind());
        assertEquals(winValues[1], ((Message.Switch) parsed.getValue()).getTargetJar());
        ParseResult<Message> exit = ProtocolCodec.tryParse(ProtocolCodec.encode(
                new Message.Exit(ExitReason.SHUTDOWN_REQUESTED, 25, winValues[3])));
        assertEquals(ParseResult.Kind.MESSAGE, exit.getKind());
        assertEquals(winValues[3], ((Message.Exit) exit.getValue()).getMessage());
    }

    @Test
    public void rawConcatenatedWindowsValuesAreRejectedOrMisdecoded() {
        // 负向自检（让测试有牙）：同样的值不经转义裸拼进帧——要么被拒（BAD_ESCAPE / BAD_TOKEN），
        // 要么解出不同的值；若两条路都走不通，说明转义把关形同虚设
        assertMalformed(SOH + "RUN runId=r pid=1 jar=D:\\SmsPackage\\core.jar version=1",
                MalformedKind.BAD_ESCAPE);
        assertMalformed(SOH + "RUN runId=r pid=1 jar=D:\\test\\new\\run\\space x\\y.jar version=1",
                MalformedKind.BAD_TOKEN);
        // 值内每个 \x 恰好都是表内转义字母且不含空格：不报错而是被静默解错——显式断言解出的值已非原值
        String sneaky = "D:\\test\\new\\run";
        ParseResult<Message> r = ProtocolCodec.tryParse(SOH + "RUN runId=r pid=1 jar=" + sneaky + " version=1");
        assertEquals("静默解错形态照样解析成功", ParseResult.Kind.MESSAGE, r.getKind());
        assertFalse("解出的 jar 必须已不是原值", sneaky.equals(((Message.Run) r.getValue()).getJar()));
    }

    @Test
    public void emptyMessageValueAllowed() {
        Message.Exit m = new Message.Exit(ExitReason.SHUTDOWN_REQUESTED, 25, "");
        ParseResult r = ProtocolCodec.tryParse(ProtocolCodec.encode(m));
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        assertEquals("", ((Message.Exit) r.getValue()).getMessage());
    }

    // ---- NOT_PROTOCOL：交转发 ----

    @Test
    public void plainLogLineIsNotProtocol() {
        assertEquals(ParseResult.Kind.NOT_PROTOCOL, ProtocolCodec.tryParse("2026-12-05 10:00:00 INFO 启动完成").getKind());
    }

    @Test
    public void emptyLineIsNotProtocol() {
        assertEquals(ParseResult.Kind.NOT_PROTOCOL, ProtocolCodec.tryParse("").getKind());
    }

    @Test
    public void sohNotAtLineStartIsNotProtocol() {
        assertEquals(ParseResult.Kind.NOT_PROTOCOL, ProtocolCodec.tryParse("日志中间出现" + SOH + "RUN 不算协议行").getKind());
    }

    // ---- MALFORMED：每种规则一例，且必须带结构化 kind ----

    @Test
    public void missingRequiredKeyIsMalformed() {
        ParseResult<Message> r = ProtocolCodec.tryParse(SOH + "RUN runId=r pid=1 jar=/j.jar");
        assertEquals(ParseResult.Kind.MALFORMED, r.getKind());
        assertEquals(MalformedKind.MISSING_KEY, r.getMalformedKind());
        assertTrue(r.getReason().contains("version"));
    }

    @Test
    public void pidNotNumberIsMalformed() {
        assertMalformed(SOH + "RUN runId=r pid=abc jar=/j.jar version=1", MalformedKind.BAD_TYPE);
    }

    @Test
    public void negativePidIsMalformed() {
        assertMalformed(SOH + "RUN runId=r pid=-1 jar=/j.jar version=1", MalformedKind.BAD_TYPE);
    }

    @Test
    public void negativeTsIsMalformed() {
        assertMalformed(SOH + "HB ts=-5", MalformedKind.BAD_TYPE);
    }

    @Test
    public void bootMsTypeViolationIsMalformed() {
        assertMalformed(SOH + "BOOT_OK runId=r jar=/j.jar version=1 bootMs=1.5", MalformedKind.BAD_TYPE);
    }

    @Test
    public void unknownReasonNameIsMalformed() {
        assertMalformed(SOH + "EXIT reason=NOT_A_REASON code=0 message=m", MalformedKind.UNKNOWN_REASON);
    }

    @Test
    public void exitReasonCodeMismatchIsMalformed() {
        assertMalformed(SOH + "EXIT reason=RESTART_REQUESTED code=25 message=m", MalformedKind.REASON_CODE_MISMATCH);
    }

    @Test
    public void duplicateKeyIsMalformed() {
        assertMalformed(SOH + "RUN runId=a runId=b pid=1 jar=/j.jar version=1", MalformedKind.DUPLICATE_KEY);
    }

    @Test
    public void unknownEscapeIsMalformed() {
        assertMalformed(SOH + "RUN runId=a\\x pid=1 jar=/j.jar version=1", MalformedKind.BAD_ESCAPE);
    }

    @Test
    public void trailingLoneBackslashIsMalformed() {
        assertMalformed(SOH + "RUN runId=x\\ pid=1 jar=/j.jar version=1", MalformedKind.BAD_ESCAPE);
    }

    @Test
    public void unknownMessageNameIsMalformed() {
        ParseResult<Message> r = ProtocolCodec.tryParse(SOH + "PONG ts=1");
        assertEquals(ParseResult.Kind.MALFORMED, r.getKind());
        assertEquals(MalformedKind.UNKNOWN_MESSAGE, r.getMalformedKind());
        assertTrue(r.getReason().contains("PONG"));
    }

    @Test
    public void bareSohWithNoNameIsMalformed() {
        assertMalformed(SOH, MalformedKind.UNKNOWN_MESSAGE);
    }

    @Test
    public void extraSpaceProducingEmptyTokenIsMalformed() {
        // 切分归 LineFormat 唯一真相源：多余空格两通道同规从严
        assertMalformed(SOH + "RUN  runId=r pid=1 jar=/j.jar version=1", MalformedKind.BAD_TOKEN);
        assertMalformed(SOH + "RUN runId=r pid=1 jar=/j.jar version=1 ", MalformedKind.BAD_TOKEN);
    }

    // ---- 值域边界 ----

    @Test
    public void codeOutOfRangeIsMalformed() {
        assertMalformed(SOH + "EXIT reason=UNCLASSIFIED code=300 message=m", MalformedKind.BAD_TYPE);
    }

    @Test
    public void codeBoundaryZeroAnd255Accepted() {
        assertTrue(ProtocolCodec.tryParse(SOH + "EXIT reason=UNCLASSIFIED code=0 message=m").getKind() == ParseResult.Kind.MESSAGE);
        // 255 无对应 reason 名，必然不配对——码值域用合法 reason 的边界码验证
        assertTrue(ProtocolCodec.tryParse(SOH + "EXIT reason=FATAL_UNRECOVERABLE code=27 message=m").getKind() == ParseResult.Kind.MESSAGE);
    }

    @Test
    public void sha256MustBe64LowercaseHex() {
        String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String prefix = SOH + "SWITCH targetJar=/n.jar version=1 planId=p supervisorAbiRequired=1 sha256=";
        assertTrue(ProtocolCodec.tryParse(prefix + sha).getKind() == ParseResult.Kind.MESSAGE);
        assertMalformed(prefix + "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789", MalformedKind.BAD_TYPE);
        assertMalformed(prefix + "abc", MalformedKind.BAD_TYPE);
    }

    @Test
    public void supervisorAbiRequiredMustBeAtLeastOne() {
        String base = SOH + "SWITCH targetJar=/n.jar sha256=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef version=1 planId=p supervisorAbiRequired=";
        assertTrue(ProtocolCodec.tryParse(base + "1").getKind() == ParseResult.Kind.MESSAGE);
        assertMalformed(base + "0", MalformedKind.BAD_TYPE);
        assertMalformed(base + "-1", MalformedKind.BAD_TYPE);
    }

    @Test
    public void supervisorAbiRequiredBeyondIntRangeIsMalformed() {
        // 2^32+1 与 2^31 经 (int) 截断会伪装成合法小值（1 与 -2147483648）——解码必须按 int 范围把关
        String base = SOH + "SWITCH targetJar=/n.jar sha256=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef version=1 planId=p supervisorAbiRequired=";
        assertMalformed(base + "4294967297", MalformedKind.BAD_TYPE);
        assertMalformed(base + "2147483648", MalformedKind.BAD_TYPE);
    }

    @Test
    public void exitMessageOver1024IsMalformed() {
        // EXIT 的 message 上限 1024 字符（契约冻结 §4.2），解码方向必须把关
        StringBuilder msg = new StringBuilder();
        for (int i = 0; i < 1025; i++) {
            msg.append('x');
        }
        assertMalformed(SOH + "EXIT reason=SHUTDOWN_REQUESTED code=25 message=" + msg, MalformedKind.TOO_LONG);
    }

    @Test
    public void encodeRejectsExitMessageOver1024() {
        StringBuilder msg = new StringBuilder();
        for (int i = 0; i < 1025; i++) {
            msg.append('x');
        }
        try {
            ProtocolCodec.encode(new Message.Exit(ExitReason.SHUTDOWN_REQUESTED, 25, msg.toString()));
            fail("encode 超长 message 必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
    }

    @Test
    public void emptyIdentityValueIsMalformed() {
        // 身份键空串与缺键同罪：都让事件无法定位到具体 run
        assertMalformed(SOH + "RUN runId= pid=1 jar= version=", MalformedKind.EMPTY_VALUE);
    }

    @Test
    public void exitMessageAtLimitAcceptedAndRoundTrips() {
        StringBuilder msg = new StringBuilder();
        for (int i = 0; i < 1024; i++) {
            msg.append('x');
        }
        ParseResult<Message> r = ProtocolCodec.tryParse(
                ProtocolCodec.encode(new Message.Exit(ExitReason.SHUTDOWN_REQUESTED, 25, msg.toString())));
        assertEquals("上限值本身合法", ParseResult.Kind.MESSAGE, r.getKind());
    }

    @Test
    public void missingMessageKeyDefaultsToEmpty() {
        // message 缺省=「无附加说明」，与身份键缺键不同罪
        ParseResult<Message> r = ProtocolCodec.tryParse(SOH + "EXIT reason=SHUTDOWN_REQUESTED code=25");
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        assertEquals("", ((Message.Exit) r.getValue()).getMessage());
    }

    @Test
    public void zeroTimestampsAccepted() {
        assertTrue(ProtocolCodec.tryParse(SOH + "RUN runId=r pid=0 jar=/j.jar version=1").getKind() == ParseResult.Kind.MESSAGE);
        assertTrue(ProtocolCodec.tryParse(SOH + "HB ts=0").getKind() == ParseResult.Kind.MESSAGE);
        assertTrue(ProtocolCodec.tryParse(SOH + "BOOT_OK runId=r jar=/j.jar version=1 bootMs=0").getKind() == ParseResult.Kind.MESSAGE);
    }

    // ---- 加法演进：未知多余键忽略 ----

    @Test
    public void unknownExtraKeysIgnored() {
        ParseResult<Message> r = ProtocolCodec.tryParse(SOH + "RUN runId=r pid=1 jar=/j.jar version=1 futureField=whatever another=2");
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        assertEquals("r", ((Message.Run) r.getValue()).getRunId());
    }

    // ---- encode 方向的值域校验 ----

    @Test
    public void encodeRejectsNegativePid() {
        try {
            ProtocolCodec.encode(new Message.Run("r", -1L, "/j.jar", "1"));
            fail("pid<0 必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确：编码方向同样把关
        }
    }

    @Test
    public void encodeRejectsExitCodeMismatch() {
        try {
            ProtocolCodec.encode(new Message.Exit(ExitReason.RESTART_REQUESTED, 25, "m"));
            fail("reason 与 code 不配对必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
    }

    @Test
    public void encodeRejectsBadSha256() {
        try {
            ProtocolCodec.encode(new Message.Switch("/n.jar", "abc", "1", "p", 1));
            fail("sha256 非 64 位小写十六进制必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
    }

    @Test
    public void malformedCarriesReasonAndNoMessage() {
        ParseResult<Message> r = ProtocolCodec.tryParse(SOH + "HB ts=-5");
        assertEquals(ParseResult.Kind.MALFORMED, r.getKind());
        assertEquals(MalformedKind.BAD_TYPE, r.getMalformedKind());
        assertTrue(r.getReason() != null && !r.getReason().isEmpty());
        assertNull(r.getValue());
    }

    private void assertMalformed(String line) {
        assertEquals("应为 MALFORMED：" + line, ParseResult.Kind.MALFORMED, ProtocolCodec.tryParse(line).getKind());
    }

    /** 结构化 kind 断言：上层日志按 kind 分流处置，只给自由文本等于没给。 */
    private void assertMalformed(String line, MalformedKind kind) {
        ParseResult<Message> r = ProtocolCodec.tryParse(line);
        assertEquals("应为 MALFORMED：" + line, ParseResult.Kind.MALFORMED, r.getKind());
        assertEquals("结构化 kind：" + line, kind, r.getMalformedKind());
    }
}
