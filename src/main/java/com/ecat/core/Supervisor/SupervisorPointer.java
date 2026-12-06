/*
 * Copyright (c) 2026 ECAT Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ecat.core.Supervisor;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.InvalidPathException;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

import lombok.Getter;
import lombok.Setter;

/**
 * supervisor 指针（设计 §4.5 / §12.5）：「当前该起哪个 jar」的唯一持久化物，P2 的一切换代状态
 * ——当前/上一个 jar、启动记账（startSeq / bootOkSeq / startedAt / fastFails）与切换验证状态
 * （switchState 等四键）——都活在这一个文件里，只读改写在升级与启动时刻。
 *
 * <p><b>键集是引导层与实现层共享的冻结契约（只增不改）</b>：引导层
 * {@code com.ecat.core.SupervisorBootstrap}（永不在线升级的安装件）与本类分属两代代码，靠这套
 * 键名通信；改名会让升级后的 supervisor 读不到旧记账（快速失败安全网失明）甚至起错 jar。
 * 键只能追加，已有的键名与语义永不变。
 *
 * <p>读取：文件不存在 = 全默认（首次启动的定义形态，非错误）；文件存在但损坏（Properties
 * 解析失败、必填键缺失、数字键非数字）→ {@link IllegalStateException}——损坏由调用方（引导层 /
 * SupervisorMain）决定处置，读取处绝不悄悄回退默认值，否则「指针坏了」会伪装成「没有升级过」。
 *
 * <p>写入：同目录临时文件 + {@code ATOMIC_MOVE} 原子替换 + 文件 fsync——任一时刻断电/被杀，
 * 指针要么是旧内容要么是新内容，绝不出现半截文件（半截指针 = supervisor 起不了任何 jar）。
 * 目录 fsync 仅非 Windows 执行（Windows 目录 fsync 会 AccessDenied，属平台边界，跳过不是兜底）。
 */
@Getter
@Setter
public final class SupervisorPointer {

    /** 指针文件路径的系统属性键（缺省 = {@code <user.dir>/.ecat-data/supervisor-pointer.properties}）。 */
    public static final String PATH_PROPERTY = "ecat.supervisor.pointer";

    // ---- 冻结键集（只增不改；引导层与实现层共享）----

    public static final String KEY_CURRENT = "current";
    public static final String KEY_PREVIOUS = "previous";
    public static final String KEY_CURRENT_VERSION = "currentVersion";
    public static final String KEY_PREVIOUS_VERSION = "previousVersion";
    public static final String KEY_START_SEQ = "startSeq";
    public static final String KEY_BOOT_OK_SEQ = "bootOkSeq";
    public static final String KEY_STARTED_AT = "startedAt";
    public static final String KEY_FAST_FAILS = "fastFails";
    public static final String KEY_SWITCH_STATE = "switchState";
    public static final String KEY_SWITCH_TARGET_VERSION = "switchTargetVersion";
    public static final String KEY_SWITCH_REQUIRED_ABI = "switchRequiredAbi";
    public static final String KEY_SWITCH_PLAN_ID = "switchPlanId";
    public static final String KEY_SWITCH_TARGET_SHA256 = "switchTargetSha256";

    /**
     * 引导层向实现注入「安装件自身位置」的系统属性键（冻结契约，只增不改名，同
     * {@link #PATH_PROPERTY} 的先例）：实现侧回退没有 previous 时退到安装件（引导层所在
     * jar 是唯一已知安全底座），而实现经父置空类加载器加载、反查不到引导层的代码源，
     * 只能由引导层在加载实现之前写入本属性。消费方 {@code UpgradeSwitch}。
     */
    public static final String INSTALLER_PROPERTY = "ecat.supervisor.installer";

