package com.ecat.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * EcatLauncher 隔离 IT（README §1.7）：fork 真 JVM 跑 {@code --supervisor}，
 * 用 -verbose:class 的类加载行证明隔离——supervisor JVM 里只有引导层与 supervisor 实现，
 * 没有 slf4j / logback / EcatCore（core 的静态初始化若被分流拽进来，薄壳前提即破）。
 * 崩溃缝 haltAt=INIT 让实现启动即 halt(70)：既拿到确定性退出码，又不真正拉起 core。
 */
public class EcatLauncherIsolationTest {

    /** fork 出的子进程：@After 强杀兜底，断言失败时也不留孤儿 JVM。 */
    private Process forkedProcess;

    /** 子 JVM 重定向 stdout 的临时落点（文件 = 非控制台，正是服务形态的编码分支）。 */
    @Rule
    public TemporaryFolder redirectedStdout = new TemporaryFolder();

    @After
    public void destroyForkedProcess() {
        if (forkedProcess != null && forkedProcess.isAlive()) {
            forkedProcess.destroyForcibly();
        }
    }

    @Test(timeout = 120_000L)
    public void supervisorModeLoadsNoLoggingFrameworkAndNoCoreClasses() throws Exception {
        forkedProcess = new ProcessBuilder(
                javaExecutable(), "-verbose:class",
                // 本测试按 UTF-8 解码子 JVM 输出的中文断言，依赖进程入口的输出编码契约
                // （SupervisorBootstrap.pinRedirectedStdStreamsToUtf8）：不要再加 -Dfile.encoding=UTF-8 钉
                "-Decat.supervisor.haltAt=INIT",
                "-cp", System.getProperty("java.class.path"),
                "com.ecat.core.EcatLauncher", "--supervisor")
                .redirectErrorStream(true).start();
        // 输出由后台线程持续排空：-verbose:class 产量大，先 readAll 再等会在管道缓冲填满后
        // 互相等死（子进程写阻塞 ↔ 本线程等退出）
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread drain = new Thread(() -> drainInto(forkedProcess.getInputStream(), output), "fork-output-drain");
        drain.setDaemon(true);
        drain.start();
        if (!forkedProcess.waitFor(90, TimeUnit.SECONDS)) {
            fail("fork JVM 90s 未退出（halt(70) 应立即结束）");
        }
        drain.join(TimeUnit.SECONDS.toMillis(10));

        String text = new String(output.toByteArray(), StandardCharsets.UTF_8);
        assertEquals("崩溃缝 haltAt=INIT 必须以 70 退出", 70, forkedProcess.exitValue());
        assertTrue("stdout 应含 supervisor 启动日志行，实际：\n" + text,
                text.contains("[supervisor]") && text.contains("supervisor 启动"));
        // -verbose:class 的类名分隔符 JDK 8 用点号、JDK 9+ 用斜杠：归一化后匹配，两种运行时通吃
        String loaded = text.replace('/', '.');
        assertTrue("必须有 SupervisorMain 加载行（证明经引导层按名加载到了实现），实际：\n" + text,
                loaded.contains("com.ecat.core.Supervisor.SupervisorMain"));
        assertFalse("supervisor JVM 不得加载 slf4j，实际：\n" + text, loaded.contains("org.slf4j."));
        assertFalse("supervisor JVM 不得加载 logback，实际：\n" + text, loaded.contains("ch.qos.logback."));
        assertFalse("分流不得加载 EcatCore（core 静态初始化会带进 logback），实际：\n" + text,
                loaded.contains("com.ecat.core.EcatCore"));
    }

    /**
     * 兑现「重定向（文件 / 管道）下 supervisor 输出恒 UTF-8」的字符集契约：stdout 连着
     * 文件 / 管道时 System.out 编码取平台默认字符集——中文 Windows 是 GBK，转发的 core
     * UTF-8 日志行会被转码（GBK 装不下的字符变 ?），违背 README §1.3 透明转发。本用例在
     * Linux 上以 -Dfile.encoding=GBK 复现该形态（模拟中文 Windows 的平台默认字符集，
     * 不带任何 UTF-8 钉），stdout 落临时文件后按 UTF-8 读回必须解出「supervisor 启动」——
     * 由 supervisor 入口的产品契约保证。
     */
    @Test(timeout = 120_000L)
    public void redirectedStdoutStaysUtf8UnderGbkPlatformDefault() throws Exception {
        File stdoutFile = redirectedStdout.newFile("supervisor-stdout.log");
        forkedProcess = new ProcessBuilder(
                javaExecutable(),
                // 模拟中文 Windows：平台默认字符集 = GBK（文件落点 = 非控制台，System.out 取它）
                "-Dfile.encoding=GBK",
                "-Decat.supervisor.haltAt=INIT",
                "-cp", System.getProperty("java.class.path"),
                "com.ecat.core.EcatLauncher", "--supervisor")
                .redirectOutput(stdoutFile)
                .redirectErrorStream(true)
                .start();
        if (!forkedProcess.waitFor(90, TimeUnit.SECONDS)) {
            fail("fork JVM 90s 未退出（halt(70) 应立即结束）");
        }
        assertEquals("崩溃缝 haltAt=INIT 必须以 70 退出", 70, forkedProcess.exitValue());
        String text = new String(Files.readAllBytes(stdoutFile.toPath()), StandardCharsets.UTF_8);
        assertTrue("重定向 stdout 必须 UTF-8 解出中文启动行（平台默认 GBK 时会成替换字符），实际：\n"
                + text, text.contains("supervisor 启动"));
    }

