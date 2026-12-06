package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * SUPERVISOR_ABI 常量与 pom 属性 {@code ecat.supervisor.abi} 的绑定测试：同一代际的两半——
 * pom 属性经 assembly 烙进安装件 manifest（Ecat-Supervisor-Abi），常量是运行中 supervisor 的
 * 自我声明（切换让位判据的基准值）。两处漂移 = 安装件声明与实现自认不一致，切换兼容性判定
 * 整体失真。测试直接读仓内 pom.xml（从模块目录向上找到含该属性的 pom）；读不到 = 失败并说明，
 * 绝不跳过。
 */
public class SupervisorAbiPomBindingTest {

    @Test
    public void supervisorAbiConstantBindsToPomProperty() throws Exception {
        Path pom = locatePomWithAbiProperty();
        if (pom == null) {
            fail("未找到定义 ecat.supervisor.abi 的 pom.xml（从 " + Paths.get(System.getProperty("user.dir"))
                    .toAbsolutePath() + " 向上找了 5 级）：绑定无从验证，必须修测试运行位置或 pom，不许跳过");
        }
        String xml = new String(Files.readAllBytes(pom), StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("<ecat\\.supervisor\\.abi>(\\d+)</ecat\\.supervisor\\.abi>")
                .matcher(xml);
        assertTrue("pom 必须定义 <ecat.supervisor.abi> 属性: " + pom, matcher.find());
        int pomAbi = Integer.parseInt(matcher.group(1));
        assertEquals("SupervisorMain.SUPERVISOR_ABI 必须与 pom 属性一致（同一代际的两半）",
                pomAbi, SupervisorMain.SUPERVISOR_ABI);
    }

    /** 从模块运行目录向上找含 ecat.supervisor.abi 属性的 pom.xml（最多 5 级）。 */
    private static Path locatePomWithAbiProperty() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 5 && dir != null; depth++) {
            Path pom = dir.resolve("pom.xml");
            if (Files.isRegularFile(pom)) {
                try {
                    if (new String(Files.readAllBytes(pom), StandardCharsets.UTF_8)
                            .contains("<ecat.supervisor.abi>")) {
                        return pom;
                    }
                } catch (Exception readFailure) {
                    throw new IllegalStateException("读取 pom 失败: " + pom, readFailure);
                }
            }
            dir = dir.getParent();
        }
        return null;
    }
}
