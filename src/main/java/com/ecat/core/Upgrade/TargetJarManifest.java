/*
 * Copyright (c) 2026 ECAT Team
 */

package com.ecat.core.Upgrade;

import java.io.IOException;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * 目标核 jar manifest 只读面：B1 门与 switchToCore 共用的两属性读取——
 * {@code Implementation-Version}（版本真相源，与 {@code CoreVersions} 同源形态）与
 * {@code Ecat-Supervisor-Abi}（目标 jar 对 supervisor 实现的 ABI 要求）。
 * 只读中央目录与 manifest，不扫全包（切换前校验的既定成本约束）。
 *
 * <p>jar 本体不可读 / 非 jar / 无 manifest = {@link IllegalStateException} 显式失败——
 * 校验门对读不出的东西不猜「兼容」。
 */
public final class TargetJarManifest {

    /** 目标核 jar 必须声明的 supervisor ABI 要求属性（pom assembly manifestEntries 同名写入）。 */
    public static final String SUPERVISOR_ABI_ATTRIBUTE = "Ecat-Supervisor-Abi";

    private TargetJarManifest() {
    }

    /** Implementation-Version 属性值；属性缺失 = null（调用方按各自门语义处置）。 */
    public static String implementationVersion(Path jar) {
        return mainAttributes(jar).getValue(Attributes.Name.IMPLEMENTATION_VERSION);
    }

    /**
     * Ecat-Supervisor-Abi 解析值；属性缺失 = null。声明了但不是整数 = 显式失败
     * （契约值非法比缺失更严重，静默当缺失会把坏包放进门）。
     */
    public static Integer supervisorAbi(Path jar) {
        String raw = mainAttributes(jar).getValue(SUPERVISOR_ABI_ATTRIBUTE);
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("manifest " + SUPERVISOR_ABI_ATTRIBUTE + " 不是整数: "
                    + raw + " - " + jar, e);
        }
    }

    /**
     * 切换链必需的 ABI 声明（校验期严格版）：缺失或非正整数都显式失败——对 supervisor 的
     * 兼容性无从判定（缺失）或声明值本身非法（非正整数）的包，绝不放它进切换。调用方在
     * 校验期（B1 门 / switchToCore）取用，任何 {@link IllegalStateException} 即拒绝理由。
     */
    public static int requiredSupervisorAbi(Path jar) {
        Integer abi = supervisorAbi(jar);
        if (abi == null) {
            throw new IllegalStateException("manifest " + SUPERVISOR_ABI_ATTRIBUTE
                    + " 缺失（supervisor 兼容性无从判定）: " + jar);
        }
        if (abi <= 0) {
            throw new IllegalStateException("manifest " + SUPERVISOR_ABI_ATTRIBUTE
                    + " 必须是正整数: \"" + abi + "\" - " + jar);
        }
        return abi;
    }

    private static Attributes mainAttributes(Path jar) {
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            Manifest manifest = jarFile.getManifest();
            if (manifest == null) {
                throw new IllegalStateException("jar 无 manifest（非标准打包）: " + jar);
            }
            return manifest.getMainAttributes();
        } catch (IOException e) {
            throw new IllegalStateException("jar manifest 不可读: " + jar + " - " + e.getMessage(), e);
        }
    }
}
