package org.telegram.messenger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class ImageLoaderHttpTaskTest {

    @Test
    public void executesInBackgroundAndPostsResultToCallbackThread() throws Exception {
        ExecutorService workerExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-http-worker"));
        ExecutorService callbackExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-main-callback"));
        try {
            CountDownLatch completed = new CountDownLatch(1);
            AtomicReference<String> workThreadName = new AtomicReference<>();
            AtomicReference<String> callbackThreadName = new AtomicReference<>();
            AtomicReference<String> receivedResult = new AtomicReference<>();
            AtomicInteger cancelledCount = new AtomicInteger();

            ImageLoader.HttpTask<String> task = new ImageLoader.HttpTask<String>() {
                @Override
                protected String doInBackground() {
                    workThreadName.set(Thread.currentThread().getName());
                    return "ok-payload";
                }

                @Override
                protected void onPostExecute(String result) {
                    callbackThreadName.set(Thread.currentThread().getName());
                    receivedResult.set(result);
                    completed.countDown();
                }

                @Override
                protected void onCancelled() {
                    cancelledCount.incrementAndGet();
                }

                @Override
                protected void postCallback(Runnable runnable) {
                    callbackExecutor.execute(runnable);
                }
            };

            task.execute(workerExecutor);
            assertTrue("Task did not complete in time", completed.await(5, TimeUnit.SECONDS));
            assertEquals("test-http-worker", workThreadName.get());
            assertEquals("test-main-callback", callbackThreadName.get());
            assertEquals("ok-payload", receivedResult.get());
            assertEquals(0, cancelledCount.get());
            assertFalse(task.isCancelled());
        } finally {
            workerExecutor.shutdownNow();
            callbackExecutor.shutdownNow();
        }
    }

    @Test
    public void cancelBeforeStartTriggersOnCancelledOnceWithoutRunningBackgroundWork() throws Exception {
        ExecutorService singleThreadExecutor = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch blockerStarted = new CountDownLatch(1);
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            singleThreadExecutor.submit(() -> {
                blockerStarted.countDown();
                try {
                    releaseBlocker.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

            AtomicInteger activeCounter = new AtomicInteger(1);
            AtomicBoolean backgroundRan = new AtomicBoolean(false);
            AtomicInteger postExecuteCount = new AtomicInteger(0);
            AtomicInteger cancelledCount = new AtomicInteger(0);
            CountDownLatch cancelledLatch = new CountDownLatch(1);

            ImageLoader.HttpTask<Boolean> queuedTask = new ImageLoader.HttpTask<Boolean>() {
                @Override
                protected Boolean doInBackground() {
                    backgroundRan.set(true);
                    return true;
                }

                @Override
                protected void onPostExecute(Boolean result) {
                    postExecuteCount.incrementAndGet();
                    activeCounter.decrementAndGet();
                }

                @Override
                protected void onCancelled() {
                    cancelledCount.incrementAndGet();
                    activeCounter.decrementAndGet();
                    cancelledLatch.countDown();
                }

                @Override
                protected void postCallback(Runnable runnable) {
                    runnable.run();
                }
            };

            queuedTask.execute(singleThreadExecutor);
            assertTrue(queuedTask.cancel(true));
            // Duplicate cancel must remain idempotent.
            queuedTask.cancel(true);

            assertTrue("Cancelled callback was not invoked", cancelledLatch.await(5, TimeUnit.SECONDS));
            releaseBlocker.countDown();
            singleThreadExecutor.shutdown();
            assertTrue(singleThreadExecutor.awaitTermination(5, TimeUnit.SECONDS));

            assertTrue(queuedTask.isCancelled());
            assertFalse("Queued task should not execute doInBackground after cancel", backgroundRan.get());
            assertEquals(0, postExecuteCount.get());
            assertEquals(1, cancelledCount.get());
            assertEquals(0, activeCounter.get());
        } finally {
            singleThreadExecutor.shutdownNow();
        }
    }

    @Test
    public void cancelDuringExecutionInterruptsWorkerAndInvokesOnCancelledOnce() throws Exception {
        ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch workStarted = new CountDownLatch(1);
            CountDownLatch cancelledLatch = new CountDownLatch(1);
            AtomicBoolean interrupted = new AtomicBoolean(false);
            AtomicInteger postExecuteCount = new AtomicInteger(0);
            AtomicInteger cancelledCount = new AtomicInteger(0);
            AtomicInteger activeCounter = new AtomicInteger(1);

            ImageLoader.HttpTask<Boolean> runningTask = new ImageLoader.HttpTask<Boolean>() {
                @Override
                protected Boolean doInBackground() {
                    workStarted.countDown();
                    try {
                        new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        interrupted.set(true);
                        Thread.currentThread().interrupt();
                    }
                    return false;
                }

                @Override
                protected void onPostExecute(Boolean result) {
                    postExecuteCount.incrementAndGet();
                    activeCounter.decrementAndGet();
                }

                @Override
                protected void onCancelled() {
                    cancelledCount.incrementAndGet();
                    activeCounter.decrementAndGet();
                    cancelledLatch.countDown();
                }

                @Override
                protected void postCallback(Runnable runnable) {
                    runnable.run();
                }
            };

            runningTask.execute(workerExecutor);
            assertTrue("Worker did not start", workStarted.await(5, TimeUnit.SECONDS));

            assertTrue(runningTask.cancel(true));
            runningTask.cancel(true);

            assertTrue("Cancelled callback was not invoked", cancelledLatch.await(5, TimeUnit.SECONDS));
            assertTrue("Worker thread should be interrupted by cancel(true)", interrupted.get());
            assertTrue(runningTask.isCancelled());
            assertEquals(0, postExecuteCount.get());
            assertEquals(1, cancelledCount.get());
            assertEquals(0, activeCounter.get());
        } finally {
            workerExecutor.shutdownNow();
        }
    }

    @Test
    public void cancelBeforeSubmitDoesNotDecrementCounterPrematurely() {
        AtomicInteger cancelledCount = new AtomicInteger(0);
        ImageLoader.HttpTask<Boolean> pendingTask = new ImageLoader.HttpTask<Boolean>() {
            @Override
            protected Boolean doInBackground() {
                return true;
            }

            @Override
            protected void onCancelled() {
                cancelledCount.incrementAndGet();
            }

            @Override
            protected void postCallback(Runnable runnable) {
                runnable.run();
            }
        };

        assertFalse(pendingTask.cancel(true));
        assertTrue(pendingTask.isCancelled());
        assertEquals("Pending unsubmitted task must not trigger onCancelled", 0, cancelledCount.get());
    }
}
