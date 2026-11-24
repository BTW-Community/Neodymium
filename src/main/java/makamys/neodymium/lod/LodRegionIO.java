package makamys.neodymium.lod;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static makamys.neodymium.lod.LodMath.*;

public final class LodRegionIO {
    private static final int MAGIC = 0x4E444C44; // "NDLD"
    private static final int VERSION = 17; // bump when sampling/colors change, so old caches are rebuilt

    public static final class TileData {
        public final int level, tx, tz;
        public final short[] height;
        public final int[] color, aux;
        public final short[] topState, sideState;
        public final LodLower lower;
        public final byte[] flags;

        public TileData(int level, int tx, int tz, short[] height, int[] color, int[] aux, short[] topState, short[] sideState,
                        LodLower lower, byte[] flags) {
            this.lower = lower;
            this.level = level;
            this.tx = tx;
            this.tz = tz;
            this.height = height;
            this.color = color;
            this.aux = aux;
            this.topState = topState;
            this.sideState = sideState;
            this.flags = flags;
        }

        public static TileData copyOf(LodTile t) {
            return new TileData(t.level, t.tx, t.tz, t.height.clone(), t.color.clone(), t.aux.clone(),
                    t.topState.clone(), t.sideState.clone(), t.lower.copy(), t.flags.clone());
        }
    }

    private LodRegionIO() {}

    public static File fileFor(File dir, int level, int rx, int rz) {
        return new File(dir, "L" + level + File.separator + rx + "." + rz + ".lod");
    }

    public static List<TileData> read(File dir, int level, int rx, int rz, int colorSignature) throws IOException {
        File f = fileFor(dir, level, rx, rz);
        List<TileData> out = new ArrayList<>();
        if (!f.isFile())
            return out;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(new FileInputStream(f))))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION || in.readInt() != colorSignature)
                return out;
            if (in.readInt() != level || in.readInt() != rx || in.readInt() != rz)
                return out;
            int count = in.readInt();
            for (int n = 0; n < count; n++) {
                int lx = in.readUnsignedByte(), lz = in.readUnsignedByte();
                short[] h = new short[CELL_COUNT], ts = new short[CELL_COUNT], ss = new short[CELL_COUNT];
                int[] c = new int[CELL_COUNT], a = new int[CELL_COUNT];
                byte[] fl = new byte[CELL_COUNT];
                in.readFully(fl);
                readShorts(in, h);
                readInts(in, c);
                readInts(in, a);
                readShorts(in, ts);
                readShorts(in, ss);
                LodLower lower = new LodLower(CELL_COUNT);
                readShorts(in, lower.ground);
                readInts(in, lower.groundColor);
                readShorts(in, lower.groundState);
                readShorts(in, lower.groundSideState);
                in.readFully(lower.slab);
                int optional = in.readUnsignedByte();
                if ((optional & 1) != 0) {
                    lower.groundAux = new int[CELL_COUNT];
                    readInts(in, lower.groundAux);
                }
                if ((optional & 2) != 0) {
                    lower.slabBottom = new short[CELL_COUNT];
                    readShorts(in, lower.slabBottom);
                }
                if ((optional & 4) != 0) {
                    lower.allocBase();
                    in.readFully(lower.groundSlab);
                    readShorts(in, lower.groundBottom);
                    readShorts(in, lower.base);
                    readInts(in, lower.baseColor);
                    readInts(in, lower.baseAux);
                    readShorts(in, lower.baseState);
                    readShorts(in, lower.baseSideState);
                }
                out.add(new TileData(level, (rx << REGION_SHIFT) + lx, (rz << REGION_SHIFT) + lz, h, c, a, ts, ss, lower, fl));
            }
        }
        return out;
    }

    public static void write(File dir, int level, int rx, int rz, List<TileData> tiles, int colorSignature) throws IOException {
        File f = fileFor(dir, level, rx, rz);
        f.getParentFile().mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        int count = 0;
        for (TileData t : tiles)
            if (hasData(t))
                count++;
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(new FileOutputStream(tmp))))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeInt(colorSignature);
            out.writeInt(level);
            out.writeInt(rx);
            out.writeInt(rz);
            out.writeInt(count);
            for (TileData t : tiles) {
                if (!hasData(t))
                    continue;
                out.writeByte(t.tx - (rx << REGION_SHIFT));
                out.writeByte(t.tz - (rz << REGION_SHIFT));
                out.write(t.flags);
                writeShorts(out, t.height);
                writeInts(out, t.color);
                writeInts(out, t.aux);
                writeShorts(out, t.topState);
                writeShorts(out, t.sideState);
                LodLower lower = t.lower;
                writeShorts(out, lower.ground);
                writeInts(out, lower.groundColor);
                writeShorts(out, lower.groundState);
                writeShorts(out, lower.groundSideState);
                out.write(lower.slab);
                out.writeByte((lower.groundAux != null ? 1 : 0) | (lower.slabBottom != null ? 2 : 0) | (lower.groundSlab != null ? 4 : 0));
                if (lower.groundAux != null)
                    writeInts(out, lower.groundAux);
                if (lower.slabBottom != null)
                    writeShorts(out, lower.slabBottom);
                if (lower.groundSlab != null) {
                    out.write(lower.groundSlab);
                    writeShorts(out, lower.groundBottom);
                    writeShorts(out, lower.base);
                    writeInts(out, lower.baseColor);
                    writeInts(out, lower.baseAux);
                    writeShorts(out, lower.baseState);
                    writeShorts(out, lower.baseSideState);
                }
            }
        }
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void readShorts(DataInputStream in, short[] a) throws IOException {
        for (int i = 0; i < a.length; i++)
            a[i] = in.readShort();
    }

    private static void readInts(DataInputStream in, int[] a) throws IOException {
        for (int i = 0; i < a.length; i++)
            a[i] = in.readInt();
    }

    private static void writeShorts(DataOutputStream out, short[] a) throws IOException {
        for (short v : a)
            out.writeShort(v);
    }

    private static void writeInts(DataOutputStream out, int[] a) throws IOException {
        for (int v : a)
            out.writeInt(v);
    }

    private static boolean hasData(TileData t) {
        for (byte b : t.flags)
            if ((b & LodTile.KNOWN) != 0)
                return true;
        return false;
    }
}
