package com.hyper.podsrx.hook;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import org.junit.Test;
import static org.junit.Assert.*;

public class ConversationTimersTest {
    private record Task(long due, Runnable callback) {}

    private final PriorityQueue<Task> queue = new PriorityQueue<>(Comparator.comparingLong(Task::due));
    private final List<Long> heartbeats = new ArrayList<>();
    private long now;
    private int checks;
    private boolean releaseOnCheck;
    private final ConversationTimers timers = new ConversationTimers(
        (callback, delay) -> queue.add(new Task(now + delay, callback)),
        callback -> queue.removeIf(task -> task.callback() == callback),
        this::refresh, () -> heartbeats.add(now));

    private void refresh() {
        checks++;
        if (releaseOnCheck) timers.stop();
    }

    private void advanceTo(long target) {
        while (!queue.isEmpty() && queue.peek().due() <= target) {
            Task task = queue.remove();
            now = task.due();
            task.callback().run();
        }
        now = target;
    }

    @Test public void periodicChecksCannotStarveHeartbeatsAcrossWatchdogIntervals() {
        timers.scheduleCheck();
        timers.onMediaAck();
        for (long due = 500; due <= 5_000; due += 500) {
            advanceTo(due);
            assertEquals(due / 250, checks);
            assertEquals(due / 500, heartbeats.size());
            assertEquals(due, (long) heartbeats.getLast());
            timers.onMediaAck();
        }
        timers.stop();
        assertTrue(queue.isEmpty());
    }

    @Test public void noHeartbeatBeforeStartAckOrWhileWaitingForAnAck() {
        timers.scheduleCheck();
        advanceTo(750);
        assertTrue(heartbeats.isEmpty());
        timers.onMediaAck();
        advanceTo(2_000);
        assertEquals(List.of(1_250L), heartbeats);
        assertEquals(8, checks);
        timers.onMediaAck();
        advanceTo(2_500);
        assertEquals(List.of(1_250L, 2_500L), heartbeats);
    }

    @Test public void releaseDuringCheckCancelsBothTimersBeforeNextOperation() {
        releaseOnCheck = true;
        timers.scheduleCheck();
        timers.onMediaAck();
        advanceTo(1_000);
        assertEquals(1, checks);
        assertTrue(heartbeats.isEmpty());
        assertTrue(queue.isEmpty());
        releaseOnCheck = false;
        timers.scheduleCheck();
        timers.onMediaAck();
        advanceTo(1_500);
        assertEquals(3, checks);
        assertEquals(List.of(1_500L), heartbeats);
    }
}
