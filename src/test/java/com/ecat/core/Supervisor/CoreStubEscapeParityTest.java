package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Supervisor.Protocol.Message;
import com.ecat.core.Supervisor.Protocol.ParseResult;
import com.ecat.core.Supervisor.Protocol.ProtocolCodec;

/**
 * CoreStub 协议侧契约测试：①四个真实构帧方法（CoreStub.main 同调的 runLine / bootOkLine /
 * switchLine / exitLine）与生产编码器对拍——字节一致且解得回原值；锁真实拼帧点是关键：
 * 测试里另手拼一份的话，日后删掉任意 escape() Linux 照样全绿、到 Windows 才炸。
 * ②switch 载荷解析对 Windows 形态字段（盘符冒号、空格、中文）的保真。
 * 桩单类打瘦 jar 不得 import 主代码，转义表自持一份，两表各自演化会在 Windows 路径上翻车
 * （帧被拒或整段静默解错）。
 */
public class CoreStubEscapeParityTest {

    private static final String SOH = "\u0001";
    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    public void stubFrameLinesMatchProductionEncoding() {
        for (String value : parityValues()) {
            assertEquals("RUN 帧与生产编码逐字节一致: " + value,
                    SOH + CoreStub.runLine("run-1", 1L, value, "1"),
                    ProtocolCodec.encode(new Message.Run("run-1", 1L, value, "1")));
            assertEquals("BOOT_OK 帧与生产编码逐字节一致: " + value,
                    SOH + CoreStub.bootOkLine("run-1", value, "1", 5L),
                    ProtocolCodec.encode(new Message.BootOk("run-1", value, "1", 5L)));
            assertEquals("SWITCH 帧与生产编码逐字节一致: " + value,
                    SOH + CoreStub.switchLine(value, SHA, "1", "plan-1", "1"),
                    ProtocolCodec.encode(new Message.Switch(value, SHA, "1", "plan-1", 1)));
            assertEquals("EXIT 帧与生产编码逐字节一致: " + value,
                    SOH + CoreStub.exitLine("SHUTDOWN_REQUESTED", 25, value),
                    ProtocolCodec.encode(new Message.Exit(ExitReason.SHUTDOWN_REQUESTED, 25, value)));
        }
    }

    @Test
    public void stubFrameLinesParseBackToOriginalValues() {
        for (String value : parityValues()) {
            assertEquals("RUN jar 解回原值: " + value, value,
                    ((Message.Run) parsed(SOH + CoreStub.runLine("run-1", 1L, value, "1"), value)).getJar());
            assertEquals("BOOT_OK jar 解回原值: " + value, value,
                    ((Message.BootOk) parsed(SOH + CoreStub.bootOkLine("run-1", value, "1", 5L), value)).getJar());
            assertEquals("SWITCH targetJar 解回原值: " + value, value,
                    ((Message.Switch) parsed(SOH + CoreStub.switchLine(value, SHA, "1", "plan-1", "1"), value)).getTargetJar());
            assertEquals("EXIT message 解回原值: " + value, value,
                    ((Message.Exit) parsed(SOH + CoreStub.exitLine("SHUTDOWN_REQUESTED", 25, value), value)).getMessage());
        }
    }

    @Test
    public void switchPayloadParsesWindowsShapedFieldsVerbatim() {
        // 解析层对盘符冒号、空格、中文原样保真：分隔符 | 是 Windows 文件名禁用字符，不会撞上路径内容；
        // 原冒号分隔在真 Windows 上被盘符冒号错位且切完仍 6 段、长度校验拦不住（静默坏字段）。
        // 界线说明：本断言只覆盖桩的参数解析层；argv 透传链（sun.java.command 空格平化 →
        // CoreLaunchSpec.resolveCoreArgs 按空格拆）对「含空格的独立参数」本就不保真，是生产既有行为。
        String[] payload = CoreStub.parseSwitchPayload(
                "switch:C:\\Program Files\\scene\\plan-1.invalidated"
                        + "|D:\\SmsPackage\\智慧终端new\\stub v2.jar"
                        + "|" + SHA
                        + "|2.0.0|plan-1|1");
        assertEquals("标记文件路径原样", "C:\\Program Files\\scene\\plan-1.invalidated", payload[0]);
        assertEquals("targetJar 原样", "D:\\SmsPackage\\智慧终端new\\stub v2.jar", payload[1]);
        assertEquals("sha256 原样", SHA, payload[2]);
        assertEquals("version 原样", "2.0.0", payload[3]);
        assertEquals("planId 原样", "plan-1", payload[4]);
        assertEquals("requiredAbi 原样", "1", payload[5]);
    }

    /** 构帧行必须可解析为 MESSAGE，返回解出的消息对象（cast 收敛在唯一入口）。 */
    private static Message parsed(String line, String value) {
        ParseResult<Message> r = ProtocolCodec.tryParse(line);
        assertEquals("桩构帧必须可解析: " + value, ParseResult.Kind.MESSAGE, r.getKind());
        return r.getValue();
    }

    /** 对拍样本：可打印 ASCII 全表（空格、反斜杠、引号、竖线、等号全含）+ 五条转义映射合成值
     *  + Windows 真实部署形态（中日韩路径、带空格路径、转义字母段路径、反斜杠结尾）。 */
    private static String[] parityValues() {
        StringBuilder printable = new StringBuilder();
        for (int c = 0x20; c <= 0x7E; c++) {
            printable.append((char) c);
        }
        return new String[] {
                printable.toString(),
                "a b\\c\nd\te\rf",
                "D:\\SmsPackage\\智慧终端new\\テスト\\테스트\\ecat-core\\target\\x.jar",
                "C:\\Program Files\\Eclipse Adoptium\\jdk-8.0.452.9-hotspot\\jre\\bin\\java.exe",
                "D:\\test\\new\\run\\space x\\y.jar",
                "D:\\logs\\ecat-workspace\\",
        };
    }
}
