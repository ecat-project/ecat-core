package com.ecat.core;

import java.io.File;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import com.ecat.core.Supervisor.SupervisorPointer;

/**
 * supervisor 冻结引导层（README §1.8，设计 §4.5）：安装件内永不在线升级的几十行——每次
 * supervisor 进程启动时读指针、记账、按「当前 jar」加载实现类 {@code SupervisorMain} 并调用。
 * core 升级翻转指针后，下一次 supervisor 重启自然用上新实现。无指针时当前 jar = 安装件自身，
 * 即本类的代码源（{@code java -jar} 部署形态下就是安装 jar）。
 *
 * <p>与实现的冻结 ABI = {@code static int SupervisorMain.run(String[]}（改它 = 整包重装）。
 * 只按名字反射、编译期零依赖（ArchUnit 规则四：实现类只许按名引用，唯一例外是指针类
 * {@link SupervisorPointer}——记账契约的另一半在它身上，键集只增不改）。父加载器置空的
 * URLClassLoader 里只有 java.* 与当前 jar，实现类换代的类冲突不可能泄漏到引导层。
 *
 * <p>读指针与快速失败回退（§4.5，定义好的默认而非猜测）：指针文件不存在 → current = 安装件
 * 自身；指针损坏或 current 指向的文件不存在 → stderr 记 ERROR 后回退安装件自身。每次启动
 * 记账（startSeq+1、startedAt=now、原子写回），上一轮从未 BOOT_OK 且距今 &lt;60s 记一次快速
 * 失败，连续 3 次 → 翻回 previous 从旧 jar 加载（坏的新 supervisor 安全网，与 core 回退对称）。
 * current 不可加载 → ERROR 后回退安装件自身加载。加载失败必须可观测，静默吞掉会让
 * 「实现没了」伪装成「起来又立刻死了」。
 */
public final class SupervisorBootstrap {

    /** 实现类名（只按名字反射，冻结 ABI 的另一半 = run(String[])）。 */
    private static final String SUPERVISOR_MAIN_CLASS = "com.ecat.core.Supervisor.SupervisorMain";

    private SupervisorBootstrap() {
    }

    /** 从自身代码源（P0 = 安装件 jar；测试环境为 classes 目录）加载实现并返回其退出码。 */
    public static int bootstrap(String[] coreArgs) {
        pinRedirectedStdStreamsToUtf8();
        try {
            URI selfLocation = SupervisorBootstrap.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI();
            return bootstrap(coreArgs, new File(selfLocation).toPath());
        } catch (URISyntaxException e) {
            System.err.println("[supervisor-bootstrap] 无法定位自身代码源: " + e.getMessage());
            return 1;
        }
    }

    /**
     * 可指定实现位置的重载（测试用）：目录与 jar 都可作类来源。返回码即 supervisor 退出码；
     * 全部加载路径都失败退 1，实现自身抛出的 Error / RuntimeException 原样上抛（与直接调用同形态）。
     */
    public static int bootstrap(String[] coreArgs, Path selfLocation) {
        // 安装件位置向实现注入（冻结契约键，见 SupervisorPointer.INSTALLER_PROPERTY）：
        // 实现侧「无 previous 的回退」退到安装件（唯一已知安全底座），而实现经父置空类加载器
        // 加载、反查不到本类代码源，只能在此显式交付
        System.setProperty(SupervisorPointer.INSTALLER_PROPERTY, selfLocation.toAbsolutePath().toString());
        Path current = resolveCurrent(selfLocation);
        Integer exit = loadAndRun(coreArgs, current);
        if (exit != null) {
            return exit;
        }
        if (!current.equals(selfLocation)) {
            System.err.println("[supervisor-bootstrap] 指针 current 不可加载（" + current
                    + "），回退安装件自身");
            exit = loadAndRun(coreArgs, selfLocation);
            if (exit != null) {
                return exit;
            }
        }
        System.err.println("[supervisor-bootstrap] supervisor 实现加载失败（含回退路径）: " + selfLocation);
        return 1;
    }

