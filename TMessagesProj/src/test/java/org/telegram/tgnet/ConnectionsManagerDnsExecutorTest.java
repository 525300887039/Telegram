package org.telegram.tgnet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class ConnectionsManagerDnsExecutorTest {

    @Test
    public void dnsThreadPoolExecutorPreservesPublicSignatureAndRunsTasks() throws Exception {
        Field field = ConnectionsManager.class.getField("DNS_THREAD_POOL_EXECUTOR");
        int modifiers = field.getModifiers();
        assertTrue(Modifier.isPublic(modifiers));
        assertTrue(Modifier.isStatic(modifiers));
        assertTrue(Modifier.isFinal(modifiers));
        assertEquals(Executor.class, field.getType());

        Executor executor = ConnectionsManager.DNS_THREAD_POOL_EXECUTOR;
        assertNotNull(executor);
        assertTrue(executor instanceof ExecutorService);

        CountDownLatch ran = new CountDownLatch(1);
        AtomicReference<String> threadName = new AtomicReference<>();
        executor.execute(() -> {
            threadName.set(Thread.currentThread().getName());
            ran.countDown();
        });

        assertTrue("DNS executor did not run task in time", ran.await(5, TimeUnit.SECONDS));
        assertNotNull(threadName.get());
        assertTrue("Expected DnsTask thread name, got: " + threadName.get(), threadName.get().startsWith("DnsTask #"));
    }
}
