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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;
import org.mockito.Mockito;

import com.ecat.core.EcatCore;
import com.ecat.core.State.StateManager;
import com.ecat.core.Supervisor.Protocol.ExitReason;

/**
 * IntegrationManager 重启入口契约：带原因重载把 ExitReason 原样传给重启器；
 * 旧 (int) 签名委托 RESTART_REQUESTED（页内重启的默认原因）。经替身重启器记录参数，不派生线程。
 */
public class IntegrationManagerRestartReasonTest {

    @Test
    public void restartSystemPassesReasonThroughAndLegacyDefaultsToRestartRequested() {
        EcatCore core = Mockito.mock(EcatCore.class);
        IntegrationManager manager = new IntegrationManager(core,
                Mockito.mock(IntegrationRegistry.class), Mockito.mock(StateManager.class));

        final List<String> calls = new ArrayList<String>();
        manager.setSystemRestarter(new SystemRestarter() {
            @Override
            public void scheduleRestart(ExitReason reason, int delaySeconds) {
                calls.add(reason.name() + ":" + delaySeconds);
            }
        });

        manager.restartSystem(ExitReason.SWITCH_CORE, 9);
        manager.restartSystem(4);

        assertEquals(Arrays.asList("SWITCH_CORE:9", "RESTART_REQUESTED:4"), calls);
    }

    /**
     * 无参重载委托默认原因 RESTART_REQUESTED 与默认延迟（延迟值取
     * {@link SystemRestarter#getDefaultDelaySeconds()}，不得写死）；注入的替身经
     * {@code getSystemRestarter()} 只读透出且为同一实例。
     */
    @Test
    public void restartSystemNoArgUsesDefaultDelayAndRestarterRoundTrips() {
        EcatCore core = Mockito.mock(EcatCore.class);
        IntegrationManager manager = new IntegrationManager(core,
                Mockito.mock(IntegrationRegistry.class), Mockito.mock(StateManager.class));

        final List<String> calls = new ArrayList<String>();
        SystemRestarter restarter = new SystemRestarter() {
            @Override
            public void scheduleRestart(ExitReason reason, int delaySeconds) {
                calls.add(reason.name() + ":" + delaySeconds);
            }
        };
        manager.setSystemRestarter(restarter);

        manager.restartSystem();

        assertEquals("无参重载 = RESTART_REQUESTED + 默认延迟（页内重启口径）",
            Arrays.asList("RESTART_REQUESTED:" + SystemRestarter.getDefaultDelaySeconds()), calls);
        assertSame("getSystemRestarter 只读透出注入的替身", restarter, manager.getSystemRestarter());
    }
}