    /**
     * 读指针并选出本轮实现位置，随后记账（原子写回）。任何指针异常都收敛到「安装件自身」这一
     * 定义好的默认——引导层的职责是把 supervisor 拉起来，不是裁决指针内容。
     */
    private static Path resolveCurrent(Path selfLocation) {
        Path pointerPath = SupervisorPointer.defaultPath();
        SupervisorPointer pointer;
        boolean freshAnchor = false;
        try {
            pointer = SupervisorPointer.load(pointerPath);
        } catch (IllegalStateException corrupt) {
            System.err.println("[supervisor-bootstrap] 指针文件损坏，回退安装件自身（原因: "
                    + corrupt.getMessage() + "）");
            quarantineCorruptPointer(pointerPath);
            pointer = SupervisorPointer.fresh(pointerPath);
            freshAnchor = true;
        }
        if (!freshAnchor && pointer.getCurrent() != null && !pointer.getCurrent().isEmpty()) {
            Path current = Paths.get(pointer.getCurrent());
            // 存在性只查「在不在」：isRegularFile 会把符号链接等合法位置误判成悬空指针。
            // supervisor 实现按 jar 形态运行——目录形态的 current 起不了核（核启动规格只认
            // .jar，会在规格解析处显式失败）
            if (Files.exists(current)) {
                current = recordStartAndRollbackIfFastFailing(pointer, pointerPath, current);
                return current;
            }
            System.err.println("[supervisor-bootstrap] 指针 current 指向的文件不存在: " + current
                    + "，回退安装件自身");
        }
        return recordStartAndRollbackIfFastFailing(
                anchorAtSelf(pointer, pointerPath, selfLocation), pointerPath, selfLocation);
    }

    /**
     * 坏指针挪走留痕（改名 {@code <原文件名>.corrupt-<epochMillis>}）：损坏现场是排障证据，
     * 不能留给下一次记账 store() 原路覆盖。改名失败只 stderr 留痕并继续——留痕是尽力而为，
     * 不因此拒绝拉起 supervisor。
     */
    private static void quarantineCorruptPointer(Path pointerPath) {
        Path keptAside = pointerPath.resolveSibling(
                pointerPath.getFileName() + ".corrupt-" + System.currentTimeMillis());
        try {
            Files.move(pointerPath, keptAside);
        } catch (Exception moveFailure) {
            System.err.println("[supervisor-bootstrap] 坏指针留痕失败（原文件留在原地，可能被下次记账覆盖）: "
                    + moveFailure);
        }
    }

    /** 损坏/悬空指针的底稿锚到安装件自身（current = self），记账字段清零重来。 */
    private static SupervisorPointer anchorAtSelf(SupervisorPointer pointer, Path pointerPath,
            Path selfLocation) {
        SupervisorPointer fresh = SupervisorPointer.fresh(pointerPath);
        fresh.setCurrent(selfLocation.toString());
        // 旧文件里的记账已不可信（结构损坏或 current 悬空），快速失败计数从零开始——
        // 但这是「重新观察」，不是丢证据：损坏细节已在 ERROR 里落 stderr
        if (pointer.getFastFails() > 0) {
            System.err.println("[supervisor-bootstrap] 指针异常期间的快速失败计数（"
                    + pointer.getFastFails() + "）随底稿重置");
        }
        return fresh;
    }

    /**
     * 记账（§4.5）：startSeq+1、startedAt=now、原子写回；快速失败判定用记账前的旧值——
     * 上一轮 startSeq&gt;0 且从未 BOOT_OK 且距上次启动 &lt;60s 记一次，连续达到上限且 previous
     * 可用 → 翻回 previous（返回翻回后的旧 jar 路径）。写回失败不阻断启动（记账缺失只让
     * 安全网失明一轮，ERROR 已落 stderr），但写回本身的结果必须可观测。
     */
    private static Path recordStartAndRollbackIfFastFailing(SupervisorPointer pointer, Path pointerPath,
            Path defaultCurrent) {
        long now = System.currentTimeMillis();
        long oldStartSeq = pointer.getStartSeq();
        long oldBootOkSeq = pointer.getBootOkSeq();
        long oldStartedAt = pointer.getStartedAt();
        int fastFails;
        if (now < oldStartedAt) {
            // 墙钟回拨：负差值恒小于窗口是计算伪像，不是「刚启动过」——不计失败、
            // startedAt 校正为 now，从当前时刻重新观察
            System.err.println("[supervisor-bootstrap] 检测到墙钟回拨（记账 startedAt 在未来），"
                    + "本启动不计快速失败，观察窗从 now 重开");
            fastFails = 0;
        } else if (oldStartSeq > 0 && oldBootOkSeq < oldStartSeq
                && now - oldStartedAt < SupervisorPointer.FAST_FAIL_WINDOW_MS) {
            fastFails = pointer.getFastFails() + 1;
        } else {
            fastFails = 0;
        }
        Path current = defaultCurrent;
        if (fastFails >= SupervisorPointer.FAST_FAIL_LIMIT && pointer.canRollback()) {
            Path restored = Paths.get(pointer.getPrevious()).toAbsolutePath().normalize();
            System.err.println("[supervisor-bootstrap] 新 supervisor 实现连续 "
                    + SupervisorPointer.FAST_FAIL_LIMIT + " 次未就绪即退出，已翻回 previous: " + restored);
            // 快速失败翻回只翻 current/previous：切换档案（目标版本/计划号）留存、切换态置回
            // VERIFYING——翻回后旧核收不到「切换失败」告知的唯一线索就是这份档案（§4.5）
            pointer.flipForRollbackDuringFastFail();
            fastFails = 0;
            current = restored;
        }
        pointer.setStartSeq(oldStartSeq + 1);
        pointer.setStartedAt(now);
        pointer.setFastFails(fastFails);
        try {
            pointer.store();
        } catch (Exception storeFailure) {
            System.err.println("[supervisor-bootstrap] 指针记账写回失败（快速失败安全网可能失明）: "
                    + storeFailure);
        }
        return current;
    }

