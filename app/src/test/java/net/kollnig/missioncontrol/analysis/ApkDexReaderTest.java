package net.kollnig.missioncontrol.analysis;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.immutable.ImmutableClassDef;
import org.jf.dexlib2.immutable.ImmutableDexFile;
import org.jf.dexlib2.writer.io.MemoryDataStore;
import org.jf.dexlib2.writer.pool.DexPool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class ApkDexReaderTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static byte[] dex(String type) throws IOException {
        ImmutableClassDef definition = new ImmutableClassDef(type, 1, "Ljava/lang/Object;",
                null, null, null, null, null);
        MemoryDataStore store = new MemoryDataStore();
        DexPool.writeTo(store, new ImmutableDexFile(Opcodes.getDefault(), Collections.singleton(definition)));
        return store.getData();
    }

    @Test
    public void readsRequestedClassFromCompressedMultidexApk() throws IOException {
        File apk = folder.newFile("test.apk");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            zip.putNextEntry(new ZipEntry("classes.dex"));
            zip.write(dex("Lsample/First;"));
            zip.putNextEntry(new ZipEntry("classes2.dex"));
            zip.write(dex("Lsample/Second;"));
        }
        assertEquals("Lsample/Second;", ApkDexReader.load(apk.getPath(), "classes2.dex")
                .getClasses().iterator().next().getType());
        assertThrows(IOException.class, () -> ApkDexReader.load(apk.getPath(), "classes3.dex"));
    }

    @Test
    public void rejectsTruncatedAndOverlongEntries() throws IOException {
        byte[] bytes = dex("Lsample/First;");
        assertThrows(EOFException.class, () ->
                ApkDexReader.read(new ByteArrayInputStream(bytes), bytes.length + 1));
        assertThrows(IOException.class, () ->
                ApkDexReader.read(new ByteArrayInputStream(bytes), bytes.length - 1));
    }

    @Test
    public void doesNotPreallocateUnknownOrImplausibleSizes() throws IOException {
        byte[] bytes = dex("Lsample/First;");
        for (long size : new long[]{-1, Long.MAX_VALUE})
            assertEquals("Lsample/First;", ApkDexReader.read(new ByteArrayInputStream(bytes), size)
                    .getClasses().iterator().next().getType());
    }
}
