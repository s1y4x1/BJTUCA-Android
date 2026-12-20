package cn.bjtu.courseassistant;

import java.io.*;
import java.util.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ResponseStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @Test public void largeResponseIsReadInBoundedChunksAndDeleted() throws Exception {
        ResponseStore store = new ResponseStore(temp.getRoot());
        byte[] data = new byte[300000]; new Random(1).nextBytes(data);
        String id = store.store(1, new ByteArrayInputStream(data), data.length, () -> false);
        ByteArrayOutputStream output = new ByteArrayOutputStream(); boolean done = false;
        while (!done) {
            ResponseStore.Chunk chunk = store.read(1, id, output.size());
            assertTrue(chunk.bytes.length <= ResponseStore.CHUNK_SIZE);
            output.write(chunk.bytes); done = chunk.done;
        }
        assertArrayEquals(data, output.toByteArray()); assertEquals(0, temp.getRoot().list().length);
    }
    @Test public void otherPageCannotReadOrDeleteResponse() throws Exception {
        ResponseStore store = new ResponseStore(temp.getRoot());
        String id = store.store(1, new ByteArrayInputStream(new byte[]{42}), 1, () -> false);
        try { store.read(2, id, 0); fail(); } catch (IOException expected) {}
        store.close(2, id);
        assertEquals(42, store.read(1, id, 0).bytes[0]);
    }
    @Test public void limitsAndCancellationLeaveNoPartialFiles() throws Exception {
        ResponseStore store = new ResponseStore(temp.getRoot());
        try { store.store(1, new ByteArrayInputStream(new byte[1024]), 10, () -> false); fail(); } catch (IOException expected) {}
        try { store.store(1, new ByteArrayInputStream(new byte[1024]), 1024, () -> true); fail(); } catch (IOException expected) {}
        assertEquals(0, temp.getRoot().list().length);
    }
    @Test public void networkReadFailureLeavesNoPartialFiles() throws Exception {
        ResponseStore store = new ResponseStore(temp.getRoot());
        try { store.store(1, new InputStream() { @Override public int read() throws IOException { throw new IOException("offline"); } }, 1024, () -> false); fail(); }
        catch (IOException expected) { assertEquals("offline", expected.getMessage()); }
        assertEquals(0, temp.getRoot().list().length);
    }
    @Test public void closingPageOnlyRemovesItsOwnFiles() throws Exception {
        ResponseStore store = new ResponseStore(temp.getRoot());
        store.store(1, null, 0, () -> false);
        String other = store.store(2, null, 0, () -> false);
        store.closeOwner(1); assertEquals(1, temp.getRoot().list().length);
        assertTrue(store.read(2, other, 0).done); assertEquals(0, temp.getRoot().list().length);
    }
    @Test public void shutdownRejectsLateResponses() throws Exception {
        ResponseStore store = new ResponseStore(temp.getRoot());
        store.store(1, null, 0, () -> false); store.closeAll();
        try { store.store(1, null, 0, () -> false); fail(); } catch (IOException expected) {}
        assertEquals(0, temp.getRoot().list().length);
    }
}
