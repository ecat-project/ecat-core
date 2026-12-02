package com.ecat.core.Startup;

import com.ecat.core.Utils.platform.PlatformInfo;

/**
 * 启动检查：非 Windows 平台上 JVM 的路径编码必须是 UTF-8；Windows 直接通过。
 *
 * <p>Java 把文件路径串转成字节用的编码，由进程 locale 在 JVM 启动时定死（系统属性 {@code sun.jnu.encoding}）。
 * Linux/macOS 上非 UTF-8 时 {@code Paths.get} / {@code new File} 遇到任何非 ASCII 路径直接抛 {@code InvalidPathException}：
 * Linux 容器默认 POSIX locale 即 ASCII，用户上传一个中文名文件、数据目录含中文，都是运行到一半才炸，
 * 而且炸在离输入很远的地方。代码层无解——{@code -Dsun.jnu.encoding=UTF-8} 只救 java.nio 一半，
 * {@code java.io.File} 的原生调用仍按真实 locale 编码——所以学 Elasticsearch 的 bootstrap check：
 * 不合格当场拒绝启动，把修法说清，让问题在部署当天暴露而不是上线后。</p>
 *
 * <p>Windows 不在此列：JDK 在 Windows 上的路径全程 UTF-16——{@code java.io}（WinNTFileSystem）用
 * {@code GetStringChars} 取路径、只调 {@code CreateFileW/FindFirstFileW} 等 W 系 API，{@code java.nio.file}
 * （WindowsNativeDispatcher）按 char 直拷进原生内存；目录列举返回名也按宽字符成串。路径从不经过任何字符集，
 * {@code sun.jnu.encoding} 是什么都不影响（中文 Windows 恒为系统代码页 GBK，改不了，也不必改）。
 * 它在 Windows 上只作用于命令行参数、环境变量与 stdout/stderr 的编码，与路径无关，不在本检查范围。
 * 非 Windows 平台只认 UTF-8：GBK/GB18030 能表示中文但表示不了全部 Unicode，同样拒绝。</p>
 */
public final class JvmPathEncodingCheck implements StartupCheck {

    @Override
    public String name() {
        return "JVM 路径编码";
    }

    @Override
    public void verify() throws StartupEnvironmentException {
        verify(System.getProperty("sun.jnu.encoding"), PlatformInfo.getInstance().isWindows());
    }

    /** 当前 JVM 能否处理非 ASCII 路径（Windows 原生支持；其他平台要求 UTF-8）；供需要该前提的测试做 {@code Assume}。 */
    public static boolean canHandleNonAsciiPaths() {
        return PlatformInfo.getInstance().isWindows() || isUtf8(System.getProperty("sun.jnu.encoding"));
    }

    /** 对给定的 sun.jnu.encoding 值与平台做判定（测试直接注入各种编码，不依赖本机 locale）。 */
    static void verify(String jnuEncoding, boolean windows) throws StartupEnvironmentException {
        if (windows || isUtf8(jnuEncoding)) {
            return;
        }
        throw new StartupEnvironmentException(
                "JVM path encoding (sun.jnu.encoding) is \"" + jnuEncoding + "\", UTF-8 required. "
                        + "Fix: run with a UTF-8 locale. Docker: ENV LANG=C.UTF-8 (or docker run -e LANG=C.UTF-8); "
                        + "systemd: Environment=LANG=C.UTF-8 in the unit; shell: export LANG=C.UTF-8.\n"
                        + "JVM 路径编码为 \"" + jnuEncoding + "\"，必须是 UTF-8。当前环境下含中文的文件路径会在运行期崩溃，"
                        + "代码无法规避。请用 UTF-8 locale 启动：容器设 LANG=C.UTF-8；systemd 单元加 Environment=LANG=C.UTF-8；"
                        + "shell 里 export LANG=C.UTF-8。");
    }

    private static boolean isUtf8(String enc) {
        return enc != null && enc.replace("-", "").replace("_", "").equalsIgnoreCase("UTF8");
    }
}
