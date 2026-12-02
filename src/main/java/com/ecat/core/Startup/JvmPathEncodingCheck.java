package com.ecat.core.Startup;

/**
 * 启动检查：JVM 的路径编码必须是 UTF-8。
 *
 * <p>Java 把文件路径串转成字节用的编码，由进程 locale 在 JVM 启动时定死（系统属性 {@code sun.jnu.encoding}）。
 * 非 UTF-8 时 {@code Paths.get} / {@code new File} 遇到任何非 ASCII 路径直接抛 {@code InvalidPathException}：
 * Linux 容器默认 POSIX locale 即 ASCII，用户上传一个中文名文件、数据目录含中文，都是运行到一半才炸，
 * 而且炸在离输入很远的地方。代码层无解——{@code -Dsun.jnu.encoding=UTF-8} 只救 java.nio 一半，
 * {@code java.io.File} 的原生调用仍按真实 locale 编码——所以学 Elasticsearch 的 bootstrap check：
 * 不合格当场拒绝启动，把修法说清，让问题在部署当天暴露而不是上线后。</p>
 *
 * <p>Windows 不受影响（文件 API 走 UTF-16，与系统语言无关）。本检查只认 UTF-8：GBK/GB18030 能表示中文
 * 但表示不了全部 Unicode，同样拒绝。</p>
 */
public final class JvmPathEncodingCheck implements StartupCheck {

    @Override
    public String name() {
        return "JVM 路径编码";
    }

    @Override
    public void verify() throws StartupEnvironmentException {
        verify(System.getProperty("sun.jnu.encoding"));
    }

    /** 当前 JVM 能否处理非 ASCII 路径；供需要该前提的测试做 {@code Assume}。 */
    public static boolean isPathEncodingUtf8() {
        return isUtf8(System.getProperty("sun.jnu.encoding"));
    }

    /** 对给定的 sun.jnu.encoding 值做判定（测试直接注入各种编码，不依赖本机 locale）。 */
    static void verify(String jnuEncoding) throws StartupEnvironmentException {
        if (!isUtf8(jnuEncoding)) {
            throw new StartupEnvironmentException(
                    "JVM path encoding (sun.jnu.encoding) is \"" + jnuEncoding + "\", UTF-8 required. "
                            + "Fix: run with a UTF-8 locale. Docker: ENV LANG=C.UTF-8 (or docker run -e LANG=C.UTF-8); "
                            + "systemd: Environment=LANG=C.UTF-8 in the unit; shell: export LANG=C.UTF-8.\n"
                            + "JVM 路径编码为 \"" + jnuEncoding + "\"，必须是 UTF-8。当前环境下含中文的文件路径会在运行期崩溃，"
                            + "代码无法规避。请用 UTF-8 locale 启动：容器设 LANG=C.UTF-8；systemd 单元加 Environment=LANG=C.UTF-8；"
                            + "shell 里 export LANG=C.UTF-8。");
        }
    }

    private static boolean isUtf8(String enc) {
        return enc != null && enc.replace("-", "").replace("_", "").equalsIgnoreCase("UTF8");
    }
}
