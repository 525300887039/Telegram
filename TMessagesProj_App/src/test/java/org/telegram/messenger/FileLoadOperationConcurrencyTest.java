package org.telegram.messenger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

public class FileLoadOperationConcurrencyTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private boolean originalLogsEnabled;
    private DispatchQueue2 originalStageQueue;
    private DispatchQueue2 originalDownloadQueue;
    private DispatchQueue2 originalFilesQueue;
    private DispatchQueue2 originalCompletionQueue;

    private TestDispatchQueue testStageQueue;
    private TestDispatchQueue testDownloadQueue;
    private TestDispatchQueue testFilesQueue;
    private TestDispatchQueue testCompletionQueue;

    private static final class TestDispatchQueue extends DispatchQueue2 {
        final ScheduledExecutorService executor;
        final AtomicInteger postedCount = new AtomicInteger();
        volatile Thread workerThread;

        TestDispatchQueue(String name) {
            super(name, false);
            this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                workerThread = t;
                return t;
            });
        }

        @Override
        public boolean postRunnable(Runnable runnable) {
            return postRunnable(runnable, 0);
        }

        @Override
        public boolean postRunnable(Runnable runnable, long delay) {
            postedCount.incrementAndGet();
            if (delay <= 0) {
                executor.execute(runnable);
            } else {
                executor.schedule(runnable, delay, TimeUnit.MILLISECONDS);
            }
            return true;
        }

        @Override
        public void cancelRunnable(Runnable runnable) {
            // No-op in test queue.
        }

        void shutdown() {
            executor.shutdownNow();
        }
    }

    @Before
    public void setUp() {
        originalLogsEnabled = BuildVars.LOGS_ENABLED;
        BuildVars.LOGS_ENABLED = false;
        originalStageQueue = Utilities.stageQueue;
        originalDownloadQueue = Utilities.downloadQueue;
        originalFilesQueue = FileLoadOperation.filesQueue;
        originalCompletionQueue = FileLoadOperation.completionQueue;

        testStageQueue = new TestDispatchQueue("test-stageQueue");
        testDownloadQueue = new TestDispatchQueue("test-downloadQueue");
        testFilesQueue = new TestDispatchQueue("test-filesQueue");
        testCompletionQueue = new TestDispatchQueue("test-completionQueue");

        Utilities.stageQueue = testStageQueue;
        Utilities.downloadQueue = testDownloadQueue;
        FileLoadOperation.filesQueue = testFilesQueue;
        FileLoadOperation.completionQueue = testCompletionQueue;
    }

    @After
    public void tearDown() {
        BuildVars.LOGS_ENABLED = originalLogsEnabled;
        Utilities.stageQueue = originalStageQueue;
        Utilities.downloadQueue = originalDownloadQueue;
        FileLoadOperation.filesQueue = originalFilesQueue;
        FileLoadOperation.completionQueue = originalCompletionQueue;

        testStageQueue.shutdown();
        testDownloadQueue.shutdown();
        testFilesQueue.shutdown();
        testCompletionQueue.shutdown();
    }

    @Test
    public void dedicatedQueuesAreDistinctFromStageAndFilesQueues() {
        assertNotNull(originalDownloadQueue);
        assertNotNull(originalCompletionQueue);
        assertNotSame(originalStageQueue, originalDownloadQueue);
        assertNotSame(originalFilesQueue, originalCompletionQueue);
        assertNotSame(originalStageQueue, originalCompletionQueue);
    }

    @Test
    public void connectionsManagerExposesTargetQueueOverloads() throws Exception {
        Method sendRequestSyncWithQueue = ConnectionsManager.class.getMethod(
                "sendRequestSync",
                TLObject.class,
                org.telegram.tgnet.RequestDelegate.class,
                org.telegram.tgnet.QuickAckDelegate.class,
                org.telegram.tgnet.WriteToSocketDelegate.class,
                int.class,
                int.class,
                int.class,
                boolean.class,
                DispatchQueue2.class
        );
        assertNotNull(sendRequestSyncWithQueue);

        Method cancelRequestWithQueue = ConnectionsManager.class.getMethod(
                "cancelRequest",
                int.class,
                boolean.class,
                Runnable.class,
                DispatchQueue2.class
        );
        assertNotNull(cancelRequestWithQueue);
    }

    @Test
    public void streamQueriesAndFailureCallbacksRunOnDownloadQueueNotStageQueue() throws Exception {
        FileLoadOperation op = createMinimalOperation();
        File tempFile = temporaryFolder.newFile("sample.temp");
        File finalFile = new File(temporaryFolder.getRoot(), "sample.bin");
        setField(op, "cacheFileTemp", tempFile);
        setField(op, "cacheFileFinal", finalFile);
        setField(op, "state", 1); // stateDownloading
        op.totalBytesCount = 1024 * 256;
        setField(op, "downloadedBytes", 1024L * 64);

        // Stream queries must run on downloadQueue and never touch stageQueue.
        File current = op.getCurrentFile();
        assertEquals(tempFile, current);

        long[] available = op.getDownloadedLengthFromOffset(0, 1024 * 128);
        assertEquals(1024L * 64, available[0]);
        assertEquals(0L, available[1]);

        CountDownLatch streamLatch = new CountDownLatch(1);
        AtomicReference<Thread> failThread = new AtomicReference<>();
        CountDownLatch failLatch = new CountDownLatch(1);
        op.setDelegate(new NoopDelegate() {
            @Override
            public void didFailedLoadingFile(FileLoadOperation operation, int state) {
                failThread.set(Thread.currentThread());
                failLatch.countDown();
            }
        });
        op.setStream(streamLatch::countDown, false, 0);
        op.onFail(true, 1);

        assertTrue("Expected failure callback on downloadQueue", failLatch.await(5, TimeUnit.SECONDS));
        assertTrue("Expected stream listener notification", streamLatch.await(5, TimeUnit.SECONDS));
        assertEquals(testDownloadQueue.workerThread, failThread.get());
        assertEquals("Utilities.stageQueue must receive zero FileLoadOperation runnables", 0, testStageQueue.postedCount.get());
        assertTrue("Utilities.downloadQueue must handle FileLoadOperation runnables", testDownloadQueue.postedCount.get() >= 4);
    }

    @Test
    public void fileLoadOperationLockDoesNotWaitOnFilePartsStreamIo() throws Exception {
        FileLoadOperation op = createMinimalOperation();
        File partsFile = temporaryFolder.newFile("parts.pt");

        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch allowWriteFinish = new CountDownLatch(1);
        AtomicBoolean closedAfterWrite = new AtomicBoolean(false);

        RandomAccessFile blockingPartsStream = new RandomAccessFile(partsFile, "rw") {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                writeEntered.countDown();
                try {
                    assertTrue("Timed out waiting to unblock test write", allowWriteFinish.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                super.close();
                closedAfterWrite.set(true);
            }
        };

        setField(op, "filePartsStream", blockingPartsStream);

        ArrayList<FileLoadOperation.Range> ranges = new ArrayList<>();
        ranges.add(newRange(0, 1024 * 256));

        Method addPart = FileLoadOperation.class.getDeclaredMethod("addPart", ArrayList.class, long.class, long.class, boolean.class);
        addPart.setAccessible(true);
        addPart.invoke(op, ranges, 0L, 1024L * 64, true);

        assertTrue("Expected filesQueue to enter blocking write", writeEntered.await(5, TimeUnit.SECONDS));

        // Acquiring synchronized (op) and running cleanup() must NOT block on the in-flight filePartsStream.write().
        CountDownLatch cleanupDone = new CountDownLatch(1);
        long startNanos = System.nanoTime();
        Thread contender = new Thread(() -> {
            synchronized (op) {
                // Must acquire immediately without waiting on filesQueue I/O.
            }
            try {
                Method cleanup = FileLoadOperation.class.getDeclaredMethod("cleanup");
                cleanup.setAccessible(true);
                cleanup.invoke(op);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            cleanupDone.countDown();
        }, "lock-contender");
        contender.start();

        assertTrue("Lock acquisition and cleanup() blocked on filePartsStream I/O!", cleanupDone.await(500, TimeUnit.MILLISECONDS));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue("Expected immediate lock acquisition (< 500ms), took " + elapsedMs + "ms", elapsedMs < 500);
        assertFalse("filePartsStream must not be closed while write is still in flight", closedAfterWrite.get());

        // Release the blocked write and verify deferred close completes cleanly.
        allowWriteFinish.countDown();
        CountDownLatch filesQueueDrained = new CountDownLatch(1);
        testFilesQueue.postRunnable(filesQueueDrained::countDown);
        assertTrue(filesQueueDrained.await(5, TimeUnit.SECONDS));

        assertTrue("filePartsStream must be closed once in-flight write ends", closedAfterWrite.get());
        assertNull("filePartsStream field must be nulled after deferred close", getField(op, "filePartsStream"));
        assertEquals(0, testStageQueue.postedCount.get());
    }

    @Test
    public void onFinishLoadingFileRunsGzipAndRenameOnCompletionQueueNotFilesQueue() throws Exception {
        FileLoadOperation op = createMinimalOperation();
        byte[] expectedPayload = "Telegram download offload verification payload 0123456789".repeat(128)
                .getBytes(StandardCharsets.UTF_8);

        File tempFile = temporaryFolder.newFile("sticker.temp");
        File gzipTempFile = new File(temporaryFolder.getRoot(), "sticker.temp.gz");
        File finalFile = new File(temporaryFolder.getRoot(), "sticker.tgs");

        ByteArrayOutputStream gzBytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzos = new GZIPOutputStream(gzBytes)) {
            gzos.write(expectedPayload);
        }
        try (FileOutputStream fos = new FileOutputStream(tempFile)) {
            fos.write(gzBytes.toByteArray());
        }

        RandomAccessFile outputStream = new RandomAccessFile(tempFile, "rw");
        setField(op, "fileOutputStream", outputStream);
        setField(op, "cacheFileTemp", tempFile);
        setField(op, "cacheFileGzipTemp", gzipTempFile);
        setField(op, "cacheFileFinal", finalFile);
        setField(op, "ungzip", true);
        setField(op, "state", 1); // stateDownloading

        // Block filesQueue completely to prove onFinishLoadingFile does NOT wait on filesQueue.
        CountDownLatch filesQueueBlocked = new CountDownLatch(1);
        CountDownLatch unblockFilesQueue = new CountDownLatch(1);
        testFilesQueue.postRunnable(() -> {
            filesQueueBlocked.countDown();
            try {
                unblockFilesQueue.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(filesQueueBlocked.await(5, TimeUnit.SECONDS));

        CountDownLatch preFinishLatch = new CountDownLatch(1);
        CountDownLatch finishLatch = new CountDownLatch(1);
        AtomicReference<Thread> finishThread = new AtomicReference<>();
        AtomicReference<File> finishedFile = new AtomicReference<>();
        op.setDelegate(new NoopDelegate() {
            @Override
            public void didPreFinishLoading(FileLoadOperation operation, File file) {
                preFinishLatch.countDown();
            }

            @Override
            public void didFinishLoadingFile(FileLoadOperation operation, File file) {
                finishThread.set(Thread.currentThread());
                finishedFile.set(file);
                finishLatch.countDown();
            }
        });

        try {
            Method onFinish = FileLoadOperation.class.getDeclaredMethod("onFinishLoadingFile", boolean.class, int.class, boolean.class);
            onFinish.setAccessible(true);
            onFinish.invoke(op, false, 0, false);

            assertTrue("didPreFinishLoading should fire immediately", preFinishLatch.await(2, TimeUnit.SECONDS));
            assertTrue("GZIP decompression & finalization must complete on completionQueue even while filesQueue is blocked",
                    finishLatch.await(5, TimeUnit.SECONDS));
            assertEquals(testDownloadQueue.workerThread, finishThread.get());
            assertEquals(finalFile, finishedFile.get());
            assertTrue(finalFile.exists());
            assertArrayEquals(expectedPayload, Files.readAllBytes(finalFile.toPath()));
            assertEquals("Utilities.stageQueue must not be touched during download finalization", 0, testStageQueue.postedCount.get());
            assertTrue("completionQueue must execute finalization", testCompletionQueue.postedCount.get() >= 1);
        } finally {
            unblockFilesQueue.countDown();
        }
    }

    private static FileLoadOperation createMinimalOperation() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        return (FileLoadOperation) allocateInstance.invoke(unsafe, FileLoadOperation.class);
    }

    private static FileLoadOperation.Range newRange(long start, long end) throws Exception {
        java.lang.reflect.Constructor<FileLoadOperation.Range> ctor =
                FileLoadOperation.Range.class.getDeclaredConstructor(long.class, long.class);
        ctor.setAccessible(true);
        return ctor.newInstance(start, end);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = FileLoadOperation.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = FileLoadOperation.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static class NoopDelegate implements FileLoadOperation.FileLoadOperationDelegate {
        @Override
        public void didPreFinishLoading(FileLoadOperation operation, File finalFile) {}

        @Override
        public void didFinishLoadingFile(FileLoadOperation operation, File finalFile) {}

        @Override
        public void didFailedLoadingFile(FileLoadOperation operation, int state) {}

        @Override
        public void didChangedLoadProgress(FileLoadOperation operation, long uploadedSize, long totalSize) {}

        @Override
        public void saveFilePath(FilePathDatabase.PathData pathSaveData, File cacheFileFinal) {}

        @Override
        public boolean hasAnotherRefOnFile(String path) {
            return false;
        }

        @Override
        public boolean isLocallyCreatedFile(String path) {
            return false;
        }
    }
}
