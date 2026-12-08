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

package com.ecat.core.Integration;

import com.ecat.core.EcatCore;
import com.ecat.core.State.StateManager;
import com.ecat.core.Utils.YamlAtomicFileWriter;

import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * integrations.yml 锁范围与锁序的次序型确定性并发测试（设计 §9 #4 / 复审 Y9）。
 *
 * <p>被测不变量：
 * <ul>
 *   <li><b>读路径零文件锁</b>：save 持 configFileSync 期间（写段被闸住），load 的缓存命中与
 *       miss 两条路都必须在写方释放<b>之前</b>完成——读路径若新取 configFileSync 即超时红；</li>
 *   <li><b>锁序恒为 configFileSync → configParseLock</b>：解析锁被原生持有时，save 必须
 *       先进入 configFileSync（观察到持有文件锁、等待解析锁的组合态），随后在释放后完成——
 *       save 若改为先取解析锁（反转），观察到的组合态是「不持文件锁、直接等解析锁」即红；</li>
 *   <li><b>锁内缺席分支不得持解析锁取文件锁</b>（评审 S2）：load 在解析锁内遇文件缺席必须
 *       先 continue 退出锁、回到循环头再经 existsWithNoWriterInFlight 取文件锁——若漂移为
 *       「持解析锁直接取文件锁」（评审变异 R7），与 save 的锁序构成反向嵌套死锁面；</li>
 *   <li><b>缝有牙（§9 #6）</b>：闸门活在 newYamlAtomicFileWriter 缝的覆写里——写段闸门若没被
 *       触发（覆写静默失效），enteredWrite 等待超时先行红。</li>
 * </ul>
 *
 * <p>确定性手段：写段闸门 = CountDownLatch（不猜时间、只判事件序）；带超时完成断言
 * （Future.get / join 有界等待，超时即红）；A 的最终释放放 finally，任何断言失败不悬挂线程。
 * 无 Thread.sleep 同步。
 *
 * @author coffee
 */
public class IntegrationsYmlOrderedConcurrencyTest {

    private static final String FILE_SYNC_YML =
        "version: \"4.0\"\n"
        + "integrations:\n"
        + "  com.ecat:seeded:\n"
        + "    groupId: com.ecat\n"
        + "    artifactId: seeded\n"
        + "    version: \"1.0.0\"\n"
        + "    enabled: true\n"
        + "    state: RUNNING\n";

    private static final long GATE_TIMEOUT_S = 30;
    private static final long READ_COMPLETE_TIMEOUT_S = 10;
    private static final long OBSERVE_TIMEOUT_S = 10;

    private File testDir;
    private File configFile;
    private IntegrationManager manager;
    /** 写段闸门（随用例重置）：writer 进入替换段即计数、等到放行才继续。 */
    private CountDownLatch enteredWrite;
    private CountDownLatch releaseWrite;

    @Before
    public void setUp() throws Exception {
        testDir = new File("target", ".ecat-yml-ordered-concurrency");
        deleteRecursively(testDir);
        assertTrue("测试目录创建失败: " + testDir, testDir.mkdirs() || testDir.exists());
        configFile = new File(testDir, "core/integrations.yml");
        assertTrue(configFile.getParentFile().mkdirs() || configFile.getParentFile().exists());
        enteredWrite = new CountDownLatch(1);
        releaseWrite = new CountDownLatch(1);

        // 路径经 5 参构造器注入；存储经工厂缝替换为写段带闸门的子类（缝有牙的载体）
        manager = new GatedStoreManager(mock(EcatCore.class), new IntegrationRegistry(), mock(StateManager.class),
            configFile.getAbsolutePath(), testDir.getAbsolutePath() + "/integrations/%s.yml");
    }

    @After
    public void tearDown() throws Exception {
        // 任何用例路径下先放行写段闸门，防残留线程悬挂
        releaseWrite.countDown();
        deleteRecursively(testDir);
    }

