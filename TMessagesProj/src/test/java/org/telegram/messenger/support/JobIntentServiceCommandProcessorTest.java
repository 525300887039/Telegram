package org.telegram.messenger.support;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class JobIntentServiceCommandProcessorTest {

    private static class FakeWorkItem implements JobIntentService.GenericWorkItem {
        final String id;
        final AtomicBoolean completed = new AtomicBoolean(false);

        FakeWorkItem(String id) {
            this.id = id;
        }

        @Override
        public Intent getIntent() {
            return null;
        }

        @Override
        public void complete() {
            completed.set(true);
        }
    }

    private static class TestJobIntentService extends JobIntentService {
        private final ExecutorService workExecutor;
        private final ExecutorService mainExecutor;
        private final Queue<FakeWorkItem> queue = new ArrayDeque<>();
        private final Runnable onHandleAction;
        final List<String> handledIds = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<String> workThreadName = new AtomicReference<>();
        final AtomicReference<String> finishThreadName = new AtomicReference<>();
        final AtomicInteger processorFinishedCount = new AtomicInteger();
        final CountDownLatch finishedLatch = new CountDownLatch(1);
        private FakeWorkItem currentItem;

        TestJobIntentService(ExecutorService workExecutor, ExecutorService mainExecutor, Runnable onHandleAction) {
            this.workExecutor = workExecutor;
            this.mainExecutor = mainExecutor;
            this.onHandleAction = onHandleAction;
        }

        synchronized void enqueueFake(FakeWorkItem item) {
            queue.add(item);
        }

        @Override
        ExecutorService getWorkExecutor() {
            return workExecutor;
        }

        @Override
        void postProcessorFinished() {
            mainExecutor.execute(this::processorFinished);
        }

        @Override
        synchronized GenericWorkItem dequeueWork() {
            currentItem = queue.poll();
            return currentItem;
        }

        @Override
        protected void onHandleWork(Intent intent) {
            workThreadName.set(Thread.currentThread().getName());
            if (currentItem != null) {
                handledIds.add(currentItem.id);
            }
            if (onHandleAction != null) {
                onHandleAction.run();
            }
        }

        @Override
        void processorFinished() {
            finishThreadName.set(Thread.currentThread().getName());
            mCurProcessor = null;
            processorFinishedCount.incrementAndGet();
            finishedLatch.countDown();
        }
    }

    @Test
    public void drainsQueueOnBackgroundExecutorAndCallsProcessorFinishedOnMainThread() throws Exception {
        ExecutorService workExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-job-worker"));
        ExecutorService mainExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-job-main"));
        try {
            TestJobIntentService service = new TestJobIntentService(workExecutor, mainExecutor, null);
            FakeWorkItem item1 = new FakeWorkItem("work-1");
            FakeWorkItem item2 = new FakeWorkItem("work-2");
            service.enqueueFake(item1);
            service.enqueueFake(item2);

            service.ensureProcessorRunningLocked(false);

            assertTrue("processorFinished was not called", service.finishedLatch.await(5, TimeUnit.SECONDS));
            assertEquals(2, service.handledIds.size());
            assertEquals("work-1", service.handledIds.get(0));
            assertEquals("work-2", service.handledIds.get(1));
            assertTrue(item1.completed.get());
            assertTrue(item2.completed.get());
            assertEquals("test-job-worker", service.workThreadName.get());
            assertEquals("test-job-main", service.finishThreadName.get());
            assertEquals(1, service.processorFinishedCount.get());
            assertNull(service.mCurProcessor);
        } finally {
            workExecutor.shutdownNow();
            mainExecutor.shutdownNow();
        }
    }

    @Test
    public void cancelBeforeStartStillInvokesProcessorFinishedOnce() throws Exception {
        ExecutorService workExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-job-worker"));
        ExecutorService mainExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-job-main"));
        try {
            CountDownLatch blockerStarted = new CountDownLatch(1);
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            workExecutor.submit(() -> {
                blockerStarted.countDown();
                try {
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

            TestJobIntentService service = new TestJobIntentService(workExecutor, mainExecutor, null);
            service.setInterruptIfStopped(true);
            service.enqueueFake(new FakeWorkItem("queued-work"));

            service.ensureProcessorRunningLocked(false);
            assertTrue(service.doStopCurrentWork());

            assertTrue("processorFinished was not called on queued cancel", service.finishedLatch.await(5, TimeUnit.SECONDS));
            releaseBlocker.countDown();
            workExecutor.shutdown();
            assertTrue(workExecutor.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(0, service.handledIds.size());
            assertEquals(1, service.processorFinishedCount.get());
            assertEquals("test-job-main", service.finishThreadName.get());
            assertNull(service.mCurProcessor);
        } finally {
            workExecutor.shutdownNow();
            mainExecutor.shutdownNow();
        }
    }

    @Test
    public void cancelDuringExecutionInterruptsWhenInterruptIfStoppedIsTrue() throws Exception {
        ExecutorService workExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-job-worker"));
        ExecutorService mainExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-job-main"));
        try {
            CountDownLatch workStarted = new CountDownLatch(1);
            AtomicBoolean interrupted = new AtomicBoolean(false);

            TestJobIntentService service = new TestJobIntentService(workExecutor, mainExecutor, () -> {
                workStarted.countDown();
                try {
                    new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                }
            });
            service.setInterruptIfStopped(true);
            FakeWorkItem item1 = new FakeWorkItem("running-work");
            FakeWorkItem item2 = new FakeWorkItem("skipped-work");
            service.enqueueFake(item1);
            service.enqueueFake(item2);

            service.ensureProcessorRunningLocked(false);
            assertTrue("Worker did not start", workStarted.await(5, TimeUnit.SECONDS));

            assertTrue(service.doStopCurrentWork());

            assertTrue("processorFinished was not called", service.finishedLatch.await(5, TimeUnit.SECONDS));
            assertTrue("Running work should be interrupted", interrupted.get());
            assertTrue(service.isStopped());
            assertEquals(1, service.handledIds.size());
            assertEquals("running-work", service.handledIds.get(0));
            assertFalse("Second work item should not run after stop", item2.completed.get());
            assertEquals(1, service.processorFinishedCount.get());
            assertNull(service.mCurProcessor);
        } finally {
            workExecutor.shutdownNow();
            mainExecutor.shutdownNow();
        }
    }
}