    /** switchState 的空态（无切换进行中）。 */
    public static final String SWITCH_STATE_NONE = "";
    /** switchState 的验证态：指针已翻转指向新核，等待 BOOT_OK 三方校验（§6.6）。 */
    public static final String SWITCH_STATE_VERIFYING = "VERIFYING";
    /** 快速失败判定的窗口（毫秒）：距上次启动不足此窗且从未 BOOT_OK 才计快速失败（§4.5）。 */
    public static final long FAST_FAIL_WINDOW_MS = 60000L;
    /** 连续快速失败达到该数 → 引导层翻回 previous（§4.5）。 */
    public static final int FAST_FAIL_LIMIT = 3;

    /** 当前 jar（supervisor 实现与 core 共用，双角色）；null = 从未记账（尚未引导过）。 */
    private String current;
    /** 上一个 jar（回退目标）；null = 无回退目标。 */
    private String previous;
    private String currentVersion;
    private String previousVersion;
    /** 引导层每次启动递增的启动序号；0 = 尚未记账。 */
    private long startSeq;
    /** 最近一次 BOOT_OK 时的 startSeq；&lt; startSeq = 当前代从未 BOOT_OK。 */
    private long bootOkSeq;
    /** 最近一次 supervisor 启动时刻（epoch ms，引导层记账写入）。 */
    private long startedAt;
    /** 连续快速失败计数（引导层维护，§4.5）。 */
    private int fastFails;
    /** 切换验证状态：空 = 无切换进行中；VERIFYING = 已翻转待验证。 */
    private String switchState = SWITCH_STATE_NONE;
    /**
     * 验证目标版本：切换进行中 = 三方校验的期望值；验证成功后留存为「最近一次成功切换的
     * 档案」（新核事后宣告 UPGRADE_ROLLBACK 时，回退告知旧核靠 planId 对账，不能没有它）。
     */
    private String switchTargetVersion;
    /** 新核要求的 supervisor ABI（验证成功后与本实现比较，决定是否退 75 让位；成功收尾即清）。 */
    private int switchRequiredAbi;
    /**
     * 验证目标的 sha256（翻指针时写入）：VERIFYING 期间每次起核前复核，
     * 封死「校验通过到进程启动之间目标被同版本异内容替换」的窗口。与 switch 四键同生命周期。
     */
    private String switchTargetSha256;
    /**
     * 本次切换的升级计划 id：语义同 {@link #switchTargetVersion}——进行中 = 本计划；
     * 成功后留存 = 最近一次成功切换的计划（回退告知对账用），回退完成或下次 SWITCH 覆盖时清除。
     */
    private String switchPlanId;

    private final Path path;
    /** 文件里读到、本实现不认识的键 → 原值（store 时原样回写，键只增不改的演进纪律）。 */
    private final Map<String, String> unknownKeys = new LinkedHashMap<>();

    private SupervisorPointer(Path path) {
        this.path = Objects.requireNonNull(path, "path");
    }

    /** 记下文件里本实现不认识的键（load 期调用一次；已知键不进）。 */
    private void rememberUnknownKeys(Properties props) {
        for (String name : props.stringPropertyNames()) {
            if (isKnownKey(name)) {
                continue;
            }
            unknownKeys.put(name, props.getProperty(name));
        }
    }

    private static boolean isKnownKey(String name) {
        return KEY_CURRENT.equals(name) || KEY_PREVIOUS.equals(name)
                || KEY_CURRENT_VERSION.equals(name) || KEY_PREVIOUS_VERSION.equals(name)
                || KEY_START_SEQ.equals(name) || KEY_BOOT_OK_SEQ.equals(name)
                || KEY_STARTED_AT.equals(name) || KEY_FAST_FAILS.equals(name)
                || KEY_SWITCH_STATE.equals(name) || KEY_SWITCH_TARGET_VERSION.equals(name)
                || KEY_SWITCH_REQUIRED_ABI.equals(name) || KEY_SWITCH_PLAN_ID.equals(name)
                || KEY_SWITCH_TARGET_SHA256.equals(name);
    }

