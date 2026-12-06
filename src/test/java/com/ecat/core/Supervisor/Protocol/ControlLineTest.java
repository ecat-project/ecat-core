package com.ecat.core.Supervisor.Protocol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * ControlLine（supervisor→core 的 stdin 控制行）契约测试：STOP 与 P2 预留 CONTEXT 行的编码与解析。
 * 控制行无 \u0001 前缀（区别于协议行），不匹配即 MALFORMED——stdin 上没有「转发」语义。
 */
public class ControlLineTest {

    // ---- 编码 ----

    @Test
    public void encodeStop() {
        assertEquals("STOP", ControlLine.stop().encode());
    }

    @Test
    public void encodeContext() {
        assertEquals("CONTEXT lastSwitch=FAILED planId=P-1",
                ControlLine.context("FAILED", "P-1").encode());
    }

    @Test
    public void contextValueEscaped() {
        assertEquals("CONTEXT lastSwitch=FAILED planId=p\\s1",
                ControlLine.context("FAILED", "p 1").encode());
    }

    // ---- 解析 ----

    @Test
    public void parseStop() {
        ParseResult<ControlLine> r = ControlLine.tryParse("STOP");
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        assertEquals(ControlLine.Kind.STOP, r.getValue().getKind());
    }

    @Test
    public void parseContext() {
        ParseResult<ControlLine> r = ControlLine.tryParse("CONTEXT lastSwitch=FAILED planId=P-1");
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        assertEquals(ControlLine.Kind.CONTEXT, r.getValue().getKind());
        assertEquals("FAILED", r.getValue().getLastSwitch());
        assertEquals("P-1", r.getValue().getPlanId());
    }

    @Test
    public void parseContextEscapeRoundTrip() {
        ParseResult<ControlLine> r = ControlLine.tryParse("CONTEXT lastSwitch=FAILED planId=p\\s1");
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        assertEquals("p 1", r.getValue().getPlanId());
    }

    // ---- 畸形 ----

    @Test
    public void unknownLineIsMalformed() {
        assertMalformed("HALT", MalformedKind.UNKNOWN_MESSAGE);
    }

    @Test
    public void stopWithTrailingGarbageIsMalformed() {
        assertMalformed("STOP NOW", MalformedKind.UNKNOWN_MESSAGE);
    }

    @Test
    public void leadingWhitespaceIsMalformed() {
        assertMalformed(" STOP", MalformedKind.UNKNOWN_MESSAGE);
    }

    @Test
    public void emptyLineIsMalformed() {
        assertMalformed("", MalformedKind.UNKNOWN_MESSAGE);
    }

    @Test
    public void contextMissingPlanIdIsMalformed() {
        assertMalformed("CONTEXT lastSwitch=FAILED", MalformedKind.MISSING_KEY);
    }

    @Test
    public void contextEmptyIdentityValueIsMalformed() {
        // lastSwitch / planId 是身份键：空串与缺键同罪
        assertMalformed("CONTEXT lastSwitch= planId=P-1", MalformedKind.EMPTY_VALUE);
        assertMalformed("CONTEXT lastSwitch=FAILED planId=", MalformedKind.EMPTY_VALUE);
    }

    @Test
    public void contextExtraSpaceIsMalformed() {
        // 切分归 LineFormat 唯一真相源：多余空格两通道同规从严
        assertMalformed("CONTEXT  lastSwitch=FAILED planId=P-1", MalformedKind.BAD_TOKEN);
    }

    @Test
    public void contextDuplicateKeyIsMalformed() {
        assertMalformed("CONTEXT lastSwitch=FAILED lastSwitch=OK planId=P-1", MalformedKind.DUPLICATE_KEY);
    }

    @Test
    public void contextUnknownEscapeIsMalformed() {
        assertMalformed("CONTEXT lastSwitch=FAILED planId=P\\x", MalformedKind.BAD_ESCAPE);
    }

    // ---- 加法演进：未知多余键忽略 ----

    @Test
    public void contextUnknownExtraKeyIgnored() {
        ParseResult<ControlLine> r = ControlLine.tryParse("CONTEXT lastSwitch=FAILED planId=P-1 futureNote=x");
        assertEquals(ParseResult.Kind.MESSAGE, r.getKind());
        assertEquals("P-1", r.getValue().getPlanId());
    }

    @Test
    public void malformedCarriesReasonAndNoControlLine() {
        ParseResult<ControlLine> r = ControlLine.tryParse("HALT");
        assertEquals(ParseResult.Kind.MALFORMED, r.getKind());
        assertTrue(r.getReason() != null && !r.getReason().isEmpty());
        assertNull(r.getValue());
    }

    private void assertMalformed(String line, MalformedKind kind) {
        ParseResult<ControlLine> r = ControlLine.tryParse(line);
        assertEquals("应为 MALFORMED：" + line, ParseResult.Kind.MALFORMED, r.getKind());
        assertEquals("结构化 kind：" + line, kind, r.getMalformedKind());
    }
}
