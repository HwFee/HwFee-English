package com.hwfee.english;

import android.content.Context;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class VaultTest {
    private Context context;
    private SecretKey key;

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("hwfee-vault", Context.MODE_PRIVATE).edit().clear().commit();
        KeyGenerator generator = KeyGenerator.getInstance("AES");
        generator.init(128);
        key = generator.generateKey();
        Vault.keyProviderForTest = () -> key;
        Vault.resetCacheForTest();
    }

    @After public void tearDown() {
        Vault.keyProviderForTest = null;
        Vault.resetCacheForTest();
        context.getSharedPreferences("hwfee-vault", Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test public void transientDecryptFailureIsNeverCachedAndRecoveryReadsTheSecret() throws Exception {
        Vault.put(context, "session", "secret-cookie-value");
        assertEquals("secret-cookie-value", Vault.get(context, "session"));
        Vault.resetCacheForTest();

        KeyGenerator other = KeyGenerator.getInstance("AES");
        other.init(128);
        SecretKey wrongKey = other.generateKey();
        AtomicBoolean failNext = new AtomicBoolean(true);
        Vault.keyProviderForTest = () -> failNext.getAndSet(false) ? wrongKey : key;

        assertNull(Vault.get(context, "session"));
        assertEquals(1, Vault.decryptionsForTest());
        assertEquals("secret-cookie-value", Vault.get(context, "session"));
        assertEquals(2, Vault.decryptionsForTest());
        assertEquals("secret-cookie-value", Vault.get(context, "session"));
        assertEquals(2, Vault.decryptionsForTest());
    }

    @Test public void putAndRemoveInvalidateCachedValues() throws Exception {
        Vault.put(context, "k", "first");
        assertEquals("first", Vault.get(context, "k"));
        assertEquals(0, Vault.decryptionsForTest());
        Vault.put(context, "k", "second");
        assertEquals("second", Vault.get(context, "k"));
        Vault.remove(context, "k");
        assertNull(Vault.get(context, "k"));
        assertEquals(0, Vault.decryptionsForTest());
    }

    @Test public void capacityIsBoundedAndResetCacheForTestClearsCachedEntries() throws Exception {
        for (int i = 0; i < 64; i++) Vault.put(context, "key" + i, "value" + i);
        Vault.resetCacheForTest();
        java.lang.reflect.Field field = Vault.class.getDeclaredField("secrets");
        field.setAccessible(true);
        for (int i = 0; i < 64; i++) {
            assertEquals("value" + i, Vault.get(context, "key" + i));
            assertTrue(((java.util.Map<?, ?>) field.get(null)).size() <= 32);
        }
        Vault.resetCacheForTest();
        for (int round = 0; round < 50; round++) {
            for (int i = 0; i < 10; i++) assertEquals("value" + i, Vault.get(context, "key" + i));
        }
        long decryptions = Vault.decryptionsForTest();
        assertEquals(10, decryptions);
    }
}
