package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import com.ecat.core.Supervisor.Protocol.ExitReason;

import org.junit.Test;

/**
 * ExitDeclaration 构造契约测试：reason/code 配对在构造期把关；message 不允许 null
 * （空串合法）——null 会把 NPE 拖到 summary() 才炸，掩盖真正的坏调用方。
 */
public class ExitDeclarationTest {

    @Test
    public void nullMessageRejectedAtConstruction() {
        try {
            ExitDeclaration.of(ExitReason.SHUTDOWN_REQUESTED, null);
            fail("message=null 必须构造期抛 NPE，不允许延迟到 summary() 才炸");
        } catch (NullPointerException expected) {
            // 契约明确：null 是上游坏调用，空串才是「无附加说明」
        }
    }

    @Test
    public void emptyMessageAllowed() {
        ExitDeclaration decl = ExitDeclaration.of(ExitReason.SHUTDOWN_REQUESTED, "");
        assertEquals(ExitReason.SHUTDOWN_REQUESTED, decl.getReason());
        assertEquals(25, decl.getCode());
        assertEquals("", decl.getMessage());
    }

    @Test
    public void codeMismatchRejectedAtConstruction() {
        try {
            ExitDeclaration.of(ExitReason.RESTART_REQUESTED, 25, "配错码");
            fail("reason 与 code 不配对必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确：配对是冻结契约
        }
    }
}
