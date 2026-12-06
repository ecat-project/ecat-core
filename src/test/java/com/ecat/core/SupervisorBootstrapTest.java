package com.ecat.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * SupervisorBootstrap（冻结引导层）测试：不起 supervisor 主流程的重量级路径，只验证
 * 「按名加载实现 → 调 run(String[]) → 返回码即退出码」这条冻结 ABI 与失败出口。
 * 轻量路径 = 让配置解析失败（ecat.supervisor.maxRestarts=0 是 SupervisorConfig 契约里的
 * 非法值，启动即炸），SupervisorMain 返回 1——全程不解析启动规格、不建 loop。
 */
public class SupervisorBootstrapTest {

    private Path pointerPath;
    private String savedPointerProperty;

    @Before
    public void isolatePointerPath() throws Exception {
        // P2 起引导层读指针（§4.5）：不隔离指针路径时本测试会把指针写进模块目录默认路径，
        // 残留的 current 还会让后续用例从 target/classes 加载真实现——每个用例锚到独立临时文件
        pointerPath = Files.createTempFile("supervisor-bootstrap-test", ".pointer.properties");
        Files.delete(pointerPath); // 首启形态 = 文件不存在
        savedPointerProperty = System.getProperty(
                com.ecat.core.Supervisor.SupervisorPointer.PATH_PROPERTY);
        System.setProperty(com.ecat.core.Supervisor.SupervisorPointer.PATH_PROPERTY,
                pointerPath.toString());
    }

    @After
    public void restorePointerPath() {
        if (savedPointerProperty == null) {
            System.clearProperty(com.ecat.core.Supervisor.SupervisorPointer.PATH_PROPERTY);
        } else {
            System.setProperty(com.ecat.core.Supervisor.SupervisorPointer.PATH_PROPERTY,
                    savedPointerProperty);
        }
    }

    @Test
    public void loadsImplementationFromClassesDirectoryAndReturnsItsExitCode() throws Exception {
        System.setProperty("ecat.supervisor.maxRestarts", "0");
        PrintStream savedOut = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, "UTF-8"));
        try {
            int rc = SupervisorBootstrap.bootstrap(new String[0], Paths.get("target", "classes"));
            assertEquals("实现类的返回码就是 supervisor 退出码", 1, rc);
            String log = out.toString("UTF-8");
            assertTrue("应输出 supervisor 启动日志行，实际：" + log,
                    log.contains("[supervisor]") && log.contains("supervisor 启动"));
            assertTrue("配置非法必须记 error 后退 1，实际：" + log, log.contains("配置非法"));
        } finally {
            System.setOut(savedOut);
            System.clearProperty("ecat.supervisor.maxRestarts");
        }
    }

    @Test
    public void resolvesSelfCodeSourceAndLoadsImplementation() throws Exception {
        // 无参入口：自身代码源（surefire 下 = target/classes 目录）就是实现位置
        System.setProperty("ecat.supervisor.maxRestarts", "0");
        PrintStream savedOut = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, "UTF-8"));
        try {
            assertEquals(1, SupervisorBootstrap.bootstrap(new String[0]));
        } finally {
            System.setOut(savedOut);
            System.clearProperty("ecat.supervisor.maxRestarts");
        }
    }

    @Test
    public void returnsOneWhenImplementationLocationMissing() throws Exception {
        PrintStream savedErr = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, "UTF-8"));
        try {
            assertEquals(1, SupervisorBootstrap.bootstrap(new String[0], Paths.get("target", "no-such-dir")));
            assertTrue("加载失败必须 stderr 一行带位置，实际：" + err.toString("UTF-8"),
                    err.toString("UTF-8").contains("加载失败"));
        } finally {
            System.setErr(savedErr);
        }
    }
}