    /** 指针文件路径：系统属性 {@link #PATH_PROPERTY} 优先，缺省落 user.dir 下 .ecat-data。 */
    public static Path defaultPath() {
        String configured = System.getProperty(PATH_PROPERTY);
        if (configured != null && !configured.trim().isEmpty()) {
            return Paths.get(configured.trim());
        }
        return Paths.get(System.getProperty("user.dir"), ".ecat-data", "supervisor-pointer.properties");
    }

    /** 全默认的新指针（绑定路径，未持久化）：首次启动、或引导层从损坏指针恢复时作底稿。 */
    public static SupervisorPointer fresh(Path path) {
        return new SupervisorPointer(path);
    }

    /**
     * 读指针：文件不存在 → 全默认（路径已绑定，可直接记账后 {@link #store()}）；
     * 存在但损坏 → {@link IllegalStateException}（带原因，处置权在调用方）。
     */
    public static SupervisorPointer load(Path path) {
        if (!Files.exists(path)) {
            return fresh(path);
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ)) {
            props.load(in);
        } catch (IOException | IllegalArgumentException e) {
            // IllegalArgumentException = Properties 的畸形转义（如手改路径撞上 UTF-16 转义解析），
            // 与 IO 失败同属「指针读不出来」——折叠进既有「指针坏」路径，引导层按没有指针回退，
            // 绝不让解析异常穿透引导层裸崩
            throw new IllegalStateException("指针文件读取失败: " + path + ": " + e.getMessage(), e);
        }
        SupervisorPointer pointer = new SupervisorPointer(path);
        pointer.current = required(props, KEY_CURRENT, path);
        pointer.previous = optional(props, KEY_PREVIOUS);
        pointer.currentVersion = optional(props, KEY_CURRENT_VERSION);
        pointer.previousVersion = optional(props, KEY_PREVIOUS_VERSION);
        pointer.startSeq = requiredLong(props, KEY_START_SEQ, path);
        pointer.bootOkSeq = requiredLong(props, KEY_BOOT_OK_SEQ, path);
        pointer.startedAt = requiredLong(props, KEY_STARTED_AT, path);
        pointer.fastFails = (int) requiredLong(props, KEY_FAST_FAILS, path);
        String switchState = optional(props, KEY_SWITCH_STATE);
        pointer.switchState = switchState == null ? SWITCH_STATE_NONE : switchState;
        pointer.switchTargetVersion = optional(props, KEY_SWITCH_TARGET_VERSION);
        pointer.switchRequiredAbi = (int) optionalLong(props, KEY_SWITCH_REQUIRED_ABI);
        pointer.switchPlanId = optional(props, KEY_SWITCH_PLAN_ID);
        pointer.switchTargetSha256 = optional(props, KEY_SWITCH_TARGET_SHA256);
        pointer.rememberUnknownKeys(props);
        // 路径字符串合法性：Properties 读得出的字符串文件系统未必收得下（Linux 的 NUL、Windows
        // 的保留字符）——这类值放过去会在起核/回退的 Paths.get 处以 InvalidPathException 裸崩，
        // 且每次重启重复。读取期就折叠进「指针损坏」，引导层按坏指针回退安装件并留痕
        try {
            if (pointer.current != null && !pointer.current.isEmpty()) {
                Paths.get(pointer.current);
            }
            if (pointer.previous != null && !pointer.previous.isEmpty()) {
                Paths.get(pointer.previous);
            }
        } catch (InvalidPathException brokenPath) {
            throw new IllegalStateException("指针损坏（" + path + "）: 路径字符串非法: \""
                    + brokenPath.getInput() + "\"", brokenPath);
        }
        if (SWITCH_STATE_VERIFYING.equals(pointer.switchState)) {
            // 验证态五键是一个整体：状态在而目标缺失 = 指针内部不一致（半截写只可能来自外部篡改，
            // 本类写入是整文件原子替换），按损坏处理而不是猜一个默认目标
            if (pointer.switchTargetVersion == null || pointer.switchPlanId == null
                    || pointer.switchTargetSha256 == null) {
                throw new IllegalStateException("指针损坏（" + path + "）: switchState=VERIFYING 但 "
                        + KEY_SWITCH_TARGET_VERSION + "/" + KEY_SWITCH_PLAN_ID + "/"
                        + KEY_SWITCH_TARGET_SHA256 + " 缺失");
            }
        }
        return pointer;
    }

    /**
     * 原子写回：同目录临时文件 + fsync + {@code ATOMIC_MOVE} 替换 + 目录 fsync（非 Windows）。
     * 写一半被杀只会留下临时文件，正式指针保持旧内容。
     */
    public void store() throws IOException {
        fillMissingVersions();
        Path file = path;
        Path dir = file.toAbsolutePath().normalize().getParent();
        if (dir != null && !Files.isDirectory(dir)) {
            Files.createDirectories(dir);
        }
        Properties props = new Properties();
        // 文件里读到、本实现不认识的键原样保留（只增不改的键演进纪律）：新实现加的键
        // 不能被旧实现的 store() 抹掉，反之亦然——键集是跨代契约，store 只回写已知键
        for (Map.Entry<String, String> unknown : unknownKeys.entrySet()) {
            props.setProperty(unknown.getKey(), unknown.getValue());
        }
        props.setProperty(KEY_CURRENT, nvl(current));
        props.setProperty(KEY_PREVIOUS, nvl(previous));
        props.setProperty(KEY_CURRENT_VERSION, nvl(currentVersion));
        props.setProperty(KEY_PREVIOUS_VERSION, nvl(previousVersion));
        props.setProperty(KEY_START_SEQ, Long.toString(startSeq));
        props.setProperty(KEY_BOOT_OK_SEQ, Long.toString(bootOkSeq));
        props.setProperty(KEY_STARTED_AT, Long.toString(startedAt));
        props.setProperty(KEY_FAST_FAILS, Integer.toString(fastFails));
        props.setProperty(KEY_SWITCH_STATE, nvl(switchState));
        props.setProperty(KEY_SWITCH_TARGET_VERSION, nvl(switchTargetVersion));
        props.setProperty(KEY_SWITCH_REQUIRED_ABI, Integer.toString(switchRequiredAbi));
        props.setProperty(KEY_SWITCH_PLAN_ID, nvl(switchPlanId));
        props.setProperty(KEY_SWITCH_TARGET_SHA256, nvl(switchTargetSha256));
        Path tmp = (dir != null ? dir : Paths.get("."))
                .resolve(file.getFileName().toString() + ".tmp");
        // 用 FileOutputStream 直开（Files.newOutputStream 返回的是 channel 包装流，拿不到 FD）：
        // fsync 是「任一时刻断电指针不半截」承诺的一半，另一半是原子替换
        try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
            props.store(out, "ecat supervisor pointer (frozen keys, add-only)");
            out.flush();
            out.getFD().sync();
        }
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            // 原子替换不可用 = 文件系统不支持（网络盘等）：半截指针风险真实存在，宁可失败也不降级成
            // 可撕裂写——supervisor 起错 jar 比起不了 jar 严重得多
            throw new IOException("指针原子替换不被文件系统支持: " + file, e);
        }
        if (dir != null && !isWindows()) {
            fsyncDirectory(dir);
        }
    }

    /** 是否处于切换验证态。 */
    public boolean isVerifying() {
        return SWITCH_STATE_VERIFYING.equals(switchState);
    }

    /**
     * 版本键补齐（路径 + 版本成对契约，写指针落盘前的统一入口）：current/previous 的版本为空
     * 而所指 jar 可读时，按 manifest 的 Implementation-Version 补齐——首启建指针、翻转抄写、
     * 回退还原都经 store()，空版本不再顺着翻转/回退链传递（回退目标版本空 = 旧核起跑后
     * 版本对账无从做起）。jar 不可读（缺失/目录/无 manifest）保持原值，缺失本身由存在性
     * 检查按各自路径处置，这里不造值。
     */
    private void fillMissingVersions() {
        if (isEmpty(currentVersion)) {
            currentVersion = fillVersion(KEY_CURRENT, current);
        }
        if (isEmpty(previousVersion)) {
            previousVersion = fillVersion(KEY_PREVIOUS, previous);
        }
    }

    /** 目录形态的「无法补版本」提示按路径只打一次（记账每次启动都写指针，不去重会刷屏）。
     *  静态集合随类走：冻结引导层与实现分属两个类加载器、各持一份——同一目录路径每个
     *  JVM 最多各打一次，语义不变。 */
    private static final Set<String> VERSION_WARN_DEDUPED = ConcurrentHashMap.newKeySet();

    private String fillVersion(String key, String jarPath) {
        if (isEmpty(jarPath)) {
            return null;
        }
        if (!jarPath.endsWith(".jar")) {
            if (VERSION_WARN_DEDUPED.add(jarPath)) {
                SupervisorLog.warn("指针版本键 " + key + " 未补齐：所指位置不是 jar"
                        + "（目录形态无 manifest 版本真相源）: " + jarPath);
            }
            return null;
        }
        try (JarFile jarFile = new JarFile(Paths.get(jarPath).toFile())) {
            Manifest manifest = jarFile.getManifest();
            String version = manifest == null ? null
                    : manifest.getMainAttributes().getValue(Attributes.Name.IMPLEMENTATION_VERSION);
            if (isEmpty(version)) {
                SupervisorLog.warn("指针版本键 " + key + " 未补齐：jar manifest 缺"
                        + " Implementation-Version（制品缺陷，请核查该 jar 的打包）: " + jarPath);
                return null;
            }
            return version;
        } catch (IOException | InvalidPathException unreadable) {
            Path normalized;
            try {
                normalized = Paths.get(jarPath);
            } catch (InvalidPathException unparsable) {
                return null;
            }
            if (Files.isRegularFile(normalized)) {
                SupervisorLog.warn("指针版本键 " + key + " 未补齐：jar 读取失败（制品损坏？）: "
                        + jarPath + " - " + unreadable.getMessage());
            } else {
                // 悬空指针是真实的异常现场（版本为空说明该 jar 从未真正就位过），如实补一行
                SupervisorLog.warn("指针版本键 " + key + " 未补齐：所指文件不存在（悬空指针）: "
                        + jarPath);
            }
            return null;
        }
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    /**
     * 切换翻转（§6.6，内存侧）：previous ← current，current ← 新核，switch 五键就位
     * （目标 sha256 一并落指针，VERIFYING 期间每次起核前复核）。
     * 持久化由调用方紧接着调 {@link #store()} 一次原子完成。
     */
    public void flipForSwitch(String targetJar, String targetVersion, int requiredAbi, String planId,
            String targetSha256) {
        this.previous = this.current;
        this.previousVersion = this.currentVersion;
        this.current = targetJar;
        this.currentVersion = targetVersion;
        this.switchState = SWITCH_STATE_VERIFYING;
        this.switchTargetVersion = targetVersion;
        this.switchRequiredAbi = requiredAbi;
        this.switchPlanId = planId;
        this.switchTargetSha256 = targetSha256;
    }

    /**
     * 验证成功收尾（内存侧）：只清 {@code switchState} 与
     * {@code switchRequiredAbi}；{@code switchTargetVersion} / {@code switchPlanId} 留存为
     * 「最近一次成功切换的计划」——新核事后才宣告 UPGRADE_ROLLBACK 时（升级已完成、计划
     * 已收尾），回退告知旧核仍需 planId 对账，丢了它旧核不知道该作废什么，会把同一个坏
     * 计划再请求一遍。持久化由调用方 {@link #store()} 一次原子完成。
     */
    public void settleSwitchSuccess() {
        this.switchState = SWITCH_STATE_NONE;
        this.switchRequiredAbi = 0;
    }

    /**
     * 回退/翻回落盘后的切换档案处置（「档案等旧核 BOOT_OK 后才清」的落盘半边）：档案三键齐 →
     * 保留档案并置回 VERIFYING——告知写入与旧核读到之间 supervisor 崩溃时，重启续验凭档案
     * 补发失败告知（档案回退当时就清，旧核计划悬挂无从对账）；档案等旧核 BOOT_OK 后由监护
     * 侧清理。三键条件与 load 的验证态整体性检查同口径——缺键时置 VERIFYING 落盘等于制造
     * 一个下次启动被自己隔离的指针，档案不齐（旧形态/无计划）只能全清。
     */
    public void settleRollbackArchive() {
        if (switchTargetVersion != null && switchPlanId != null && switchTargetSha256 != null) {
            this.switchState = SWITCH_STATE_VERIFYING;
        } else {
            clearSwitch();
        }
    }

    /** 全清 switch 五键（回退完成 / 底稿重置用）。持久化由调用方 {@link #store()}。 */
    public void clearSwitch() {
        this.switchState = SWITCH_STATE_NONE;
        this.switchTargetVersion = null;
        this.switchRequiredAbi = 0;
        this.switchPlanId = null;
        this.switchTargetSha256 = null;
    }

    /**
     * 回退翻转（§6.6，内存侧）：current ← previous、previous 清空、switch 五键全清（回退已
     * 完成，成功档案随之失效）。previous 为空时不动 current（调用方先判断 {@link #canRollback()}）；
     * current 归一化成绝对路径（回退目标的存储形态与翻转目标一致，消费方只做字符串比较）。
     */
    public void flipForRollback() {
        if (previous == null || previous.isEmpty()) {
            return;
        }
        this.current = Paths.get(previous).toAbsolutePath().normalize().toString();
        this.currentVersion = this.previousVersion;
        this.previous = null;
        this.previousVersion = null;
        settleRollbackArchive();
    }

    /**
     * 引导层快速失败翻回（§4.5 安全网，内存侧）：current ← previous、previous 清空，
     * 但切换档案（目标版本/计划号）留存、切换态置回 VERIFYING。翻回的典型场景是「计划已
     * 成功、新实现却三连败」——台账停在成功而系统实际回到旧版，下代实现启动续验凭
     * 「当前版本 ≠ 留存目标版本」给将起的核补发切换失败告知，旧核的升级编排才能按回退
     * 收场；档案在这里被清掉，告知就无处可取。previous 为空时不动 current（调用方先判断
     * {@link #canRollback()}）。
     */
    public void flipForRollbackDuringFastFail() {
        if (previous == null || previous.isEmpty()) {
            return;
        }
        this.current = Paths.get(previous).toAbsolutePath().normalize().toString();
        this.currentVersion = this.previousVersion;
        this.previous = null;
        this.previousVersion = null;
        settleRollbackArchive();
    }

    /** 是否存在可回退目标（previous 非空且文件存在——文件没了的 previous 回退必败，不算数）。 */
    public boolean canRollback() {
        if (previous == null || previous.isEmpty()) {
            return false;
        }
        try {
            return Files.exists(Paths.get(previous));
        } catch (InvalidPathException brokenPath) {
            // load 期已拦非法路径串；这里只防绕过 load 构造的实例——存不成合法路径的 previous
            // 不可能是现实存在的文件，按不可回退处理
            return false;
        }
    }

    private static String required(Properties props, String key, Path path) {
        String value = props.getProperty(key);
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException("指针损坏（" + path + "）: 必填键缺失或为空: " + key);
        }
        return value;
    }

    private static String optional(Properties props, String key) {
        String value = props.getProperty(key);
        return value == null || value.isEmpty() ? null : value;
    }

    private static long requiredLong(Properties props, String key, Path path) {
        String raw = required(props, key, path);
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("指针损坏（" + path + "）: 键 " + key + " 不是整数: \"" + raw + "\"", e);
        }
    }

    private static long optionalLong(Properties props, String key) {
        String value = optional(props, key);
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("键 " + key + " 不是整数: \"" + value + "\"", e);
        }
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private static void fsyncDirectory(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