    /**
     * 写方在替换段被闸住（持 configFileSync）时，读方缓存命中必须在释放前完成：
     * 命中路径不取任何锁，若读路径漂移为新取 configFileSync，本次读将等到写方放行后
     * 才返回——「完成早于放行」的断言即红。
     */
    @Test
    public void cacheHitReadCompletesWhileWriterGatedInWritePhase() throws Exception {
        seed(FILE_SYNC_YML);

        Thread writer = startGatedSave("com.ecat:hit");
        assertTrue("缝有牙：写段闸门未被触发（newYamlAtomicFileWriter 覆写静默失效）",
            enteredWrite.await(GATE_TIMEOUT_S, TimeUnit.SECONDS));

        // 写方此刻持 configFileSync 闸在写段；save 的 RMW load 已把种子内容填入缓存
        Map<String, Map<String, Object>> read = readBounded(
            "缓存命中读未在写方持 configFileSync 期间完成——读路径取了文件锁");
        assertTrue("命中读应返回写方落盘前的完整快照",
            ((Map<?, ?>) read.get("integrations")).containsKey("com.ecat:seeded"));
        assertFalse("命中读不得包含写方尚未落盘的新条目",
            ((Map<?, ?>) read.get("integrations")).containsKey("com.ecat:hit"));

        finishGatedSave(writer);
        assertTrue("放行后 yml 应含写方条目", readDiskYml().contains("com.ecat:hit"));
    }

    /**
     * 同一场景的 miss 路：写方闸住期间外部改文件（stat 戳必变），读方必须重解析并在释放前完成
     * ——miss 路只取 configParseLock（写方未持有），若读路径漂移为新取 configFileSync 即红。
     */
    @Test
    public void cacheMissReadCompletesWhileWriterGatedInWritePhase() throws Exception {
        seed(FILE_SYNC_YML);

        Thread writer = startGatedSave("com.ecat:miss");
        assertTrue("缝有牙：写段闸门未被触发（newYamlAtomicFileWriter 覆写静默失效）",
            enteredWrite.await(GATE_TIMEOUT_S, TimeUnit.SECONDS));

        // 外部写方不受 configFileSync 约束：替换种子文件使写方实例的缓存过期
        String mutated = FILE_SYNC_YML.replace("    state: RUNNING\n",
            "    state: RUNNING\n"
            + "  com.ecat:external:\n"
            + "    groupId: com.ecat\n"
            + "    artifactId: external\n"
            + "    version: \"1.0.0\"\n"
            + "    enabled: true\n"
            + "    state: RUNNING\n");
        seed(mutated);

        Map<String, Map<String, Object>> read = readBounded(
            "缓存 miss 读未在写方持 configFileSync 期间完成——读路径取了文件锁");
        assertTrue("miss 读应解析出外部新条目",
            ((Map<?, ?>) read.get("integrations")).containsKey("com.ecat:external"));

        finishGatedSave(writer);
    }