    /**
     * stdout 与 stderr 被重定向 / 接管道时（服务形态）按 UTF-8 钉住编码：JDK 8 下不连控制台
     * 的 System.out / System.err 编码取平台默认字符集（中文 Windows = GBK），而 core 一侧
     * 日志恒 UTF-8（logback 控制台 appender 未设 charset，靠部署配方 -Dfile.encoding=UTF-8
     * 成立）、经转发透明传送必须一字不改（readLine 归一换行，「一字不改」按行内容成立）——
     * GBK 转码会把装不下的字符变成 ?。supervisor 自己的中文诊断（引导层加载 / 指针失败等）
     * 走 stderr，部署脚本把 stderr 合入 stdout 后两者同窗，必须同钉。边界：core 继承的
     * stderr 是 core 自己写出的字节，经 supervisor 原样透传，不在本契约内。判据
     * System.console() == null ⇔ stdin 或 stdout 任一不是交互终端：stdout 是终端而 stdin
     * 不是时也会钉 UTF-8，936 控制台会显示乱码（仅显示层，文件面正确）；JDK 22 起
     * System.console() 恒非 null，届时本钉失效（生产为 8u，不受影响）。链在现有流之上而
     * 不重开 fd1/fd2：进程内调用（测试）与 surefire 的协议通道共用这条流，裸写会被判
     * Corrupted STDOUT 且绕开入口之前已装上的包装层；PrintStream 对 byte[] 写原样透传
     * 不再编码，字节面行为不变。挂在单参 bootstrap（进程入口，先于一切 supervisor 输出）
     * 而不是 SupervisorLog.out()：后者实时读 System.out 正是为了跟随运行期重定向（surefire /
     * 壳的包装），在入口换流两种形态都生效。双参重载不挂：那是文档化的测试缝，进程内
     * 测试自带捕获流并自管编码，契约属于进程形态。UTF-8 是 JVM 规范保证存在的字符集，
     * catch 分支只是把构造器的受检异常显式化成故障，不是可恢复分支。
     */
    static void pinRedirectedStdStreamsToUtf8() {
        if (System.console() == null) {
            try {
                System.setOut(new PrintStream(System.out, true, "UTF-8"));
                System.setErr(new PrintStream(System.err, true, "UTF-8"));
            } catch (UnsupportedEncodingException unsupported) {
                throw new IllegalStateException("JVM 缺少规范保证存在的 UTF-8 字符集", unsupported);
            }
        }
    }

    /**
     * 从指定位置加载实现并调用；返回 null = 不可加载（类缺失 / ABI 断链），非 null = 实现的退出码。
     * 实现自身抛出的 Error / RuntimeException 原样上抛（与直接调用同形态）——那是实现的死法，
     * 不是加载失败。
     */
    private static Integer loadAndRun(String[] coreArgs, Path implementationLocation) {
        try {
            URLClassLoader loader = new URLClassLoader(
                    new URL[] {implementationLocation.toUri().toURL()}, null);
            Thread current = Thread.currentThread();
            ClassLoader savedLoader = current.getContextClassLoader();
            current.setContextClassLoader(loader);
            try {
                Class<?> supervisorMain = Class.forName(SUPERVISOR_MAIN_CLASS, true, loader);
                Method run = supervisorMain.getMethod("run", String[].class);
                return (Integer) run.invoke(null, (Object) coreArgs);
            } finally {
                current.setContextClassLoader(savedLoader);
            }
        } catch (MalformedURLException | ClassNotFoundException | NoSuchMethodException
                | IllegalAccessException | ClassCastException brokenAbi) {
            System.err.println("[supervisor-bootstrap] supervisor 实现加载失败（" + implementationLocation
                    + "）: " + brokenAbi);
            return null;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("SupervisorMain.run 契约上不抛受检异常", cause);
        }
    }
}