    /**
     * stderr 对称契约：supervisor 自己的中文诊断（引导层加载 / 指针失败等）走 System.err，
     * 部署脚本把 stderr 合入 stdout 后两者同窗，只包 stdout 时合流里的 stderr 行仍是平台编码。
     * 本用例以损坏指针触发引导层 stderr 诊断（「指针文件损坏，回退安装件自身」），
     * -Dfile.encoding=GBK 模拟中文 Windows 的平台默认字符集、stderr 独立落临时文件，
     * 按 UTF-8 读回必须解出中文——由进程入口的输出编码契约保证。
     */
    @Test(timeout = 120_000L)
    public void redirectedStderrStaysUtf8UnderGbkPlatformDefault() throws Exception {
        File corruptPointer = redirectedStdout.newFile("corrupt.pointer");
        Files.write(corruptPointer.toPath(), "\u0000\u0001 garbage \\\n".getBytes(StandardCharsets.UTF_8));
        File stderrFile = redirectedStdout.newFile("supervisor-stderr.log");
        forkedProcess = new ProcessBuilder(
                javaExecutable(),
                // 模拟中文 Windows：平台默认字符集 = GBK（stderr 落点 = 非控制台，System.err 取它）
                "-Dfile.encoding=GBK",
                "-Decat.supervisor.pointer=" + corruptPointer.getAbsolutePath(),
                "-Decat.supervisor.haltAt=INIT",
                "-cp", System.getProperty("java.class.path"),
                "com.ecat.core.EcatLauncher", "--supervisor")
                .redirectOutput(redirectedStdout.newFile("supervisor-stdout-discard.log"))
                .redirectError(stderrFile)
                .start();
        if (!forkedProcess.waitFor(90, TimeUnit.SECONDS)) {
            fail("fork JVM 90s 未退出（halt(70) 应立即结束）");
        }
        assertEquals("崩溃缝 haltAt=INIT 必须以 70 退出", 70, forkedProcess.exitValue());
        String err = new String(Files.readAllBytes(stderrFile.toPath()), StandardCharsets.UTF_8);
        assertTrue("重定向 stderr 必须 UTF-8 解出中文诊断行（平台默认 GBK 时会成替换字符），实际：\n"
                + err, err.contains("指针文件损坏"));
    }

    /**
     * 纯 core 分流的轻量验证：未知参数在 EcatCore 参数解析处被拒（IllegalArgumentException），
     * 且发生在任何重初始化（init/load）之前——EcatCore.main 该路径只经过 sidecar 快路径
     * （纯 core env 返回 null）、只读 preflight、零 IO 的构造器，无副作用；
     * 启动退出缝设为不退出，防止万一走到启动失败出口杀掉测试 JVM。
     */
    @Test(timeout = 30_000L)
    public void coreRoutingRejectsUnknownArgumentDuringArgumentParse() {
        IntConsumer saved = EcatCore.startupExiter;
        EcatCore.startupExiter = code -> { };
        try {
            EcatLauncher.main(new String[] {"--launcher-probe"});
            fail("未知参数必须在 EcatCore 参数解析处被拒绝（IllegalArgumentException）");
        } catch (IllegalArgumentException expected) {
            assertTrue("拒绝消息应点名违规参数，实际：" + expected.getMessage(),
                    expected.getMessage().contains("--launcher-probe"));
        } finally {
            EcatCore.startupExiter = saved;
        }
    }

    /** 当前 JDK 的 java 可执行：Windows 是 java.exe，测试机可能是任一平台。 */
    private static String javaExecutable() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return System.getProperty("java.home") + File.separator + "bin" + File.separator
                + (windows ? "java.exe" : "java");
    }

    private static void drainInto(InputStream in, ByteArrayOutputStream buffer) {
        byte[] chunk = new byte[8192];
        int read;
        try {
            while ((read = in.read(chunk)) >= 0) {
                synchronized (buffer) {
                    buffer.write(chunk, 0, read);
                }
            }
        } catch (IOException streamEnded) {
            // 流结束（子进程退出即 EOF）或排空线程被放弃：都无须上报
        }
    }
}
