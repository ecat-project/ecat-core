package com.ecat.core;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * jar 的 Main-Class 薄入口（README §1.7）：单 jar 双角色按参数分流——首参
 * {@code --supervisor} 进 supervisor 形态（经引导层 {@link SupervisorBootstrap} 加载实现），
 * 否则反射加载 core 本体。本类编译期零依赖 core 本体与 supervisor 实现类（只按名字反射）：
 * core 的静态初始化会拽进 logback，分流逻辑若直接引用 EcatCore，supervisor JVM 的
 * -Xmx16m 薄壳前提即破。
 */
public final class EcatLauncher {

    /** supervisor 形态入口标记：其后参数全部透传给 core（与 CoreLaunchSpec 的解析同字面）。 */
    private static final String SUPERVISOR_FLAG = "--supervisor";

    private static final String CORE_MAIN_CLASS = "com.ecat.core.EcatCore";

    private EcatLauncher() {
    }

    public static void main(String[] args) {
        if (args.length > 0 && SUPERVISOR_FLAG.equals(args[0])) {
            System.exit(SupervisorBootstrap.bootstrap(Arrays.copyOfRange(args, 1, args.length)));
        }
        invokeCoreMain(args);
    }

    /**
     * 反射调 core 本体 main：{@code Class.forName(name, false, loader)} 取方法不触发
     * {@code <clinit>}，invoke 才初始化。{@code InvocationTargetException} 还原
     * cause：Error / RuntimeException 原样抛——与直接启动 EcatCore.main 的失败形态一字不差
     * （uncaught handler 打栈、退出码 1）；其余包成 IllegalStateException（EcatCore.main
     * 契约上不抛受检异常）。
     */
    private static void invokeCoreMain(String[] args) {
        try {
            Class<?> coreMain = Class.forName(CORE_MAIN_CLASS, false, EcatLauncher.class.getClassLoader());
            Method main = coreMain.getMethod("main", String[].class);
            main.invoke(null, (Object) args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("EcatCore.main 契约上不抛受检异常", cause);
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException e) {
            throw new IllegalStateException("同制品内加载 " + CORE_MAIN_CLASS + " 失败（制品损坏？）", e);
        }
    }
}
