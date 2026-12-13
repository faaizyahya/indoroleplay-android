package com.nvidia.devtech;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class NativeEventThreadTerminationTest {
    private static final long TIMEOUT_SECONDS = 5;

    public static void main(String[] args) throws Exception {
        waitsForNativeThreadExitAndRestoresInterruption();
        System.out.println("NativeEventThreadTerminationTest: 1 case passed");
    }

    private static void waitsForNativeThreadExitAndRestoresInterruption() throws Exception {
        NativeEventThreadTermination fence = new NativeEventThreadTermination();
        CountDownLatch captured = new CountDownLatch(1);
        CountDownLatch allowNativeReturn = new CountDownLatch(1);
        CountDownLatch waiterStarted = new CountDownLatch(1);
        CountDownLatch waiterFinished = new CountDownLatch(1);
        AtomicBoolean interruptRestored = new AtomicBoolean();

        Thread nativeThread = new Thread(() -> {
            fence.captureCurrentThread();
            captured.countDown();
            awaitUninterruptibly(allowNativeReturn);
        }, "NVEvent");
        nativeThread.start();
        require(captured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "event thread capture timed out");

        Thread waiter = new Thread(() -> {
            waiterStarted.countDown();
            fence.awaitTermination();
            interruptRestored.set(Thread.currentThread().isInterrupted());
            waiterFinished.countDown();
        }, "runtime-cleanup-test");
        waiter.start();
        require(waiterStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "cleanup waiter did not start");
        awaitWaitingState(waiter);
        require(waiterFinished.getCount() == 1, "cleanup returned while native thread was still alive");

        waiter.interrupt();
        awaitWaitingState(waiter);
        require(waiterFinished.getCount() == 1, "interrupted cleanup returned before native exit");

        allowNativeReturn.countDown();
        require(waiterFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "cleanup did not finish after native exit");
        nativeThread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        waiter.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        require(!nativeThread.isAlive(), "native event test thread leaked");
        require(!waiter.isAlive(), "cleanup test thread leaked");
        require(interruptRestored.get(), "cleanup worker interrupt status was not restored");
    }

    private static void awaitWaitingState(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (thread.getState() != Thread.State.WAITING) {
            if (!thread.isAlive()) throw new AssertionError("thread exited before reaching wait");
            if (System.nanoTime() >= deadline) throw new AssertionError("thread did not reach wait state");
            Thread.yield();
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try { latch.await(); break; }
            catch (InterruptedException ignored) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