    /**
     * 反向无反转：解析锁被原生持有时（B 原生 synchronized 持 configParseLock），save（A）
     * 必须能先进入 configFileSync——经 ThreadMXBean 观察到「A 持有文件锁 ∧ 等待解析锁」
     * 这一组合态；锁序若反转（save 先取解析锁），A 观察到的是「不持文件锁、在入口等解析锁」，
     * 组合态永不出现即红。观察后释放 B，A 完成落盘。
     */
    @Test
    public void saveEntersFileSyncWhileParseLockRawHeld() throws Exception {
        seed(FILE_SYNC_YML);

        IntegrationConfigStore store = manager.store();
        int fileSyncId = System.identityHashCode(store.configFileSync);
        int parseLockId = System.identityHashCode(store.configParseLock);

        // B：原生持有解析锁（同包直达锁对象）；放行前不松手
        CountDownLatch parseLockHeld = new CountDownLatch(1);
        CountDownLatch releaseParseLock = new CountDownLatch(1);
        Thread parseLockHolder = new Thread(() -> {
            synchronized (store.configParseLock) {
                parseLockHeld.countDown();
                try {
                    releaseParseLock.await(GATE_TIMEOUT_S, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "ordered-raw-parse-lock-holder");
        parseLockHolder.start();
        assertTrue("前置：B 未按预期持有解析锁", parseLockHeld.await(GATE_TIMEOUT_S, TimeUnit.SECONDS));

        // 使 A 的 save 内部 load 必走 miss：此前的 load 次数为零、缓存为空，首次 load 必然
        // miss（评审 C3：同长度原地改写只差 mtime 毫秒并不可靠，此处重写只是让 B 持锁期间
        // 盘面有外部变更语义，不承担 miss 判据）
        seed(FILE_SYNC_YML.replace("1.0.0", "1.0.1"));

        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        Thread writer = startGatedSave("com.ecat:ordered");
        try {
            // 有界轮询判终态：等 A 到达「持文件锁、等解析锁」的稳定组合态（awaitility 条件轮询）
            Awaitility.await("观察 A 持 configFileSync 且等待 configParseLock")
                .atMost(OBSERVE_TIMEOUT_S, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS)
                .untilAsserted(() -> {
                    ThreadInfoView view = threadState(mx, writer, fileSyncId, parseLockId);
                    assertTrue("save 线程应在某个监视器上受阻塞（实际 state=" + view.state + "）",
                        view.waitedOn >= 0);
                    assertEquals("save 应持 configFileSync 进入临界区后等待 configParseLock"
                            + "（锁序反转时此组合态不出现：waitedOn=" + view.waitedOn
                            + ", ownedFileSync=" + view.ownedFileSyncId + "）",
                        fileSyncId, view.ownedFileSyncId);
                    assertEquals("save 等待的应是 configParseLock",
                        parseLockId, view.waitedOn);
                });

            assertEquals("B 持锁期间写段闸门不得已被触发（A 尚在 load，未到写段）",
                1L, enteredWrite.getCount());

            // A 已过解析段进入写段闸门：放行让 save 落盘收尾
            releaseWrite.countDown();
        } finally {
            releaseParseLock.countDown();
            writer.join(GATE_TIMEOUT_S * 1000L);
        }
        assertFalse("释放解析锁后 save 必须完成", writer.isAlive());
        assertEquals("缝有牙：save 的写段必须真正经过注入 writer（闸门计数归零）",
            0L, enteredWrite.getCount());
        assertTrue("落盘应含 save 条目", readDiskYml().contains("com.ecat:ordered"));
        parseLockHolder.join(GATE_TIMEOUT_S * 1000L);
    }

    /**
     * 锁内缺席分支的锁序（评审 S2，代码地图 §J3 #1 点名的最易破点）：load 在解析锁内遇
     * 文件缺席时必须先 continue 退出解析锁、回到循环头在「不持解析锁」的前提下经
     * existsWithNoWriterInFlight 取文件锁——若漂移为「持解析锁直接取文件锁」（评审变异 R7），
     * 与 save 的 fileSync → parseLock 顺序构成反向嵌套死锁面。
     *
     * <p>构造（时序敏感，按序）：A 先行——RMW load 完成解析后闸在写段（持 configFileSync）；
     * B 原生持 configParseLock；外部变长改文件使 A 填的缓存必过期（不依赖 mtime 毫秒粒度）；
     * 读者 R 调 load——先过「文件在」检查、阻塞于解析锁；主线程删文件、放行 B → R 在解析锁内
     * 遇缺席。原版：R 退出解析锁后在循环头等文件锁（不持解析锁）；R7 变异：R 持解析锁等
     * 文件锁——组合态断言（ThreadMXBean，与反向用例同手法）区分。
     */
    @Test
    public void inLockAbsentBranchTakesFileLockWithoutHoldingParseLock() throws Exception {
        seed(FILE_SYNC_YML);

        IntegrationConfigStore store = manager.store();
        int fileSyncId = System.identityHashCode(store.configFileSync);
        int parseLockId = System.identityHashCode(store.configParseLock);

        // A 先行：其 RMW load 完成解析、随后闸在写段（持 configFileSync）——闸门触发即缝有牙
        Thread writer = startGatedSave("com.ecat:absent");
        assertTrue("缝有牙：写段闸门未被触发（newYamlAtomicFileWriter 覆写静默失效）",
            enteredWrite.await(GATE_TIMEOUT_S, TimeUnit.SECONDS));

        // B：原生持有解析锁（同包直达锁对象）；R 到来前先就位
        CountDownLatch parseLockHeld = new CountDownLatch(1);
        CountDownLatch releaseParseLock = new CountDownLatch(1);
        Thread parseLockHolder = new Thread(() -> {
            synchronized (store.configParseLock) {
                parseLockHeld.countDown();
                try {
                    releaseParseLock.await(GATE_TIMEOUT_S, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "ordered-raw-parse-lock-holder-absent");
        parseLockHolder.start();
        assertTrue("前置：B 未按预期持有解析锁", parseLockHeld.await(GATE_TIMEOUT_S, TimeUnit.SECONDS));

        // 外部变长改文件（size 变化）→ A 填的缓存必过期，miss 不依赖 mtime 毫秒粒度（评审 C3 教训）
        seed(FILE_SYNC_YML.replace("    state: RUNNING\n",
            "    state: RUNNING\n    note: miss-forcer\n"));

        // 读者 R：文件此时尚未删——先过「文件在」检查、阻塞于解析锁
        AtomicReference<Map<String, Map<String, Object>>> readResult = new AtomicReference<>();
        AtomicReference<Throwable> readError = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                readResult.set(manager.loadIntegrationsConfig());
            } catch (Throwable t) {
                readError.set(t);
            }
        }, "ordered-absent-reader");
        reader.start();

        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        try {
            // 阶段 1：R 必须先阻塞在解析锁上（缺席发生在 R 已过「文件在」检查之后）
            Awaitility.await("前置：读者应阻塞在 configParseLock 上")
                .atMost(OBSERVE_TIMEOUT_S, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS)
                .untilAsserted(() -> {
                    ThreadInfoView view = threadState(mx, reader, fileSyncId, parseLockId);
                    assertEquals("读者应阻塞在 configParseLock（实际 state=" + view.state
                            + ", waitedOn=" + view.waitedOn + "）",
                        parseLockId, view.waitedOn);
                });

            // R 阻塞期间删文件：让 R 在解析锁内遇到缺席分支
            Files.delete(configFile.toPath());
        } finally {
            releaseParseLock.countDown();
        }

        // 阶段 2（评审 S2 牙）：R 处理锁内缺席后等待文件锁，此刻不得持有解析锁
        Awaitility.await("观察 R 等待 configFileSync 且不持 configParseLock")
            .atMost(OBSERVE_TIMEOUT_S, TimeUnit.SECONDS)
            .pollInterval(20, TimeUnit.MILLISECONDS)
            .untilAsserted(() -> {
                ThreadInfoView view = threadState(mx, reader, fileSyncId, parseLockId);
                assertEquals("缺席分支处理后应等在 configFileSync 上（A 持文件锁闸在写段）"
                        + ": waitedOn=" + view.waitedOn + ", state=" + view.state,
                    fileSyncId, view.waitedOn);
                assertEquals("等文件锁时不得持有解析锁——锁内缺席分支持锁取文件锁即 R7 变异形态"
                        + "（与 save 的 fileSync→parseLock 反向嵌套）: ownedParseLock="
                        + view.ownedParseLockId,
                    -1, view.ownedParseLockId);
            });

        // 放行写段：A 落盘（文件回来）、R 获得文件锁后重读——读到 A 写回的完整内容
        releaseWrite.countDown();
        reader.join(GATE_TIMEOUT_S * 1000L);
        writer.join(GATE_TIMEOUT_S * 1000L);
        assertFalse("读者未在有界窗口内完成", reader.isAlive());
        assertFalse("写方未在有界窗口内完成", writer.isAlive());
        assertNull("读者不得抛异常: " + readError.get(), readError.get());
        assertTrue("R 最终读到 A 落盘后的完整配置（含写方条目）",
            ((Map<?, ?>) readResult.get().get("integrations")).containsKey("com.ecat:absent"));
        assertEquals("缝有牙：写段闸门必须归零（A 真正经过注入 writer）", 0L, enteredWrite.getCount());
        assertTrue("落盘应含写方条目", readDiskYml().contains("com.ecat:absent"));
        parseLockHolder.join(GATE_TIMEOUT_S * 1000L);
    }

    // ==================== 夹具：写段带闸门的存储缝 ====================

    /** 写段闸门 writer：进入替换段计数、等放行——闸门触发本身即缝有牙断言（覆写静默失效=等待超时红）。 */
    private static final class GatedWriter extends YamlAtomicFileWriter {
        private final CountDownLatch enteredWrite;
        private final CountDownLatch releaseWrite;

        GatedWriter(CountDownLatch enteredWrite, CountDownLatch releaseWrite) {
            this.enteredWrite = enteredWrite;
            this.releaseWrite = releaseWrite;
        }

        @Override
        protected void moveAtomicallyWithRetry(File tmpFile, File targetFile) throws java.io.IOException {
            enteredWrite.countDown();
            try {
                if (!releaseWrite.await(GATE_TIMEOUT_S, TimeUnit.SECONDS)) {
                    throw new java.io.IOException("写段闸门超时未被放行（测试自身缺陷或覆写失效）");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException("写段闸门等待被中断", e);
            }
            super.moveAtomicallyWithRetry(tmpFile, targetFile);
        }
    }

    /** 门面子类：经工厂缝返回写段带闸门的 ConfigStore 子类（原 newYamlAtomicFileWriter 缝的新名分）。 */
    private final class GatedStoreManager extends IntegrationManager {
        GatedStoreManager(EcatCore core, IntegrationRegistry registry, StateManager stateManager,
            String integrationsConfigPath, String integrationItemPath) {
            super(core, registry, stateManager, integrationsConfigPath, integrationItemPath);
        }

        @Override
        IntegrationConfigStore newIntegrationConfigStore(String integrationsConfigPath, String integrationItemPath) {
            return new IntegrationConfigStore(integrationsConfigPath, integrationItemPath) {
                @Override
                YamlAtomicFileWriter newYamlAtomicFileWriter() {
                    return new GatedWriter(enteredWrite, releaseWrite);
                }
            };
        }
    }

    /** 启动闸门化 save 线程（A）：写段会在闸门处停住，直到 releaseWrite 放行。 */
    private Thread startGatedSave(String coordinate) {
        Thread writer = new Thread(() -> {
            Map<String, Object> entry = new java.util.LinkedHashMap<>();
            entry.put("groupId", "com.ecat");
            entry.put("artifactId", "gated");
            entry.put("version", "1.0.0");
            entry.put("enabled", true);
            entry.put("state", "RUNNING");
            manager.saveIntegrationConfig(coordinate, entry);
        }, "ordered-gated-save");
        writer.start();
        return writer;
    }

    /** 放行写段闸门并收尾：join 有界，超时即红（finally 语义由 @After 兜底再放行一次）。 */
    private void finishGatedSave(Thread writer) throws Exception {
        releaseWrite.countDown();
        writer.join(GATE_TIMEOUT_S * 1000L);
        assertFalse("写方未在有界窗口内完成（测试自身缺陷）", writer.isAlive());
    }

    /** 有界读：读路径若取了写方持有的 configFileSync，超时即红（而不是测试悬挂）。 */
    private Map<String, Map<String, Object>> readBounded(String timeoutMessage) throws Exception {
        ExecutorService reader = Executors.newSingleThreadExecutor(r -> new Thread(r, "ordered-reader"));
        try {
            Future<Map<String, Map<String, Object>>> future = reader.submit(() -> manager.loadIntegrationsConfig());
            return future.get(READ_COMPLETE_TIMEOUT_S, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError(timeoutMessage, e);
        } finally {
            reader.shutdownNow();
        }
    }

    /** A 线程的锁观察视图：等待的监视器身份 + 持有的 configFileSync / configParseLock 身份（-1 = 未观察到）。 */
    private static final class ThreadInfoView {
        final String state;
        final int waitedOn;
        final int ownedFileSyncId;
        final int ownedParseLockId;

        ThreadInfoView(String state, int waitedOn, int ownedFileSyncId, int ownedParseLockId) {
            this.state = state;
            this.waitedOn = waitedOn;
            this.ownedFileSyncId = ownedFileSyncId;
            this.ownedParseLockId = ownedParseLockId;
        }
    }

    /** 经 ThreadMXBean 取线程的等待监视器与持有监视器（含 Object monitor，需 lockedMonitors=true）。 */
    private static ThreadInfoView threadState(ThreadMXBean mx, Thread thread, int fileSyncId, int parseLockId) {
        java.lang.management.ThreadInfo info =
            mx.getThreadInfo(new long[]{thread.getId()}, true, false)[0];
        if (info == null) {
            return new ThreadInfoView("terminated", -1, -1, -1);
        }
        LockInfo waited = info.getLockInfo();
        int waitedOn = waited != null ? waited.getIdentityHashCode() : -1;
        int ownedFileSync = -1;
        int ownedParseLock = -1;
        // 本类的两把锁都是 Object monitor：getLockedMonitors 即持有面（JDK8 无 getOwnedLocks）
        for (java.lang.management.MonitorInfo owned : info.getLockedMonitors()) {
            if (owned.getIdentityHashCode() == fileSyncId) {
                ownedFileSync = owned.getIdentityHashCode();
            }
            if (owned.getIdentityHashCode() == parseLockId) {
                ownedParseLock = owned.getIdentityHashCode();
            }
        }
        return new ThreadInfoView(info.getThreadState().name(), waitedOn, ownedFileSync, ownedParseLock);
    }

    private void seed(String content) throws Exception {
        Files.write(configFile.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private String readDiskYml() throws Exception {
        return new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (!file.delete()) {
            file.deleteOnExit();
        }
    }
}
