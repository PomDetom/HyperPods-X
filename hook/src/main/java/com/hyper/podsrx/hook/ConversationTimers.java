package com.hyper.podsrx.hook;

import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;

/** Main-looper callbacks for one media operation. Only media acknowledgements arm a heartbeat. */
final class ConversationTimers {
    private static final long CHECK_INTERVAL_MS = 250L;
    private static final long KEEPALIVE_INTERVAL_MS = 500L;

    private final ObjLongConsumer<Runnable> postDelayed;
    private final Consumer<Runnable> remove;
    private final Runnable check;
    private final Runnable keepalive;

    ConversationTimers(ObjLongConsumer<Runnable> postDelayed, Consumer<Runnable> remove,
                       Runnable refresh, Runnable keepalive) {
        this.postDelayed = postDelayed;
        this.remove = remove;
        this.keepalive = keepalive;
        this.check = () -> {
            // Refresh can release the operation and cancel the next check.
            scheduleCheck();
            refresh.run();
        };
    }

    void scheduleCheck() {
        postDelayed.accept(check, CHECK_INTERVAL_MS);
    }

    void onMediaAck() {
        postDelayed.accept(keepalive, KEEPALIVE_INTERVAL_MS);
    }

    void stop() {
        remove.accept(check);
        remove.accept(keepalive);
    }
}
