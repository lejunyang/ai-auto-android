package dev.aiauto.displayd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/** 测试用途：验证采集开始时已在屏上的应用会被改道，且应用离开该屏后撤销，防止录到它在主屏的声音。 */
public class AudioRoutingTest {
    private final List<Set<Integer>> applied = new ArrayList<>();

    @Test public void routesAppsAlreadyOnTheDisplayOnce() throws Exception {
        AudioRouting routing = new AudioRouting(applied::add);
        assertTrue(routing.update(Set.of(10123)));
        assertFalse(routing.update(Set.of(10123)));
        assertEquals(List.of(Set.of(10123)), applied);
    }

    @Test public void withdrawsAppsThatLeaveTheDisplay() throws Exception {
        AudioRouting routing = new AudioRouting(applied::add);
        routing.update(Set.of(10123, 10124));
        routing.update(Set.of(10124));
        routing.update(Set.of());
        assertEquals(List.of(Set.of(10123, 10124), Set.of(10124), Set.of()), applied);
    }

    @Test public void anEmptyDisplayNeedsNoCall() throws Exception {
        assertFalse(new AudioRouting(applied::add).update(Set.of()));
        assertTrue(applied.isEmpty());
    }

    @Test public void aFailedUpdateIsRetried() throws Exception {
        boolean[] fail = {true};
        AudioRouting routing = new AudioRouting(uids -> { if (fail[0]) throw new IllegalStateException(); applied.add(uids); });
        assertThrows(IllegalStateException.class, () -> routing.update(Set.of(10123)));
        fail[0] = false;
        assertTrue(routing.update(Set.of(10123)));
        assertEquals(List.of(Set.of(10123)), applied);
    }
}
