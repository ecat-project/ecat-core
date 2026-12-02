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

package com.ecat.core.Utils.Mdc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.MDC;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

/**
 * 周期任务包装（{@link TraceContext#wrapPeriodicRunnable}）的线程卫生契约：
 * 执行中 = 提交时上下文 + 当次新 traceId；执行后（含异常路径）= 线程 MDC 回到执行前。
 *
 * <p>为什么要在同线程直测：业务池只有 2 条线程被全部集成复用，执行后若残留当次上下文，
 * 会留在这条线程上被后续任何不经包装的工作继承（错误归因，比空上下文更糟）。而池层面的
 * 下一个包装任务会先 restore(clear+put) 把残留盖掉，所以在池上断言不出来——只能在这里锁。
 * 执行中的状态必须断言得与执行前不同，否则「还原」断言对一个什么都不做的包装器也成立。
 *
 * <p>同线程顺序调用，无并发、无等待，确定性。
 */
public class TraceContextWrapPeriodicTest {

    private static final String CTX_KEY = "bizTestCtx";

    @Before
    @After
    public void clearMdc() {
        MDC.clear();
    }

    /** 执行前线程自带的状态：调用方自己的 traceId 与上下文，与提交上下文完全不同，才能区分「还原到执行前」与「还原到提交态」。 */
    private static Map<String, String> occupyThread() {
        MDC.put(CTX_KEY, "outer");
        MDC.put(TraceContext.TRACE_ID_KEY, "outer-trace");
        return MDC.getCopyOfContextMap();
    }

    private static Map<String, String> submittedContext() {
        Map<String, String> submitted = new HashMap<>();
        submitted.put(CTX_KEY, "coord:test");
        return submitted;
    }

    @Test
    public void 执行中为提交上下文加新traceId_执行后线程MDC回到执行前() {
        Map<String, String> before = occupyThread();
        List<Map<String, String>> seen = new ArrayList<>();
        List<String> traceIds = new ArrayList<>();
        Runnable wrapped = TraceContext.wrapPeriodicRunnable(() -> {
            seen.add(MDC.getCopyOfContextMap());
            traceIds.add(TraceContext.getTraceId());
        }, submittedContext());

        wrapped.run();
        wrapped.run();

        // 执行中：必须是提交时上下文 + 当次新 traceId，确与执行前不同（否则下面的还原断言没有牙）
        for (int i = 0; i < 2; i++) {
            assertEquals("第 " + (i + 1) + " 次执行须看到提交时上下文", "coord:test", seen.get(i).get(CTX_KEY));
            assertNotNull("执行中须有当次 traceId", traceIds.get(i));
            assertEquals("traceId 须为 26 字符 ULID", 26, traceIds.get(i).length());
        }
        assertNotEquals("每次执行须换新 traceId", traceIds.get(0), traceIds.get(1));
        assertEquals("执行后线程 MDC 须回到执行前（不残留提交上下文与当次 traceId）",
            before, MDC.getCopyOfContextMap());
    }

    /** 异常路径：还原写在 finally 里，任务抛异常也不能把当次上下文留在池线程上；异常本身原样向调度器传播。 */
    @Test
    public void 任务抛异常时线程MDC仍回到执行前() {
        Map<String, String> before = occupyThread();
        Runnable wrapped = TraceContext.wrapPeriodicRunnable(() -> {
            throw new IllegalStateException("boom");
        }, submittedContext());

        try {
            wrapped.run();
            fail("任务异常须向调用方传播，不得吞");
        } catch (IllegalStateException expected) {
            assertEquals("boom", expected.getMessage());
        }
        assertEquals("异常路径执行后线程 MDC 须回到执行前", before, MDC.getCopyOfContextMap());
    }
}
