package makamys.neodymium.lod;

import net.minecraft.src.CompressedStreamTools;
import net.minecraft.src.NBTTagCompound;

import java.io.*;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

// Reads region files without RegionFileCache: it is shared with the server and closes everything at 256 open
// files, which stalled server ticks. IO thread only; a torn read fails to decode and counts as missing.
final class LodSavedChunks implements Closeable {
    private static final int MAX_OPEN = 32;
    private static final long MISSING_RECHECK_MS = 30_000;

    private final File regionDir;
    private final LinkedHashMap<Long, RandomAccessFile> open = new LinkedHashMap<>(64, 0.75f, true);
    private final HashMap<Long, Long> missing = new HashMap<>();

    LodSavedChunks(File saveDir) {
        this.regionDir = new File(saveDir, "region");
    }

    NBTTagCompound read(int cx, int cz) throws IOException {
        RandomAccessFile f = file(cx >> 5, cz >> 5);
        if (f == null)
            return null;
        int index = (cx & 31) + (cz & 31) * 32;
        f.seek(index * 4L);
        int location = f.readInt();
        if (location == 0)
            return null;
        long sector = location >>> 8;
        int sectors = location & 255;
        long fileLength = f.length();
        if (sector < 2 || (sector + sectors) * 4096L > fileLength)
            return null;
        f.seek(sector * 4096L);
        int length = f.readInt();
        if (length <= 1 || length > sectors * 4096)
            return null;
        int type = f.readByte();
        byte[] data = new byte[length - 1];
        f.readFully(data);
        InputStream raw;
        if (type == 1)
            raw = new GZIPInputStream(new ByteArrayInputStream(data));
        else if (type == 2)
            raw = new InflaterInputStream(new ByteArrayInputStream(data));
        else
            return null;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(raw))) {
            return CompressedStreamTools.read(in);
        }
    }

    private RandomAccessFile file(int rx, int rz) throws IOException {
        long key = (long) rx << 32 | (rz & 0xFFFFFFFFL);
        RandomAccessFile f = open.get(key);
        if (f != null)
            return f;
        long now = System.currentTimeMillis();
        Long checked = missing.get(key);
        if (checked != null && now - checked < MISSING_RECHECK_MS)
            return null;
        File file = new File(regionDir, "r." + rx + "." + rz + ".mca");
        if (!file.isFile() || file.length() < 8192) {
            missing.put(key, now);
            return null;
        }
        missing.remove(key);
        f = new RandomAccessFile(file, "r");
        open.put(key, f);
        if (open.size() > MAX_OPEN) {
            Iterator<Map.Entry<Long, RandomAccessFile>> it = open.entrySet().iterator();
            Map.Entry<Long, RandomAccessFile> eldest = it.next();
            it.remove();
            closeQuietly(eldest.getValue());
        }
        return f;
    }

    @Override
    public void close() {
        for (RandomAccessFile f : open.values())
            closeQuietly(f);
        open.clear();
        missing.clear();
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }
}
