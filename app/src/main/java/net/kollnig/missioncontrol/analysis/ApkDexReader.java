package net.kollnig.missioncontrol.analysis;

import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class ApkDexReader {
    private ApkDexReader() {
    }

    static DexBackedDexFile load(String apkPath, String name) throws IOException {
        try (ZipFile apk = new ZipFile(apkPath)) {
            ZipEntry entry = apk.getEntry(name);
            if (entry == null)
                throw new IOException("Missing DEX entry: " + name);
            try (InputStream input = apk.getInputStream(entry)) {
                return read(input, entry.getSize());
            }
        }
    }

    static DexBackedDexFile read(InputStream input, long size) throws IOException {
        // Two DEX files can be in flight. Avoid committing more than half the
        // heap between them on the strength of ZIP metadata alone.
        Opcodes opcodes = Opcodes.getDefault();
        if (size < 0 || size > Integer.MAX_VALUE || size > Runtime.getRuntime().maxMemory() / 4)
            return DexBackedDexFile.fromInputStream(opcodes, new BufferedInputStream(input));

        // dexlib2's ZIP loader accumulates chunks and copies them into a second
        // full-size array. Read directly into the array used by the parser.
        byte[] bytes = new byte[(int) size];
        new DataInputStream(input).readFully(bytes);
        if (input.read() != -1)
            throw new IOException("DEX entry exceeds its declared size");
        return new DexBackedDexFile(opcodes, bytes);
    }
}
